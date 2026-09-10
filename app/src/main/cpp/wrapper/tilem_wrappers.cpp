#ifndef restrict
#define restrict __restrict__
#endif



#include "tilem_wrappers.h"
#include "model_utils.h"

#include <atomic>
#include <sys/stat.h>
#include <sys/types.h>
#include <chrono>
#include <cstdio>
#include <jni.h>
#include <android/log.h>
#include <vector>
#include <unistd.h>
#include <mutex>
#include <condition_variable>
#include <string>
#include <fcntl.h>
#include <cerrno>
#include <cstring>

extern "C" {
    #include "tilem_compat.h"
    #include "tilem.h"
    #include "tilem_jni_state.h"
    #include "scancodes.h"
    #include "x3.h"
}
#include <thread>

#define LOG_TAG "RetroCalc tilem_wrappers.cpp"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

#define PORT27 0x27
#define PORT28 0x28

// === Globala variabler ===
static JavaVM* g_vm = nullptr;
static TilemCalc* calc = nullptr;
static jclass g_lcdUtilsClass = nullptr;
static bool emulatorRunning = true;
static std::string currentRomPath;
static jbyteArray sharedLcdArray = nullptr;
static const int WAKE_TIMER_ID = 0;
std::thread lcdThread;
std::mutex emulatorMutex;
TilemCalc* globalCalc = nullptr;

// --- Autosave / robust state persistence -----------------------------------
// Set whenever the user actually feeds input into the emulator (key press /
// release). Cleared only after a save has been fully written *and verified*.
static std::atomic<bool> g_stateDirty{false};
// True while the on-disk "<rom>.state" is known to be a good, loadable file
// (it was just verified on save, or it loaded cleanly on startup). Guards the
// backup rotation so a known-good "<rom>.state.bak" is never overwritten with
// an unverified one.
static std::atomic<bool> g_stateOnDiskGood{false};

// True while a TI link transfer (program import) is driving the CPU itself.
// run_emulator_loop() then skips its own stepping so the calc is not advanced
// from two threads at once.
static std::atomic<bool> g_linkBusy{false};

// True for the entire lifetime of a run_emulator_loop() thread. stopEmulator()
// waits on this (see below) so a ROM/model switch never leaves the outgoing
// loop thread stepping a TilemCalc that startEmulator()/tilem_load_state() is
// concurrently freeing and replacing.
static std::atomic<bool> g_loopThreadActive{false};

// ===========================================================================
// Calculator-instance lifetime safety for off-thread CPU stepping (program
// import/export/list, history recall, MathPrint outer-read, cursor move).
//
// Every such op runs on a Kotlin worker thread and steps the emulated CPU via
// link_step_slice(), which releases emulatorMutex between 2ms slices. A ROM/
// model switch, stopEmulator(), loadState() or Activity shutdown frees and
// replaces the global `calc` from another thread. Without coordination the
// stepping thread can dereference a stale/freed `calc` -> SIGSEGV.
//
// Two cooperating mechanisms - generation is NOT enough on its own:
//
//  1. FAST INVALIDATION (generation + cancel): g_transferCancel is a lock-free
//     flag checked at the top of every link wait-loop iteration, so a running
//     transfer bails within microseconds instead of waiting out the 20s DBUS
//     deadline. g_calcGeneration additionally lets a stepping op detect "the
//     instance I bound to has been replaced" under emulatorMutex.
//
//  2. HARD LIFETIME GUARANTEE (active-user count + condition variable): a link
//     session does ++g_calcActiveUsers under emulatorMutex at start and
//     --g_calcActiveUsers + notify at end. retire_calc() raises the cancel,
//     then BLOCKS on g_calcIdleCv until g_calcActiveUsers == 0 before it nulls
//     the global and returns the old instance for the caller to free. Because
//     every tilem_z80_run_time(calc) / tilem_linkport_*(calc) in the transfer
//     path happens inside a link session AND under emulatorMutex with a
//     liveness re-check, tilem_calc_free() literally cannot run while any
//     thread could still touch that instance. The cancel flag keeps the wait
//     short (one slice), so this is not a 20s hang.
//
// Only emulatorMutex is involved (the CV uses it) so there is no new lock and
// no lock-order inversion.
static std::atomic<uint64_t> g_calcGeneration{0};
static std::atomic<bool>     g_transferCancel{false};
static int                   g_calcActiveUsers = 0;      // guarded by emulatorMutex
static std::condition_variable g_calcIdleCv;             // signalled when it hits 0

// --- program-transfer cancellation diagnostics (tag: RetroCalcTransfer) ------
// One-line, greppable trace of every write to g_transferCancel and every
// generation bump, so a physical-device logcat can show exactly who cancels a
// transfer that is in flight. Diagnostic only - no behaviour change.
#include <sys/syscall.h>
static long tj_tid() { return (long) syscall(SYS_gettid); }
static void tj_xlog(const char* ev, const char* src) {
    LOGI("RetroCalcTransfer %s src=%s tid=%ld gen=%llu activeUsers=%d linkBusy=%d emulatorRunning=%d calc=%p cancel=%d",
         ev, src, tj_tid(),
         (unsigned long long) g_calcGeneration.load(), g_calcActiveUsers,
         (int) g_linkBusy.load(), (int) emulatorRunning, (void*) calc,
         (int) g_transferCancel.load());
}

// Bump generation + raise cancel. MUST be called with emulatorMutex held.
// `reason` names the caller so a device log can attribute a mid-transfer
// cancellation to the exact lifecycle event that triggered it.
static uint64_t invalidate_calc_generation(const char* reason) {
    bool old = g_transferCancel.exchange(true);
    uint64_t g = g_calcGeneration.fetch_add(1) + 1;
    LOGI("RetroCalcTransfer CANCEL_SET src=%s tid=%ld oldCancel=%d newGen=%llu activeUsers=%d linkBusy=%d emulatorRunning=%d calc=%p",
         reason, tj_tid(), (int) old, (unsigned long long) g,
         g_calcActiveUsers, (int) g_linkBusy.load(), (int) emulatorRunning, (void*) calc);
    return g;
}
// Wrapper for every `g_transferCancel = false` site, logged the same way.
static void clear_transfer_cancel(const char* reason) {
    bool old = g_transferCancel.exchange(false);
    LOGI("RetroCalcTransfer CANCEL_CLEAR src=%s tid=%ld oldCancel=%d gen=%llu activeUsers=%d linkBusy=%d emulatorRunning=%d calc=%p",
         reason, tj_tid(), (int) old,
         (unsigned long long) g_calcGeneration.load(), g_calcActiveUsers,
         (int) g_linkBusy.load(), (int) emulatorRunning, (void*) calc);
}

// This thread's bound calc + the generation it was bound at (0 = not bound).
static thread_local TilemCalc* t_xferCalc = nullptr;
static thread_local uint64_t   t_xferGen  = 0;

// Enter a link session: bind to the live calc AND register as an active user so
// retire_calc() will block for us. false (nothing acquired) if the emulator is
// not usable right now. Pair with link_session_leave() on EVERY exit path.
static bool link_session_enter() {
    std::lock_guard<std::mutex> lk(emulatorMutex);
    if (!emulatorRunning || !calc || g_transferCancel.load()) {
        LOGI("RetroCalcTransfer SESSION_ENTER_FAIL tid=%ld reason=%s gen=%llu activeUsers=%d linkBusy=%d calc=%p",
             tj_tid(),
             !emulatorRunning ? "emulator_stopped" : (!calc ? "calc_null" : "cancel_pending"),
             (unsigned long long) g_calcGeneration.load(), g_calcActiveUsers,
             (int) g_linkBusy.load(), (void*) calc);
        return false;
    }
    t_xferCalc = calc;
    t_xferGen  = g_calcGeneration.load();
    ++g_calcActiveUsers;
    LOGI("RetroCalcTransfer SESSION_ENTER tid=%ld sessionGen=%llu calc=%p activeUsers=%d linkBusy=%d",
         tj_tid(), (unsigned long long) t_xferGen, (void*) t_xferCalc,
         g_calcActiveUsers, (int) g_linkBusy.load());
    return true;
}
static void link_session_leave() {
    std::lock_guard<std::mutex> lk(emulatorMutex);
    t_xferCalc = nullptr;
    t_xferGen  = 0;
    int left = (g_calcActiveUsers > 0) ? --g_calcActiveUsers : g_calcActiveUsers;
    if (left == 0) g_calcIdleCv.notify_all();
    LOGI("RetroCalcTransfer SESSION_LEAVE tid=%ld activeUsers=%d gen=%llu cancel=%d",
         tj_tid(), left, (unsigned long long) g_calcGeneration.load(),
         (int) g_transferCancel.load());
}

// Names why link_calc_live_locked() would fail right now (or "live"). Diagnostic
// only - called from the byte loops when they abort, so a device log shows
// whether it was the cancel flag, a generation bump, or a calc-pointer swap.
static const char* link_live_reason_locked() {
    if (!emulatorRunning)                 return "emulator_stopped";
    if (!calc)                            return "calc_null";
    if (g_transferCancel.load())          return "cancel_flag_set";
    if (t_xferGen != 0 && calc != t_xferCalc)                    return "calc_pointer_changed";
    if (t_xferGen != 0 && g_calcGeneration.load() != t_xferGen)  return "generation_mismatch";
    return "live";
}

// True iff this thread's bound calc is still the live instance and no cancel is
// pending. MUST be called with emulatorMutex held. After this returns true the
// global `calc` is safe to use for the duration of the lock.
static bool link_calc_live_locked() {
    if (!emulatorRunning || !calc) return false;
    if (g_transferCancel.load()) return false;
    if (t_xferGen != 0) {
        if (calc != t_xferCalc) return false;
        if (g_calcGeneration.load() != t_xferGen) return false;
    }
    return true;
}

// Invalidate the current calc instance and hand it back for the caller to free
// AFTER releasing emulatorMutex. Cancels + waits out every active link session
// first, so the returned pointer has no possible remaining users. `lk` must
// already own emulatorMutex.
static TilemCalc* retire_calc(std::unique_lock<std::mutex>& lk, const char* why) {
    emulatorRunning = false;
    invalidate_calc_generation(why);              // gen++, g_transferCancel = true
    if (g_calcActiveUsers > 0) {
        LOGW("retire_calc(%s): waiting for %d active link session(s)", why, g_calcActiveUsers);
        g_calcIdleCv.wait(lk, [] { return g_calcActiveUsers == 0; });
    }
    TilemCalc* stale = calc;
    calc = nullptr;
    globalCalc = nullptr;
    return stale;                                  // caller: unlock, then tilem_calc_free(stale)
}

// RAII: own g_linkBusy for a scope; released on every exit path.
struct LinkBusyGuard {
    bool owned;
    LinkBusyGuard() : owned(!g_linkBusy.exchange(true)) {}
    ~LinkBusyGuard() { if (owned) g_linkBusy.store(false); }
    LinkBusyGuard(const LinkBusyGuard&) = delete;
    LinkBusyGuard& operator=(const LinkBusyGuard&) = delete;
};
// RAII: hold a link session (bind + active-user registration) for a scope.
struct LinkSessionGuard {
    bool held;
    LinkSessionGuard() : held(link_session_enter()) {}
    ~LinkSessionGuard() { if (held) link_session_leave(); }
    LinkSessionGuard(const LinkSessionGuard&) = delete;
    LinkSessionGuard& operator=(const LinkSessionGuard&) = delete;
};

// --- Emulation speed (wall-clock pacing only) -----------------------------
// run_emulator_loop() wakes up every FRAME_INTERVAL_MS of real (wall-clock)
// time and steps a number of *simulated* microseconds through
// tilem_z80_run_time() equal to BASE_US_PER_FRAME * g_speedMultiplier. This
// multiplier scales only how much simulated time is requested per
// wall-clock tick; it never touches the Z80 clock-rate register or any
// model hardware semantics.
//
// 1.0 ("100%") is calibrated to the app's existing default pace, NOT literal
// 1:1 real time - BASE_US_PER_FRAME below is 1.5x a true real-time frame
// (see its own comment). Clamped to [0.2, 2.0] (20%-200%) - see
// setEmulationSpeed().
static std::atomic<float> g_speedMultiplier{1.0f};

// Thread-safe; takes effect on run_emulator_loop()'s very next wall-clock
// tick (usually within 20ms) - no restart, no separate rebase. Does not
// affect link-transfer stepping (link_run_sim/link_step_slice), which never
// goes through run_emulator_loop's speed-scaled path at all.
extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_setEmulationSpeed(JNIEnv*, jclass, jfloat multiplier) {
    float clamped = multiplier;
    if (clamped < 0.2f) clamped = 0.2f;
    if (clamped > 2.0f) clamped = 2.0f;
    g_speedMultiplier.store(clamped);
    LOGI("setEmulationSpeed: %.2f", clamped);
}

// --- Anti-APD (Automatic Power Down) --------------------------------------
// The TI-OS ROM powers the calculator down after a few minutes of inactivity:
// it blanks the LCD, clears the software power flag (port 3 bit 3 ->
// calc->poweronhalt) and executes HALT, after which only the ON key wakes it.
// TilEm has no switch for this, so run_emulator_loop() detects the powered-off
// state and pulses the ON key (exactly like TilEm's own tilem_em_wake_up()),
// *unless* the user powered the calc off by hand just before. Nothing here
// touches timers, interrupts or CPU timing.
static std::atomic<long> g_lastUserKeyMs{0};   // steady_clock ms of last real key
static std::atomic<bool> g_userPoweredOff{false};

static long now_ms() {
    return (long) std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

// Reset the anti-APD state to a fresh baseline. MUST be called every time a
// new TilemCalc instance is created (new ROM, model switch, state load).
// g_lastUserKeyMs = 0 makes "time since last real keypress" huge, so the very
// first power-off transition a freshly booted calc goes through (normal
// during boot) is correctly read as APD/idle rather than "the user just
// pressed OFF" - which previously left a newly switched-to calc's LCD stuck
// blank until an extra, unexplained manual ON press.
static void reset_apd_state() {
    g_lastUserKeyMs.store(0);
    g_userPoweredOff.store(false);
}

// Record a genuine user key event (called from the JNI key entry points only,
// never from internal ON pulses / keep-alive).
static void note_user_key(int keycode) {
    g_lastUserKeyMs.store(now_ms());
    if (keycode == TILEM_KEY_ON)
        g_userPoweredOff.store(false);   // pressing ON cancels a manual power-off
}


struct TilemMemoryLayout {
    uint8_t* ram;
    uint32_t size;
};


// Endast för att läsa RAM från en kalkylator — OBS: beroende på Tilem's inre struktur
struct TilemMemory {
    uint8_t* ram;
    size_t size;
};

// Magic offset måste matcha layouten i TilemCalc
static TilemMemory* get_ram_ptr(TilemCalc* calc) {
    // Prova ett offset runt 0x30 – detta kan variera beroende på hur Tilem är kompilerat
    // Det här är "dirty", men isolerat
    return reinterpret_cast<TilemMemory*>(
        reinterpret_cast<uint8_t*>(calc) + 0x30  // <- testa andra om det inte funkar
    );
}
// detta är helt safe att göra så länge TilemCalc innehåller
// en medlem som motsvarar denna layout
// TilemMemoryLayout* getMemory(TilemCalc* calc) {
   // return reinterpret_cast<TilemMemoryLayout*>(((char*)calc) + OFFSET_TO_MEM);
//}

// === Emulator loophantering ===
void lcd_update_loop();
void run_emulator_loop();


// std::atomic<bool> emulatorRunning = false;

// int g_model_id = 0;

// Optional health check mechanism
typedef struct {
    int frameCounter;
    std::chrono::steady_clock::time_point lastUpdate;
} EmulatorStatus;

EmulatorStatus g_status;



jint JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_MainActivity_setCurrentRomPath(JNIEnv* env, jobject, jstring romPath) {
    const char* path = env->GetStringUTFChars(romPath, nullptr);
    currentRomPath = path;
    env->ReleaseStringUTFChars(romPath, path);
}

// ===========================================================================
// Transactional emulator-state persistence
//
//   <rom>.state       - current, verified-good state
//   <rom>.state.tmp   - scratch file for the write in progress
//   <rom>.state.bak   - previous verified-good state (recovery fallback)
//
// Write:  serialize under emulatorMutex -> fsync(tmp) -> verify by re-loading
//         tmp into a throw-away TilemCalc -> preserve the old state as .bak
//         (hard link, no window) -> rename(tmp, state) -> fsync(dir).
// The live file is only ever replaced by renaming a file that has already been
// proven loadable, so an interrupted or failing save can never damage the last
// working state. dirty is cleared only once that whole sequence succeeds.
// ===========================================================================

static std::string dir_of(const std::string& path) {
    std::string::size_type slash = path.find_last_of('/');
    return (slash == std::string::npos) ? std::string(".") : path.substr(0, slash);
}

// Re-load a state file into a disposable calculator to prove it parses.
static bool verify_state_file(const char* path) {
    FILE* f = fopen(path, "rb");
    if (!f) return false;
    TilemCalc* probe = tilem_calc_new(g_model_id);
    if (!probe) { fclose(f); return false; }
    apply_model_reset(probe, g_model_id);
    int rc = tilem_calc_load_state(probe, f, f);   // same call shape as the real load
    tilem_calc_free(probe);
    fclose(f);
    return rc == 0;
}

// Transactional save. Returns true only when <finalPath> now holds a verified
// state file. On any failure the previous state and backup are left untouched.
static bool save_state_atomic(const char* finalPath) {
    if (!calc || currentRomPath.empty()) {
        LOGE("save_state_atomic: no calc / no ROM");
        return false;
    }

    const std::string tmpPath = std::string(finalPath) + ".tmp";
    const std::string bakPath = std::string(finalPath) + ".bak";

    // 1. Serialize a consistent snapshot while the CPU thread is held still.
    int rc = 1, werr = 1;
    {
        std::lock_guard<std::mutex> lock(emulatorMutex);
        FILE* out = fopen(tmpPath.c_str(), "wb");
        if (!out) {
            LOGE("save_state_atomic: cannot open %s: %s", tmpPath.c_str(), strerror(errno));
            return false;
        }
        rc   = tilem_calc_save_state(calc, out, out);   // ROM image + text state
        werr = ferror(out);
        if (fflush(out) != 0) werr = 1;
        if (fclose(out) != 0) werr = 1;
    }
    if (rc != 0 || werr) {
        LOGE("save_state_atomic: serialize failed rc=%d ferror=%d", rc, werr);
        unlink(tmpPath.c_str());
        return false;
    }

    // 2. Push tmp to stable storage before it is allowed to replace anything.
    int fd = open(tmpPath.c_str(), O_RDONLY);
    if (fd >= 0) { fsync(fd); close(fd); }

    // 3. Prove the freshly written file actually loads.
    if (!verify_state_file(tmpPath.c_str())) {
        LOGE("save_state_atomic: verification failed, discarding tmp");
        unlink(tmpPath.c_str());
        return false;
    }

    // 4. Preserve the current (known-good) state as .bak with no window in
    //    which no state file exists. Skip if the current file is not known
    //    good, so a valid backup is never clobbered by an unverified one.
    if (g_stateOnDiskGood.load() && access(finalPath, F_OK) == 0) {
        unlink(bakPath.c_str());
        if (link(finalPath, bakPath.c_str()) != 0)
            rename(finalPath, bakPath.c_str());   // fallback: tiny gap, recovery covers it
    }

    // 5. Atomically publish the new state.
    if (rename(tmpPath.c_str(), finalPath) != 0) {
        LOGE("save_state_atomic: publish rename failed: %s", strerror(errno));
        return false;
    }

    // 6. Persist the directory entries.
    int dfd = open(dir_of(finalPath).c_str(), O_RDONLY | O_DIRECTORY);
    if (dfd >= 0) { fsync(dfd); close(dfd); }

    g_stateOnDiskGood.store(true);
    LOGI("save_state_atomic: committed %s", finalPath);
    return true;
}

// Load one state file into the live calc. tilem_calc_load_state() resets the
// calc on failure, so a failed attempt leaves it safe to retry with another file.
//
// Rejects a state saved for a different calculator model before touching the
// calc at all: tilem_calc_load_state() restores CPU registers, memory page
// maps and hardware register values by name, none of which mean the same
// thing (or exist at all) across e.g. TI-83 vs TI-84 Plus - applying one
// model's state to another's freshly-created calc is undefined, not just
// "wrong content". tilem_get_sav_type() reads the state file's own embedded
// "MODEL = <name>" line (written by every tilem_calc_save_state() call) and
// seeks back to the start, so it's safe to call right before the real load.
static bool load_into_calc(const char* path) {
    FILE* f = fopen(path, "rb");
    if (!f) return false;

    char savedModel = tilem_get_sav_type(f);
    char activeModel = calc ? calc->hw.model_id : 0;
    if (savedModel == 0 || savedModel != activeModel) {
        LOGE("load_into_calc: State model mismatch: saved='%c' active='%c'. Ignoring state (%s)",
             savedModel ? savedModel : '?', activeModel ? activeModel : '?', path);
        fclose(f);
        return false;
    }

    int rc = tilem_calc_load_state(calc, f, f);
    fclose(f);
    return rc == 0;
}

// Try <finalPath>, then <finalPath>.bak, then fall back to a clean controlled
// start. Returns true if a saved state was restored, false if a clean start
// was performed (the emulator is still usable in that case).
static bool load_state_with_recovery(const char* finalPath) {
    if (!calc) return false;
    const std::string bakPath = std::string(finalPath) + ".bak";

    std::unique_lock<std::mutex> lock(emulatorMutex);

    // A program transfer holds a link session for its whole duration. This
    // routine is the app's ROUTINE startup/resume state-restore (not an
    // explicit user teardown), and it fires on every onStart(); the file-picker
    // round-trip makes it run at almost the same instant as an import. If a
    // transfer is in flight, DO NOT invalidate/reload: the calc is already
    // booted and actively driven over the link, so overwriting its RAM from a
    // disk snapshot mid-transfer is never correct - it would just corrupt the
    // program being sent and hand the import an rc=10. Skip this restore; the
    // saved state is untouched on disk and applies on the next clean start.
    // (Explicit teardown - stopEmulator()/retire_calc() - is unaffected and
    // still cancels an in-flight transfer as designed.)
    if (g_calcActiveUsers > 0) {
        LOGW("RetroCalcTransfer STATE_LOAD_SKIP reason=link_session_active activeUsers=%d "
             "linkBusy=%d gen=%llu - not disturbing an in-flight transfer",
             g_calcActiveUsers, (int) g_linkBusy.load(),
             (unsigned long long) g_calcGeneration.load());
        return false;
    }

    // Reloading rewrites the calc's whole RAM/register/mapping state. Cancel any
    // in-flight link transfer and WAIT for it to leave its calc-using section
    // before we touch the state, then republish a fresh generation on the way
    // out so the next transfer can bind to the reloaded instance.
    invalidate_calc_generation("load_state_with_recovery");
    if (g_calcActiveUsers > 0) {
        LOGW("load_state_with_recovery: waiting for %d active link session(s)", g_calcActiveUsers);
        g_calcIdleCv.wait(lock, [] { return g_calcActiveUsers == 0; });
    }
    struct Republish { ~Republish() {
        g_calcGeneration.fetch_add(1);
        clear_transfer_cancel("load_state_with_recovery/Republish");
    } } _republish;

    if (load_into_calc(finalPath)) {
        LOGI("load_state_with_recovery: restored primary state");
        g_stateOnDiskGood.store(true);
        g_stateDirty.store(false);
        return true;
    }
    LOGE("load_state_with_recovery: primary state missing/corrupt, trying backup");

    if (load_into_calc(bakPath.c_str())) {
        LOGI("load_state_with_recovery: restored backup state");
        // Re-publish the good backup as the primary on the next autosave.
        g_stateOnDiskGood.store(false);
        g_stateDirty.store(false);
        return true;
    }
    LOGE("load_state_with_recovery: backup missing/corrupt, performing clean start");

    tilem_calc_reset(calc);
    apply_model_reset(calc, g_model_id);
    tilem_z80_set_speed(calc, 6000);
    tilem_z80_set_timer(calc, WAKE_TIMER_ID, 20000, 20000, 0);
    tilem_z80_set_timer_period(calc, WAKE_TIMER_ID, 20000);
    reset_apd_state();
    g_stateOnDiskGood.store(false);
    g_stateDirty.store(false);
    return false;
}

/// === State-save ===
bool tilem_save_state(const char* directory) {
    if (!calc || currentRomPath.empty()) {
        LOGE("tilem_save_state: calc is null or currentRomPath is empty");
        return false;
    }

    const char* model_name = get_model_name_from_id(g_model_id);
    std::string state_path = std::string(directory);

    LOGD("tilem_save_state: model = %s", model_name);
    LOGD("tilem_save_state: will save to %s", state_path.c_str());

    FILE* dummyRom = tmpfile();
    if (!dummyRom) {
        LOGE("tilem_save_state: failed to create dummyRom tmpfile");
        return false;
    }

    FILE* saveFile = fopen(state_path.c_str(), "wb");
    if (!saveFile) {
        LOGE("tilem_save_state: failed to open %s for writing", state_path.c_str());
        fclose(dummyRom);
        return false;
    }

    int result = tilem_calc_save_state(calc, dummyRom, saveFile);
    fclose(dummyRom);
    fclose(saveFile);

    if (result != 0) {
        LOGE("tilem_save_state: tilem_calc_save_state failed with code %d", result);
        return false;
    }

    LOGD("tilem_save_state: state saved successfully to %s", state_path.c_str());
    return true;
}

// === State-load ===
// NOTE: legacy / currently unused - the live path is loadState() ->
// load_state_with_recovery(), which reuses `calc` under emulatorMutex. Kept
// only so an accidental re-wiring doesn't reintroduce an unsynchronised free:
// the global is invalidated (generation bump + null) under emulatorMutex before
// the free, so no stepping thread can hold a usable reference across it.
bool tilem_load_state(const char* directory) {
    if (currentRomPath.empty()) {
        LOGE("tilem_load_state: currentRomPath is empty");
        return false;
    }

    const char* model_name = get_model_name_from_id(g_model_id);
    std::string state_path = std::string(directory);

    LOGE("tilem_load_state: model = %s", model_name);
    LOGE("tilem_load_state: loading from %s", state_path.c_str());
    LOGE("tilem_load_state: currentRomPath = %s", currentRomPath.c_str());

    TilemCalc* stale = nullptr;
    {
        std::unique_lock<std::mutex> lk(emulatorMutex);
        stale = retire_calc(lk, "tilem_load_state");   // cancel + CV-wait + null global
    }
    for (int w = 0; g_loopThreadActive.load() && w < 800; w += 5)
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
    if (stale) {
        LOGE("tilem_load_state: freeing existing calc instance");
        tilem_calc_free(stale);
    }

    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        calc = tilem_calc_new(g_model_id);
        globalCalc = calc;
    }
    if (!calc) {
        LOGE("tilem_load_state: tilem_calc_new returned null");
        return false;
    }
    reset_apd_state();

    apply_model_reset(calc, g_model_id);

    FILE* romfile = fopen(currentRomPath.c_str(), "rb");
    if (!romfile) {
        LOGE("tilem_load_state: failed to open ROM: %s", currentRomPath.c_str());
        return false;
    }

    FILE* saveFile = fopen(state_path.c_str(), "rb");
    if (!saveFile) {
        LOGE("tilem_load_state: failed to open save state: %s", state_path.c_str());
        fclose(romfile);
        return false;
    }

    int result = tilem_calc_load_state(calc, romfile, saveFile);
    fclose(romfile);
    fclose(saveFile);

    if (result != 0) {
        LOGE("tilem_load_state: tilem_calc_load_state failed with code %d", result);
        return false;
    }

    LOGE("tilem_load_state: state loaded successfully from %s", state_path.c_str());
    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        g_calcGeneration.fetch_add(1);
        clear_transfer_cancel("tilem_load_state");
        emulatorRunning = true;
    }
    std::thread(run_emulator_loop).detach();
    return true;
}

// === LCD-hantering ===
void convert_lcd_to_bw_pixels(TilemLCDBuffer* lcd, std::vector<uint8_t>& out) {
    size_t w = lcd->width, h = lcd->height, stride = lcd->rowstride;
    out.resize(w * h);
    for (size_t y = 0; y < h; ++y) {
        for (size_t x = 0; x < w; ++x) {
            byte value = lcd->data[y * stride + x];
            out[y * w + x] = (value != 0) ? 0xFF : 0x00;
        }
    }
}
// Snapshot the LCD exactly as the on-screen renderer sees it: same
// tilem_lcd_get_frame1() call, same convert_lcd_to_bw_pixels() packing (one
// byte per pixel, row-major, 0x00/0xFF). Does not step the Z80 - just reads
// the controller's current display memory. Caller must hold emulatorMutex.
static bool capture_lcd_frame_locked(TilemCalc* c, std::vector<uint8_t>& out) {
    if (!c || !c->lcdmem) return false;
    TilemLCDBuffer* lcd = tilem_lcd_buffer_new();
    if (!lcd) return false;
    tilem_lcd_get_frame1(c, lcd);
    if (!lcd->data) {
        tilem_lcd_buffer_free(lcd);
        return false;
    }
    convert_lcd_to_bw_pixels(lcd, out);
    tilem_lcd_buffer_free(lcd);
    return true;
}

void send_lcd_frame(TilemCalc* calc, JNIEnv* env) {
    if (!calc || !calc->lcdmem || !env || !g_lcdUtilsClass) return;

    std::vector<uint8_t> pixelData;
    if (!capture_lcd_frame_locked(calc, pixelData)) return;

    jsize size = static_cast<jsize>(pixelData.size());
    jbyteArray frameArray = env->NewByteArray(size);
    if (!frameArray) return;

    env->SetByteArrayRegion(frameArray, 0, size, reinterpret_cast<jbyte*>(pixelData.data()));

    // ✅ Anropa nativeReceiveFrame i LcdUtils (global referens)
    jmethodID mid = env->GetStaticMethodID(g_lcdUtilsClass, "nativeReceiveFrame", "([B)V");
    if (!mid) {
        LOGE("send_lcd_frame: nativeReceiveFrame method not found in LcdUtils!");
        env->DeleteLocalRef(frameArray);
        return;
    }

    env->CallStaticVoidMethod(g_lcdUtilsClass, mid, frameArray);
    env->DeleteLocalRef(frameArray);
}
void lcd_update_loop() {
    if (!g_vm) return;

    JNIEnv* env = nullptr;
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return;

    LOGI("lcd_update_loop: started");

    const int INITIAL_DELAY_FRAMES = 10; // Vänta ~200ms för att undvika skräptecken
    const int FRAME_INTERVAL_MS = 20;

    int frameCount = 0;

    while (true) {
        {
            std::lock_guard<std::mutex> lock(emulatorMutex);
            if (!emulatorRunning) break;
        }

        // ✅ Kontrollera både LCD-aktivitet och att vi väntat tillräckligt
        if (calc->lcd.active && frameCount >= INITIAL_DELAY_FRAMES) {
            send_lcd_frame(calc, env);
        }

        frameCount++;
        std::this_thread::sleep_for(std::chrono::milliseconds(FRAME_INTERVAL_MS));
    }

    g_vm->DetachCurrentThread();
    LOGI("lcd_update_loop: exiting");
}

void lcd_update_loop_old() {
    if (!g_vm) return;
    JNIEnv* env = nullptr;
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return;
    const int LCD_LOOP_INTERVAL_MS = 40;
    while (true) {
        {
            std::lock_guard<std::mutex> lock(emulatorMutex);
            if (!emulatorRunning) break;
        }
        send_lcd_frame(calc, env);
        std::this_thread::sleep_for(std::chrono::milliseconds(LCD_LOOP_INTERVAL_MS));
    }
    g_vm->DetachCurrentThread();
}

void watchdog_loop() {
    while (emulatorRunning) {
        std::this_thread::sleep_for(std::chrono::seconds(2));

        auto now = std::chrono::steady_clock::now();
        auto delta = std::chrono::duration_cast<std::chrono::seconds>(now - g_status.lastUpdate).count();

        if (delta > 3) {
            LOGE("WATCHDOG: LCD appears frozen. Restarting emulator.");
            emulatorRunning = false;
            break; // Emulator loop will exit
        }
    }
}

void run_emulator_loop() {
    if (!g_vm) return;
    JNIEnv* env = nullptr;
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return;
    g_loopThreadActive.store(true);

    std::thread(lcd_update_loop).detach();
    std::thread(watchdog_loop).detach();

    const int FRAME_INTERVAL_MS = 20;
    auto nextFrameTime = std::chrono::steady_clock::now();
    // tilem_z80_run_time() takes *simulated* microseconds, so requesting
    // exactly FRAME_INTERVAL_MS worth of simulated time per FRAME_INTERVAL_MS
    // of real time would be genuine 1.0x real-time - but the app's original,
    // long-shipped default pace (no speed control at all) ran at 1.5x that,
    // and that pace is what users already know as "normal", so it is what
    // "100%" is calibrated to here, not literal 1:1 real time.
    // g_speedMultiplier scales this baseline; re-read every frame so a live
    // speed change (setEmulationSpeed) takes effect on the very next tick -
    // no restart, no separate rebase needed, since the wall-clock tick
    // schedule below never depends on speed.
    const int TRUE_REALTIME_US_PER_FRAME = FRAME_INTERVAL_MS * 1000;
    const int BASE_US_PER_FRAME = (int) (TRUE_REALTIME_US_PER_FRAME * 1.5f);
    const int CHUNK_COUNT = 200;
    int framesWithoutUserInput = 0;

    // Anti-APD state (see notes near g_lastUserKeyMs).
    const int  ON_PULSE_COOLDOWN_FRAMES = 12;    // ~250 ms between ON pulses
    const int  ON_PULSE_HOLD_FRAMES     = 2;     // ~40 ms held before release
    const long APD_MANUAL_OFF_GRACE_MS  = 4000;  // key within this window => manual OFF
    bool wasPoweredOff   = false;
    bool userPoweredOff  = false;
    int  onPulseCooldown = 0;
    int  onPulseHoldLeft = 0;   // >0 while an ON pulse is being held down

    // Diagnostic only - verifies the speed multiplier actually paces at the
    // requested simulated/wall ratio (see setEmulationSpeed()). Windowed
    // (since the last log line), not cumulative-since-launch, so a live
    // speed change is reflected within ~1s instead of slowly dragging a
    // long-running average toward the new target.
    auto pacingWindowStart = std::chrono::steady_clock::now();
    long long simUsSinceLastLog = 0;

    while (true) {
        {
            // Hold emulatorMutex around the CPU stepping and any poking of calc
            // state, so a concurrent state save/load always observes a
            // consistent, non-mid-instruction snapshot.
            std::lock_guard<std::mutex> lock(emulatorMutex);
            if (!emulatorRunning) break;

            g_status.lastUpdate = std::chrono::steady_clock::now();

            // While a link transfer is running it drives the CPU itself; skip
            // our own stepping / key injection but keep the watchdog fed.
            if (!g_linkBusy.load()) {

            float speed = g_speedMultiplier.load();
            int usThisFrame = (int) (BASE_US_PER_FRAME * speed);
            int chunkUs = usThisFrame / CHUNK_COUNT;
            for (int i = 0; i < CHUNK_COUNT; ++i) {
                tilem_z80_run_time(calc, chunkUs, nullptr);
            }
            simUsSinceLastLog += usThisFrame;

            framesWithoutUserInput++;

            // 🔍 Kontrollera CPU-tillstånd
            bool isHalted = calc->z80.halted;
            bool interruptsEnabled = calc->z80.r.iff1;
            unsigned short pc = calc->z80.r.pc.d;

            if (framesWithoutUserInput % 50 == 0) {
                auto now = std::chrono::steady_clock::now();
                double wallSec = std::chrono::duration<double>(now - pacingWindowStart).count();
                double simSec = simUsSinceLastLog / 1e6;
                LOGD("Z80 status: PC=0x%04X HALT=%d IFF1=%d | pacing: sim=%.2fs wall=%.2fs ratio=%.2f (target=%.2f)",
                     pc, isHalted, interruptsEnabled, simSec, wallSec, simSec / wallSec, speed);
                pacingWindowStart = now;
                simUsSinceLastLog = 0;
            }

            // --- Anti-APD ------------------------------------------------
            // "Powered off" is exactly the state APD (or a manual OFF) leaves
            // the calc in: CPU halted with the software power flag cleared.
            // A normally idling calc (halted but poweronhalt still set, just
            // waiting for the next timer interrupt) is left completely alone.
            bool poweredOff = isHalted && !calc->poweronhalt;

            if (poweredOff && !wasPoweredOff) {
                // Transition into the off state. If the user pressed a key just
                // before, treat it as a deliberate OFF and leave it off until
                // the ON key is pressed again; otherwise it is APD.
                long sinceKeyMs = now_ms() - g_lastUserKeyMs.load();
                userPoweredOff = (sinceKeyMs <= APD_MANUAL_OFF_GRACE_MS);
                g_userPoweredOff.store(userPoweredOff);
                LOGI("run_emulator_loop: calc powered off (%s)",
                     userPoweredOff ? "manual, staying off" : "APD, waking");
                onPulseCooldown = 0;
            }
            if (!poweredOff) {
                userPoweredOff = g_userPoweredOff.load();  // ON key clears it
            }

            // Release a held pulse once it's had ON_PULSE_HOLD_FRAMES of real
            // stepping (the tilem_z80_run_time() call above already ran this
            // iteration) to actually reach and service the keyboard-matrix
            // interrupt. An immediate press+release with no intervening
            // stepping never gives the Z80 a chance to observe the edge - see
            // wakeCalculator()'s doc comment for the same failure mode.
            if (onPulseHoldLeft > 0 && --onPulseHoldLeft == 0) {
                tilem_release_key(calc, TILEM_KEY_ON);
            }
            if (poweredOff && !userPoweredOff && onPulseHoldLeft == 0) {
                if (--onPulseCooldown <= 0) {
                    // Same effect as TilEm's tilem_em_wake_up(): a held ON pulse.
                    tilem_press_key(calc, TILEM_KEY_ON);
                    onPulseHoldLeft = ON_PULSE_HOLD_FRAMES;
                    onPulseCooldown = ON_PULSE_COOLDOWN_FRAMES;
                }
            }
            wasPoweredOff = poweredOff;

            }  // end if (!g_linkBusy)
        }

        std::this_thread::sleep_until(nextFrameTime);
        nextFrameTime += std::chrono::milliseconds(FRAME_INTERVAL_MS);
    }

    g_loopThreadActive.store(false);
    g_vm->DetachCurrentThread();
    LOGI("run_emulator_loop: emulator thread exiting");
}
void run_emulator_loop_old() {
    if (!g_vm) return;
    JNIEnv* env = nullptr;
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) return;

    std::thread(lcd_update_loop).detach();

    const int FRAME_INTERVAL_MS = 20;
    auto nextFrameTime = std::chrono::steady_clock::now();
    const int cpu_cycles_per_frame = 50000;
    const int CHUNK_COUNT = 200;
    const int CHUNK_CYCLES = cpu_cycles_per_frame / CHUNK_COUNT;

    while (true) {
        {
            std::lock_guard<std::mutex> lock(emulatorMutex);
            if (!emulatorRunning) break;
        }

        for (int i = 0; i < CHUNK_COUNT; ++i) {
            tilem_z80_run_time(calc, CHUNK_CYCLES, nullptr);
        }

        std::this_thread::sleep_until(nextFrameTime);
        nextFrameTime += std::chrono::milliseconds(FRAME_INTERVAL_MS);
    }

    g_vm->DetachCurrentThread();
    LOGI("run_emulator_loop: emulator thread exiting");
}

// === JNI-anrop ===
extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_nativeSetCallback(JNIEnv* env, jobject) {
    if (!g_lcdUtilsClass) {
        jclass local = env->FindClass("com/retrocalc/app/util/LcdUtils");

        if (local) {
            g_lcdUtilsClass = reinterpret_cast<jclass>(env->NewGlobalRef(local));
            env->DeleteLocalRef(local);
        } else {
            LOGE("Java_com_retrocalc_app_jni_TilemJniBridge_nativeSetCallback: LcdUtils class not found!");
        }
    }
}



extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_validateRom(JNIEnv* env, jobject, jstring romPath) {
    return get_model_id_from_jstring(env, romPath) != 0 ? JNI_TRUE : JNI_FALSE;
}

// RÄTT: matchar com.retrocalc.app.jni.TilemJniBridge.getRomModelId(String)
extern "C" JNIEXPORT jchar JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_getRomModelId(JNIEnv* env, jobject, jstring romPath) {
    return (jchar)get_model_id_from_jstring(env, romPath);
}


extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_startEmulator_old(JNIEnv* env, jobject, jstring romPath) {
    std::lock_guard<std::mutex> lock(emulatorMutex);

    if (emulatorRunning) {
        LOGW("Java_com_retrocalc_app_jni_TilemJniBridge_startEmulator: emulator already running, skipping");
        return JNI_FALSE;
    }

    const char* path = env->GetStringUTFChars(romPath, nullptr);
    currentRomPath = path;
    g_model_id = get_model_id_from_path(path);
    env->ReleaseStringUTFChars(romPath, path);

    if (g_model_id == 0) {
        LOGE("Java_com_retrocalc_app_jni_TilemJniBridge_startEmulator: ogiltig ROM");
        return JNI_FALSE;
    }

    calc = tilem_calc_new(g_model_id);
    globalCalc = calc;
    if (!calc || !tilem_calc_load_rom(calc, currentRomPath.c_str())) {
        LOGE("Java_com_retrocalc_app_jni_TilemJniBridge_startEmulator: kunde inte skapa/ladda kalkylator");
        return JNI_FALSE;
    }
apply_model_reset(calc, g_model_id);
tilem_z80_set_speed(calc, 6 );
    // tilem_z80_run_time(calc, 50000, nullptr);
   //  send_lcd_frame(calc, env);

    // const int WAKE_INTERVAL_US = 20 * 1000;
    // tilem_z80_set_timer(calc, WAKE_TIMER_ID, WAKE_INTERVAL_US, WAKE_INTERVAL_US, 0);
    // tilem_z80_set_timer_period(calc, WAKE_TIMER_ID, WAKE_INTERVAL_US);

    if (!calc->lcd.active) {
        tilem_press_key(calc, TILEM_KEY_ON);
        tilem_release_key(calc, TILEM_KEY_ON);
    }

    emulatorRunning = true;
    std::thread(run_emulator_loop).detach();
    LOGI("Java_com_retrocalc_app_jni_TilemJniBridge_startEmulator: emulator started");

    return JNI_TRUE;
}


// Shared implementation for startEmulator() (auto-detect) and
// startEmulatorWithModel() (explicit override, e.g. from a user's manual
// model choice saved for this ROM - see RomUtils/romPickerLauncher). Passing
// overrideModelId==0 means "use tilem_guess_rom_type()'s own detection".
//
// Does its OWN locking - callers must NOT hold emulatorMutex. Returns JNI_FALSE
// (without disturbing the running emulator) if one is already running.
static jboolean start_emulator_impl(const char* path, char overrideModelId) {
    currentRomPath = path;
    g_model_id = (overrideModelId != 0) ? overrideModelId : get_model_id_from_path(path);

    if (g_model_id == 0) {
        LOGE("startEmulator: invalid ROM");
        return JNI_FALSE;
    }

    // Retire any previous instance under the hard lifetime guarantee: cancel +
    // wait for every active link session to leave, THEN take ownership of the
    // old pointer and free it outside the lock. No use-after-free window.
    TilemCalc* stale = nullptr;
    {
        std::unique_lock<std::mutex> lk(emulatorMutex);
        if (emulatorRunning && calc) {
            LOGW("startEmulator: emulator already running");
            return JNI_FALSE;
        }
        stale = retire_calc(lk, "startEmulator");   // emulatorRunning=false, calc=nullptr
    }
    // Wait out the outgoing run_emulator_loop() thread (separate flag) BEFORE
    // freeing, so nothing can still be stepping the old instance.
    for (int w = 0; g_loopThreadActive.load() && w < 800; w += 5)
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
    if (stale) {
        tilem_calc_free(stale);
        LOGI("start_emulator_impl: retired previous calc instance");
    }

    // Build + init the new instance entirely on a LOCAL pointer - it is not
    // visible to any other thread until the locked publish block below.
    TilemCalc* nc = tilem_calc_new(g_model_id);
    if (!nc || !tilem_calc_load_rom(nc, currentRomPath.c_str())) {
        LOGE("startEmulator: failed to load calculator");
        if (nc) tilem_calc_free(nc);
        return JNI_FALSE;
    }
    apply_model_reset(nc, g_model_id);
    tilem_z80_set_speed(nc, 6000);
    const int WAKE_INTERVAL_US = 20000; // 20ms ≈ 50Hz
    tilem_z80_set_timer(nc, WAKE_TIMER_ID, WAKE_INTERVAL_US, WAKE_INTERVAL_US, 0);
    tilem_z80_set_timer_period(nc, WAKE_TIMER_ID, WAKE_INTERVAL_US);
    if (!nc->lcd.active) {
        tilem_press_key(nc, TILEM_KEY_ON);
        tilem_release_key(nc, TILEM_KEY_ON);
    }

    // Publish under emulatorMutex: fresh generation, cancel lifted, calc live.
    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        calc = nc;
        globalCalc = nc;
        g_calcGeneration.fetch_add(1);
        clear_transfer_cancel("start_emulator_impl/publish");
        emulatorRunning = true;
        g_status.lastUpdate = std::chrono::steady_clock::now();
    }
    reset_apd_state();
    LOGI("startEmulator: model='%c' (%s)", g_model_id, nc->hw.desc);

    std::thread([] {
        try {
            run_emulator_loop();
        } catch (const std::exception& ex) {
            LOGE("startEmulator: Emulator crashed: %s", ex.what());
            emulatorRunning = false;
        } catch (...) {
            LOGE("startEmulator: Emulator crashed: unknown error");
            emulatorRunning = false;
        }
    }).detach();

    LOGI("startEmulator: emulator started (gen=%llu)",
         (unsigned long long) g_calcGeneration.load());
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_startEmulator(JNIEnv* env, jobject, jstring romPath) {
    // start_emulator_impl() does its own locking + hard retire of any previous
    // instance - do NOT hold emulatorMutex here (its retire_calc() waits on a
    // condition variable that other threads must be able to acquire the mutex
    // to satisfy).
    const char* path = env->GetStringUTFChars(romPath, nullptr);
    jboolean ok = start_emulator_impl(path, 0);   // 0 = auto-detect
    env->ReleaseStringUTFChars(romPath, path);
    return ok;
}

// Same as startEmulator() but skips tilem_guess_rom_type() and uses the given
// model_id directly - for a ROM the user already resolved (accepted a
// detected model, or chose one manually) via RomUtils' per-ROM model_id
// storage. modelId==0 still means "auto-detect", same as startEmulator().
extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_startEmulatorWithModel(JNIEnv* env, jobject, jstring romPath, jchar modelId) {
    const char* path = env->GetStringUTFChars(romPath, nullptr);
    jboolean ok = start_emulator_impl(path, (char) modelId);
    env->ReleaseStringUTFChars(romPath, path);
    return ok;
}

// Boot-sequence-only ON pulse: same effect as pressKey(ON), but deliberately
// does NOT call note_user_key(). A freshly booted calc can legitimately HALT
// again within milliseconds of this pulse (idling, waiting for the next timer
// tick, before TI-OS has even drawn its first screen) - if that had counted
// as "the user's last real key", the anti-APD manual-off heuristic in
// run_emulator_loop would misread that ordinary post-boot halt as "user
// pressed ON then immediately OFF", leaving the calc stuck off until a real,
// separate ON press. Only RetroCalc's own boot orchestration (startIfRomValid)
// should call this - genuine user presses must keep going through pressKey().
extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_wakeCalculator(JNIEnv*, jclass) {
    if (!calc) return;
    // Press and release in separate lock scopes with a real hold time in
    // between (matching pressKey()'s pattern), so the background emulator
    // loop actually gets to step the Z80 - and so service the resulting
    // keyboard-matrix interrupt - while the key is "held". Holding the mutex
    // across both halves with no gap (as a single lock_guard would) starves
    // the loop thread of the mutex for the entire pulse, so the calc can
    // never observe the press before it's already released.
    { std::lock_guard<std::mutex> lock(emulatorMutex); tilem_press_key(calc, TILEM_KEY_ON); }
    usleep(30000);
    { std::lock_guard<std::mutex> lock(emulatorMutex); tilem_release_key(calc, TILEM_KEY_ON); }
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_pressKey(JNIEnv*, jobject, jint keycode) {
    if (!calc) return;
    g_stateDirty.store(true);   // user interaction -> state may change
    note_user_key(keycode);
    // Re-check `calc` INSIDE each lock: retire_calc()/start_emulator_impl() only
    // ever null or replace the global under emulatorMutex, so a check made while
    // the lock is held is authoritative for that scope. A ROM/model switch or
    // stopEmulator()+startEmulator() can land between the outer null-check above
    // and either deref below (or during the 30 ms hold) - without this guard
    // that races a nulled `calc` straight into tilem_keypad_*_key(). Matters
    // most for a rapid off-thread caller like clipboard paste, which issues many
    // pressKey() calls back to back. No new ownership mechanism - just the
    // existing mutex + "calc is nulled under it on retire" contract.
    { std::lock_guard<std::mutex> lock(emulatorMutex); if (calc) tilem_press_key(calc, keycode); }
    usleep(30000);
    { std::lock_guard<std::mutex> lock(emulatorMutex); if (calc) tilem_release_key(calc, keycode); }
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_pressOnly(JNIEnv*, jobject, jint keycode) {
    if (!calc) return;
    g_stateDirty.store(true);
    note_user_key(keycode);
    std::lock_guard<std::mutex> lock(emulatorMutex);
    if (calc) tilem_press_key(calc, keycode);   // re-check under the lock, see pressKey()
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_releaseOnly(JNIEnv*, jobject, jint keycode) {
    if (!calc) return;
    g_stateDirty.store(true);
    note_user_key(keycode);
    std::lock_guard<std::mutex> lock(emulatorMutex);
    if (calc) tilem_release_key(calc, keycode);   // re-check under the lock, see pressKey()
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_stopEmulator(JNIEnv*, jclass) {
    {
        std::unique_lock<std::mutex> lock(emulatorMutex);
        if (!emulatorRunning) {
            LOGI("stopEmulator: no emulator running");
            return;
        }
        emulatorRunning = false;
        // Raise cancel + bump generation: an in-flight link transfer bails
        // within ~one slice (lock-free g_transferCancel check) instead of
        // waiting out the 20s DBUS deadline.
        invalidate_calc_generation("stopEmulator");
        // HARD wait: do not return until every active link session has left its
        // calc-using section. This is the guarantee that a following
        // startEmulator*/loadState can free the instance with no use-after-free.
        // `calc` itself is left alive here - paused-state code (LCD render,
        // autosave, readHomeSnapshot) still reads it until it is actually
        // replaced.
        if (g_calcActiveUsers > 0) {
            LOGW("stopEmulator: waiting for %d active link session(s)", g_calcActiveUsers);
            g_calcIdleCv.wait(lock, [] { return g_calcActiveUsers == 0; });
        }
    }

    // Wait for the outgoing run_emulator_loop() thread to leave too (separate
    // flag; it also re-checks emulatorRunning under emulatorMutex).
    int waited_ms = 0;
    while (g_loopThreadActive.load() && waited_ms < 800) {
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
        waited_ms += 5;
    }
    if (g_loopThreadActive.load())
        LOGW("stopEmulator: loop thread still active after %dms", waited_ms);
    LOGI("stopEmulator: emulator stopped (waited %dms for loop thread)", waited_ms);
}

// Load "<rom>.state", automatically falling back to "<rom>.state.bak" and then
// to a clean controlled start. Returns JNI_TRUE only if a saved state was
// restored (JNI_FALSE == emulator started clean, still usable).
extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_loadState(JNIEnv* env, jclass, jstring pathJ) {
    if (!calc) {
        LOGE("TilemJniBridge_loadState: calc is null!");
        return JNI_FALSE;
    }
    const char* path = env->GetStringUTFChars(pathJ, nullptr);
    if (!path) return JNI_FALSE;

    bool restored = load_state_with_recovery(path);
    env->ReleaseStringUTFChars(pathJ, path);

    LOGI("TilemJniBridge_loadState: restored = %d", restored);
    return restored ? JNI_TRUE : JNI_FALSE;
}

// Forced transactional save (used on background/onStop and explicit saves).
extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_saveState(JNIEnv* env, jclass, jstring pathJ) {
    if (!calc) {
        LOGE("TilemJniBridge_saveState: calc is null");
        return JNI_FALSE;
    }
    const char* path = env->GetStringUTFChars(pathJ, nullptr);
    if (!path) return JNI_FALSE;

    bool ok = save_state_atomic(path);
    if (ok) g_stateDirty.store(false);
    env->ReleaseStringUTFChars(pathJ, path);

    LOGI("TilemJniBridge_saveState: ok = %d", ok);
    return ok ? JNI_TRUE : JNI_FALSE;
}

// Periodic autosave: writes only if the state has actually been touched since
// the last successful save. Returns JNI_TRUE if the on-disk state is up to date
// afterwards (including the "nothing to do" case).
extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_autosaveIfDirty(JNIEnv* env, jclass, jstring pathJ) {
    if (!calc) return JNI_FALSE;
    if (!g_stateDirty.load()) {
        LOGD("TilemJniBridge_autosaveIfDirty: not dirty, skipping");
        return JNI_TRUE;
    }
    const char* path = env->GetStringUTFChars(pathJ, nullptr);
    if (!path) return JNI_FALSE;

    bool ok = save_state_atomic(path);
    env->ReleaseStringUTFChars(pathJ, path);
    if (ok) g_stateDirty.store(false);

    LOGI("TilemJniBridge_autosaveIfDirty: ok = %d", ok);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_isStateDirty(JNIEnv*, jclass) {
    return g_stateDirty.load() ? JNI_TRUE : JNI_FALSE;
}

// ===========================================================================
// TI link: import a .8xp program into the emulated calculator
//
// TilEm's own emulator core only provides the *wire* layer (emu/link.c:
// tilem_linkport_graylink_{reset,ready,send_byte,get_byte}). The DBUS packet
// protocol and .8xp parsing live in the external tilibs (libticalcs /
// libtifiles) that TilEm's GTK GUI links against - not in the vendored core.
// Rather than pull in those four libraries for one file type, this re-creates
// the minimal slice needed for a single silent variable send, modelled on
// libticalcs' calc_83.c::send_var + dbus_pkt.c.
//
// Threading: the transfer runs on the caller's (Kotlin worker) thread. It
// takes emulatorMutex only in short slices and steps the CPU itself; while it
// runs, g_linkBusy makes run_emulator_loop() stop stepping so the calc is
// never advanced from two threads.
// ===========================================================================

// return codes shared with Kotlin (TilemJniBridge.sendProgram / listPrograms /
// exportProgram / linkLastError)
enum {
    LINK_OK            = 0,
    LINK_ERR_NOT_READY = 1,   // emulator not started
    LINK_ERR_READ      = 2,   // no/empty bytes
    LINK_ERR_BADFILE   = 3,   // not a valid .8xp
    LINK_ERR_WRONGTYPE = 4,   // valid TI file but not a program
    LINK_ERR_XFER      = 5,   // link transfer failed (timeout / bad packet / checksum)
    LINK_ERR_REJECTED  = 6,   // calc refused the request / program disappeared
    LINK_ERR_DIR       = 7,   // directory request failed
    LINK_ERR_BUILD     = 8,   // failed to construct a valid .8xp
    LINK_ERR_UNSUPPORTED_ROM = 9,   // active ROM is not the verified transfer reference
    LINK_ERR_CANCELLED = 10,  // deliberately interrupted (stopEmulator / ROM switch / load state)
};

// Mirrors RomUtils.supportsProgramTransfer() for the currently active ROM.
// Kotlin is the single source of truth (content-hash based, see RomUtils.kt) -
// this flag is only a native-side backstop against stale/direct JNI calls that
// bypass the UI's own check, kept in sync from setProgramTransferAllowed()
// whenever the active ROM starts or changes.
static std::atomic<bool> g_programTransferAllowed{false};

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_setProgramTransferAllowed(JNIEnv*, jclass, jboolean allowed) {
    g_programTransferAllowed.store(allowed == JNI_TRUE);
    LOGI("setProgramTransferAllowed: %s", allowed == JNI_TRUE ? "true" : "false");
}

// Single gate all link entry points use.
static bool transfer_allowed() {
    return g_programTransferAllowed.load();
}

// DBUS constants (from tilibs dbus_pkt.h).
//   PC_TI83  = 0x03  (plain TI-83 - older/simpler DBUS variant it shares with TI-82)
//   PC_TI83p = PC_TI84p = 0x23  (TI-83 Plus, Plus SE, TI-84 Plus, Plus SE, and
//                                 the Nspire-84+-mode core, which shares that OS family)
// Verified against the local libticalcs2-1.1.7 reference (src/dbus_pkt.h) -
// TI-83 is the only one of our five target models that differs.
static byte dbus_pc_device_id() {
    if (calc && calc->hw.model_id == TILEM_CALC_TI83) return 0x03;
    return 0x23;
}
static const byte DB_CMD_VAR  = 0x06;
static const byte DB_CMD_CTS  = 0x09;
static const byte DB_CMD_XDP  = 0x15;
static const byte DB_CMD_SKP  = 0x36;
static const byte DB_CMD_ACK  = 0x56;
static const byte DB_CMD_ERR  = 0x5A;
static const byte DB_CMD_EOT  = 0x92;
static const byte DB_CMD_REQ  = 0xA2;
static const byte DB_CMD_RTS  = 0xC9;
static const byte DB_TYPE_DIR = 0x19;   // directory listing request (TI83p_DIR)

// Last transfer's result code, read from Kotlin via linkLastError().
static std::atomic<int> g_lastLinkError{0};

static const int  LINK_SLICE_US   = 2000;         // sim time stepped per slice
static std::chrono::steady_clock::time_point g_linkDeadline;

static bool link_deadline_passed() {
    return std::chrono::steady_clock::now() >= g_linkDeadline;
}

// Step the CPU one slice with emulatorMutex held. Returns the z80 stop reason
// (or TILEM_STOP_LINK_ERROR if the emulator is gone, to abort the transfer).
//
// NOTE: TI-83 (model '3') program transfer currently times out here after the
// calc's OS abandons its own receive routine mid-transfer and returns to its
// normal keyboard-idle HALT - confirmed as an inherited TilEm x3-core
// limitation (identical to unmodified upstream TilEm), not a RetroCalc DBUS
// bug. Do not "fix" this by force-waking the calc from here: an earlier
// attempt just made the calc re-enter the off state immediately on every
// retry. The real fix needs the actual TI-83 ROM receive-routine exit branch
// identified first.
// Diagnostic: log the FIRST time a transfer's stepping/IO aborts because the
// calc session went away, with the exact reason (cancel flag / gen bump / calc
// swap / emulator stopped). One line per session. Reads are lock-free (benign
// for a log line); this is temporary RetroCalcTransfer instrumentation.
static thread_local bool t_xferAbortLogged = false;
static void xfer_note_abort(const char* where) {
    if (t_xferAbortLogged) return;
    t_xferAbortLogged = true;
    LOGI("RetroCalcTransfer XFER_ABORT where=%s reason=%s tid=%ld sessionGen=%llu curGen=%llu "
         "cancel=%d emulatorRunning=%d calc=%p xferCalc=%p activeUsers=%d linkBusy=%d",
         where, link_live_reason_locked(), tj_tid(),
         (unsigned long long) t_xferGen, (unsigned long long) g_calcGeneration.load(),
         (int) g_transferCancel.load(), (int) emulatorRunning,
         (void*) calc, (void*) t_xferCalc, g_calcActiveUsers, (int) g_linkBusy.load());
}

static dword link_step_slice() {
    if (g_transferCancel.load()) { xfer_note_abort("link_step_slice/cancel"); return TILEM_STOP_LINK_ERROR; }
    std::lock_guard<std::mutex> lk(emulatorMutex);
    if (!link_calc_live_locked()) { xfer_note_abort("link_step_slice/liveness"); return TILEM_STOP_LINK_ERROR; }
    dword sr = tilem_z80_run_time(calc, LINK_SLICE_US, nullptr);
    g_status.lastUpdate = std::chrono::steady_clock::now();
    return sr;
}

// Clock one byte out to the calc. 0 on success, -1 on timeout/error/cancel.
static int link_send_byte(byte value) {
    // wait until the graylink is idle, then submit
    for (;;) {
        if (g_transferCancel.load()) { xfer_note_abort("link_send_byte/cancel"); return -1; }
        {
            std::lock_guard<std::mutex> lk(emulatorMutex);
            if (!link_calc_live_locked()) { xfer_note_abort("link_send_byte/liveness"); return -1; }
            if (tilem_linkport_graylink_ready(calc)) {
                if (tilem_linkport_graylink_send_byte(calc, value) != 0) return -1;
                break;
            }
        }
        if (link_deadline_passed()) return -1;
        if (link_step_slice() & TILEM_STOP_LINK_ERROR) return -1;
        std::this_thread::yield();
    }
    // wait until it has been fully clocked out
    for (;;) {
        if (g_transferCancel.load()) { xfer_note_abort("link_send_byte2/cancel"); return -1; }
        {
            std::lock_guard<std::mutex> lk(emulatorMutex);
            if (!link_calc_live_locked()) { xfer_note_abort("link_send_byte2/liveness"); return -1; }
            if (tilem_linkport_graylink_ready(calc)) return 0;
        }
        if (link_deadline_passed()) return -1;
        if (link_step_slice() & TILEM_STOP_LINK_ERROR) return -1;
        std::this_thread::yield();
    }
}

// Clock one byte in from the calc. 0..255 on success, -1 on timeout/error/cancel.
static int link_get_byte() {
    for (;;) {
        if (g_transferCancel.load()) { xfer_note_abort("link_get_byte/cancel"); return -1; }
        {
            std::lock_guard<std::mutex> lk(emulatorMutex);
            if (!link_calc_live_locked()) { xfer_note_abort("link_get_byte/liveness"); return -1; }
            int v = tilem_linkport_graylink_get_byte(calc);
            if (v >= 0) return v;
        }
        if (link_deadline_passed()) return -1;
        if (link_step_slice() & TILEM_STOP_LINK_ERROR) return -1;
        std::this_thread::yield();
    }
}

// Send a DBUS packet PC->calc. data == nullptr => 4-byte no-data packet.
static int dbus_pkt_send(byte cmd, const byte* data, int len) {
    if (link_send_byte(dbus_pc_device_id())) return -1;
    if (link_send_byte(cmd)) return -1;
    if (!data) {
        if (link_send_byte(0x00)) return -1;
        if (link_send_byte(0x00)) return -1;
        return 0;
    }
    if (link_send_byte((byte)(len & 0xFF))) return -1;
    if (link_send_byte((byte)((len >> 8) & 0xFF))) return -1;
    uint16_t sum = 0;
    for (int i = 0; i < len; i++) {
        if (link_send_byte(data[i])) return -1;
        sum = (uint16_t)(sum + data[i]);
    }
    if (link_send_byte((byte)(sum & 0xFF))) return -1;
    if (link_send_byte((byte)((sum >> 8) & 0xFF))) return -1;
    return 0;
}

// Receive a DBUS packet calc->PC. *cmd out; up to cap data bytes stored;
// *out_len (if non-null) = the packet's length field (data-carrying packets).
// 0 ok, -1 wire error/timeout, -2 checksum mismatch, -3 data longer than cap.
static int dbus_pkt_recv(byte* cmd, byte* data, int cap, int* out_len) {
    int h  = link_get_byte(); if (h  < 0) return -1;
    int c  = link_get_byte(); if (c  < 0) return -1;
    int ll = link_get_byte(); if (ll < 0) return -1;
    int lh = link_get_byte(); if (lh < 0) return -1;
    (void) h;
    *cmd = (byte) c;
    int n = ll | (lh << 8);
    if (out_len) *out_len = n;

    // Short packets (ACK/CTS/EOT/ERR/...) are exactly 4 bytes, no data/checksum.
    if (c == DB_CMD_ACK || c == DB_CMD_CTS || c == DB_CMD_EOT || c == DB_CMD_ERR) {
        if (out_len) *out_len = 0;
        return 0;
    }

    uint16_t sum = 0;
    int overflow = 0;
    for (int i = 0; i < n; i++) {
        int b = link_get_byte(); if (b < 0) return -1;
        sum = (uint16_t)(sum + b);
        if (data && i < cap) data[i] = (byte) b;
        else if (data) overflow = 1;
    }
    int cl = link_get_byte(); if (cl < 0) return -1;
    int ch = link_get_byte(); if (ch < 0) return -1;
    if ((uint16_t)(cl | (ch << 8)) != sum) return -2;
    return overflow ? -3 : 0;
}

// Silent single-variable send (libticalcs calc_83.c::send_var).
static int dbus_send_variable(const byte name8[8], byte type,
                              const byte* var_data, int var_size) {
    byte rts[11];
    rts[0] = (byte)(var_size & 0xFF);
    rts[1] = (byte)((var_size >> 8) & 0xFF);
    rts[2] = type;
    memcpy(rts + 3, name8, 8);

    if (dbus_pkt_send(DB_CMD_RTS, rts, 11)) return LINK_ERR_XFER;

    byte cmd;
    if (dbus_pkt_recv(&cmd, nullptr, 0, nullptr)) return LINK_ERR_XFER;   // ACK
    if (cmd != DB_CMD_ACK) return LINK_ERR_XFER;

    byte skp[4] = {0};
    if (dbus_pkt_recv(&cmd, skp, sizeof(skp), nullptr)) return LINK_ERR_XFER;  // CTS or SKP
    if (cmd == DB_CMD_SKP) {
        LOGE("dbus_send_variable: calc rejected variable (rej code %d)", skp[0]);
        return LINK_ERR_REJECTED;
    }
    if (cmd != DB_CMD_CTS) return LINK_ERR_XFER;

    if (dbus_pkt_send(DB_CMD_ACK, nullptr, 0)) return LINK_ERR_XFER;
    if (dbus_pkt_send(DB_CMD_XDP, var_data, var_size)) return LINK_ERR_XFER;

    if (dbus_pkt_recv(&cmd, nullptr, 0, nullptr)) return LINK_ERR_XFER;   // ACK
    if (cmd != DB_CMD_ACK) return LINK_ERR_XFER;

    if (dbus_pkt_send(DB_CMD_EOT, nullptr, 0)) return LINK_ERR_XFER;
    return LINK_OK;
}

// One TI-83+/84+ variable entry extracted from a container file. Payload is
// opaque - never inspected, tokenized, or modified here.
struct TiVarEntry {
    byte name[8];
    byte type;
    std::vector<byte> payload;
};

// Explicit allowlist of TI-83+/84+ variable types RetroCalc will move over the
// (already generic) DBUS silent-variable path: they are all plain RAM variables
// that use the identical RTS/CTS/XDP transfer and the identical **TI83F*
// container - payload stays opaque in both directions.
//   0x00 Real   0x01 List   0x02 Matrix   0x03 Equation/Y-var   0x04 String
//   0x05 Program 0x06 Protected program   0x07 Picture   0x08 GDB
//   0x0C Complex 0x15 AppVar 0x17 Group
// Everything else (Flash apps 0x24, OS 0x23, Backup 0x13, SendId/Cert/Clock,
// Window/Zoom/Table) needs a different protocol and is deliberately rejected
// here even though the container parser itself is type-agnostic.
static bool is_transferable_var_type(byte t) {
    switch (t) {
        case 0x00: case 0x01: case 0x02: case 0x03: case 0x04:
        case 0x05: case 0x06: case 0x07: case 0x08: case 0x0C:
        case 0x15: case 0x17:
            return true;
        default:
            return false;
    }
}

// Parse a TI-83+/84+ variable-file container and return every allowlisted
// variable entry it holds (see is_transferable_var_type), in file order.
//
// Two container signatures share the identical envelope (comment, 2-byte
// data-section length, checksum) and identical per-entry structure
// (2-byte header length, entry size, type, 8-byte name, [version+flags],
// entry size repeated, payload):
//   "**TI83F*"  single-variable files (.8xp, .8xk, ...)
//   "**TI83**"  TI-83-family files (.83p) AND grouped files (.83g/.8xg) -
//               a "group" is simply more than one entry concatenated in
//               the data section; nothing else distinguishes it from a
//               single-variable file of the same signature.
// So a single generic entry-walking loop handles .8xp, .83p and .83g/.8xg
// uniformly - a "group" file is not a special case, just N>=1 entries.
static int parse_ti_program_file(const byte* b, int n, std::vector<TiVarEntry>* out) {
    if (n < 57) return LINK_ERR_BADFILE;
    bool sig_single = memcmp(b, "**TI83F*", 8) == 0;
    bool sig_group   = memcmp(b, "**TI83**", 8) == 0;
    if (!sig_single && !sig_group) return LINK_ERR_BADFILE;

    int data_size = b[53] | (b[54] << 8);
    int end = 55 + data_size;
    if (data_size <= 0 || end > n - 2) return LINK_ERR_BADFILE;

    int p = 55;
    while (p < end) {
        if (p + 2 > end) return LINK_ERR_BADFILE;
        int hdr_len = b[p] | (b[p + 1] << 8);
        int q = p + 2;
        if (hdr_len != 0x0D && hdr_len != 0x0B) return LINK_ERR_BADFILE;
        if (q + hdr_len + 2 > end) return LINK_ERR_BADFILE;

        int entry_size = b[q] | (b[q + 1] << 8);
        byte type = b[q + 2];
        const byte* name = b + q + 3;
        q += hdr_len;

        int entry_size2 = b[q] | (b[q + 1] << 8);
        q += 2;
        if (entry_size2 != entry_size) return LINK_ERR_BADFILE;
        if (entry_size < 2 || q + entry_size > end) return LINK_ERR_BADFILE;

        if (is_transferable_var_type(type)) {   // allowlisted RAM variable
            TiVarEntry e;
            memcpy(e.name, name, 8);
            e.type = type;
            e.payload.assign(b + q, b + q + entry_size);
            out->push_back(std::move(e));
        }
        p = q + entry_size;
    }
    if (p != end) return LINK_ERR_BADFILE;
    return out->empty() ? LINK_ERR_WRONGTYPE : LINK_OK;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_sendProgram(JNIEnv* env, jclass, jbyteArray bytesJ) {
    LOGI("RetroCalcTransfer SEND_BEGIN tid=%ld transferAllowed=%d gen=%llu cancel=%d "
         "activeUsers=%d linkBusy=%d emulatorRunning=%d calc=%p",
         tj_tid(), (int) transfer_allowed(), (unsigned long long) g_calcGeneration.load(),
         (int) g_transferCancel.load(), g_calcActiveUsers, (int) g_linkBusy.load(),
         (int) emulatorRunning, (void*) calc);
    if (!transfer_allowed()) { LOGI("RetroCalcTransfer SEND_RETURN reason=unsupported_rom rc=9"); return LINK_ERR_UNSUPPORTED_ROM; }
    if (!calc || !emulatorRunning) { LOGI("RetroCalcTransfer SEND_RETURN reason=not_ready_precheck rc=1"); return LINK_ERR_NOT_READY; }
    if (!bytesJ) return LINK_ERR_READ;

    jsize n = env->GetArrayLength(bytesJ);
    if (n <= 0) return LINK_ERR_READ;
    std::vector<byte> file((size_t) n);
    env->GetByteArrayRegion(bytesJ, 0, n, reinterpret_cast<jbyte*>(file.data()));

    std::vector<TiVarEntry> entries;
    int prc = parse_ti_program_file(file.data(), (int) n, &entries);
    if (prc != LINK_OK) {
        LOGE("sendProgram: parse_ti_program_file -> %d", prc);
        return prc;
    }
    LOGI("sendProgram: %zu program entr%s found in file", entries.size(), entries.size() == 1 ? "y" : "ies");

    // RAII: g_linkBusy and the link session (calc binding + active-user count
    // that retire_calc() blocks on) are released on EVERY exit path below.
    LinkBusyGuard busy;
    if (!busy.owned) { LOGI("RetroCalcTransfer SEND_RETURN reason=linkbusy_taken rc=5"); return LINK_ERR_XFER; }
    t_xferAbortLogged = false;                         // fresh session, allow one XFER_ABORT line
    LinkSessionGuard session;
    if (!session.held) { LOGI("RetroCalcTransfer SEND_RETURN reason=session_enter_failed rc=1"); return LINK_ERR_NOT_READY; }

    // A grouped file sends several variables back to back - scale the
    // deadline with the entry count instead of a single fixed 20s budget.
    g_linkDeadline = std::chrono::steady_clock::now() + std::chrono::seconds(20 * (int) entries.size());

    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (!link_calc_live_locked()) {
            LOGI("RetroCalcTransfer SEND_RETURN reason=liveness_lost_before_send detail=%s sessionGen=%llu curGen=%llu rc=1",
                 link_live_reason_locked(), (unsigned long long) t_xferGen,
                 (unsigned long long) g_calcGeneration.load());
            return LINK_ERR_NOT_READY;   // lost the race already
        }
        // Make sure the calc is awake so its link ISR runs.
        if (calc->z80.halted && !calc->poweronhalt) {
            tilem_press_key(calc, TILEM_KEY_ON);
            tilem_release_key(calc, TILEM_KEY_ON);
        }
        tilem_linkport_graylink_reset(calc);
        calc->linkport.linkemu = TILEM_LINK_EMULATOR_GRAY;
    }

    // Send every entry in file order (matters for group files where a small
    // launcher program is meant to be sent alongside the variables it
    // references). Fail fast: stop at the first entry that doesn't transfer.
    int rc = LINK_OK;
    for (const auto& e : entries) {
        LOGI("sendProgram: sending '%.8s' type=0x%02X size=%zu", (const char*)e.name, e.type, e.payload.size());
        rc = dbus_send_variable(e.name, e.type, e.payload.data(), (int) e.payload.size());
        if (rc != LINK_OK) break;
    }

    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        // Only touch the calc if it is still ours - a concurrent ROM switch may
        // already have replaced it (link_calc_live_locked() == false then).
        if (link_calc_live_locked()) {
            calc->linkport.linkemu = TILEM_LINK_EMULATOR_NONE;
            tilem_linkport_graylink_reset(calc);
        }
    }

    // A deliberate interruption (stopEmulator / ROM switch / load state) surfaces
    // as a wire error inside dbus_*; report it distinctly so the Android layer
    // can treat an intentional stop differently from a real link failure. Never
    // rc=0 in that case.
    if (g_transferCancel.load() && rc != LINK_ERR_REJECTED) {
        LOGI("RetroCalcTransfer CANCEL_RETURN dbusRc=%d -> rc=10 tid=%ld sessionGen=%llu curGen=%llu "
             "cancel=1 calc=%p xferCalc=%p emulatorRunning=%d activeUsers=%d",
             rc, tj_tid(), (unsigned long long) t_xferGen, (unsigned long long) g_calcGeneration.load(),
             (void*) calc, (void*) t_xferCalc, (int) emulatorRunning, g_calcActiveUsers);
        rc = LINK_ERR_CANCELLED;
    }

    if (rc == LINK_OK) g_stateDirty.store(true);   // calc RAM changed
    LOGI("RetroCalcTransfer SEND_END rc=%d tid=%ld gen=%llu cancel=%d", rc, tj_tid(),
         (unsigned long long) g_calcGeneration.load(), (int) g_transferCancel.load());
    return rc;
}

// ===========================================================================
// TI link: export a program from the emulated calculator to a .8xp
//
// Reuses the same GrayLink byte-I/O + DBUS packet layer as the import path.
// Directory listing  -> libticalcs calc_73.c::get_dirlist
// Variable receive   -> libticalcs calc_73.c::recv_var  (silent REQ)
// .8xp construction  -> libtifiles files8x.c::ti8x_file_write_regular (is_ti83p)
// ===========================================================================

// Claim exclusive control of the emulator thread (g_linkBusy): run_emulator_loop
// stops stepping so only the caller advances the CPU. Wakes the calc if asleep.
// Returns false if another exclusive operation is already running.
static bool link_exclusive_begin(int deadline_secs) {
    if (!calc || !emulatorRunning) return false;
    if (g_linkBusy.exchange(true)) return false;
    // Enter a link session: bind to the live (calc, generation) AND register as
    // an active user, so a concurrent ROM/model switch makes link_step_slice()
    // abort instead of touching a freed calc, and retire_calc() blocks for us
    // before freeing.
    if (!link_session_enter()) { g_linkBusy.store(false); return false; }
    g_linkDeadline = std::chrono::steady_clock::now() + std::chrono::seconds(deadline_secs);
    std::lock_guard<std::mutex> lk(emulatorMutex);
    if (link_calc_live_locked() && calc->z80.halted && !calc->poweronhalt) {
        tilem_press_key(calc, TILEM_KEY_ON);
        tilem_release_key(calc, TILEM_KEY_ON);
    }
    return true;
}

static void link_exclusive_end() {
    link_session_leave();
    g_linkBusy.store(false);
}

// link_exclusive_begin + connect the virtual GrayLink (for DBUS transfers).
static bool link_session_begin(int deadline_secs) {
    if (!link_exclusive_begin(deadline_secs)) return false;
    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (link_calc_live_locked()) {
            tilem_linkport_graylink_reset(calc);
            calc->linkport.linkemu = TILEM_LINK_EMULATOR_GRAY;
            return true;
        }
    }
    link_exclusive_end();   // never leave g_linkBusy owned on a failed begin
    return false;
}

static void link_session_end() {
    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (link_calc_live_locked()) {
            calc->linkport.linkemu = TILEM_LINK_EMULATOR_NONE;
            tilem_linkport_graylink_reset(calc);
        }
    }
    link_exclusive_end();
}

// Build & send a 13-byte 83+/84+ variable header (REQ / VAR / RTS / DEL).
//   [size(2)] [type] [name(8)] [0x00 version] [0x80 if archived]
static int dbus_send_var_header(byte cmd, int size, byte type,
                                const byte name8[8], bool archived) {
    byte h[13] = {0};
    h[0] = (byte)(size & 0xFF);
    h[1] = (byte)((size >> 8) & 0xFF);
    h[2] = type;
    memcpy(h + 3, name8, 8);
    h[11] = 0x00;
    h[12] = archived ? 0x80 : 0x00;
    return dbus_pkt_send(cmd, h, 13) ? LINK_ERR_XFER : LINK_OK;
}

// Receive a VAR header (or EOT / SKP). On LINK_OK either *is_eot is set or the
// out params are filled.
static int dbus_recv_var_header(byte* type, byte name8[8], int* size,
                                bool* archived, bool* is_eot) {
    byte buf[16] = {0};
    byte cmd = 0;
    int n = 0;
    int r = dbus_pkt_recv(&cmd, buf, sizeof(buf), &n);
    if (r != 0) return LINK_ERR_XFER;

    *is_eot = false;
    if (cmd == DB_CMD_EOT) { *is_eot = true; return LINK_OK; }
    if (cmd == DB_CMD_SKP)  return LINK_ERR_REJECTED;
    if (cmd != DB_CMD_VAR)  return LINK_ERR_XFER;
    if (n < 11 || n > 13)   return LINK_ERR_XFER;

    *size     = buf[0] | (buf[1] << 8);
    *type     = buf[2];
    memcpy(name8, buf + 3, 8);
    *archived = (n > 12) && (buf[12] & 0x80);
    return LINK_OK;
}

struct ProgRow {
    byte name[8];   // raw 8-byte VAR-header name (may hold token bytes, e.g. L1 = 5D 00)
    byte type;      // any is_transferable_var_type() (0x05/0x06 = program/protected)
    int  size;
    bool archived;
};

// libticalcs calc_73.c::get_dirlist  (silent REQ for TI83p_DIR). Lists every
// allowlisted variable the calc reports, not just programs.
static int dbus_list_programs(std::vector<ProgRow>& out) {
    int rc = dbus_send_var_header(DB_CMD_REQ, 0, DB_TYPE_DIR, (const byte*)"\0\0\0\0\0\0\0\0", false);
    if (rc != LINK_OK) return LINK_ERR_DIR;

    byte cmd;
    if (dbus_pkt_recv(&cmd, nullptr, 0, nullptr) || cmd != DB_CMD_ACK) return LINK_ERR_DIR;

    byte mem[8];
    int n = 0;
    if (dbus_pkt_recv(&cmd, mem, sizeof(mem), &n) || cmd != DB_CMD_XDP) return LINK_ERR_DIR;  // free RAM, ignored
    if (dbus_pkt_send(DB_CMD_ACK, nullptr, 0)) return LINK_ERR_DIR;

    for (int guard = 0; guard < 4096; guard++) {
        byte type = 0, name[8] = {0};
        int size = 0;
        bool archived = false, eot = false;
        rc = dbus_recv_var_header(&type, name, &size, &archived, &eot);
        if (rc != LINK_OK) return rc;
        if (dbus_pkt_send(DB_CMD_ACK, nullptr, 0)) return LINK_ERR_DIR;
        if (eot) return LINK_OK;

        if (is_transferable_var_type(type)) {
            ProgRow pr;
            memcpy(pr.name, name, 8);
            pr.type = type;
            pr.size = size;
            pr.archived = archived;
            out.push_back(pr);
        }
    }
    return LINK_ERR_DIR;
}

// libticalcs calc_73.c::recv_var  (silent REQ -> VAR -> CTS -> XDP)
static int dbus_receive_program(const byte name8[8], byte type, bool archived,
                                std::vector<byte>& out) {
    int rc = dbus_send_var_header(DB_CMD_REQ, 0, type, name8, archived);
    if (rc != LINK_OK) return rc;

    byte cmd;
    if (dbus_pkt_recv(&cmd, nullptr, 0, nullptr) || cmd != DB_CMD_ACK) return LINK_ERR_XFER;

    byte rtype = 0, rname[8] = {0};
    int rsize = 0;
    bool rarch = false, eot = false;
    rc = dbus_recv_var_header(&rtype, rname, &rsize, &rarch, &eot);
    if (rc != LINK_OK) return rc;              // SKP / bad packet
    if (eot) return LINK_ERR_REJECTED;         // program gone
    if (rsize <= 0 || rsize > 65535) return LINK_ERR_XFER;

    if (dbus_pkt_send(DB_CMD_ACK, nullptr, 0)) return LINK_ERR_XFER;
    if (dbus_pkt_send(DB_CMD_CTS, nullptr, 0)) return LINK_ERR_XFER;
    if (dbus_pkt_recv(&cmd, nullptr, 0, nullptr) || cmd != DB_CMD_ACK) return LINK_ERR_XFER;

    out.assign((size_t) rsize, 0);
    int n = 0;
    int r = dbus_pkt_recv(&cmd, out.data(), rsize, &n);
    if (r != 0 || cmd != DB_CMD_XDP) return LINK_ERR_XFER;
    if (n != rsize) out.resize((size_t)(n < 0 ? 0 : n));
    if (out.empty()) return LINK_ERR_XFER;

    if (dbus_pkt_send(DB_CMD_ACK, nullptr, 0)) return LINK_ERR_XFER;
    return LINK_OK;
}

static void put_u16le(std::vector<byte>& v, int x) {
    v.push_back((byte)(x & 0xFF));
    v.push_back((byte)((x >> 8) & 0xFF));
}

// libtifiles files8x.c::ti8x_file_write_regular, is_ti83p branch, single entry.
static std::vector<byte> build_8xp(const byte name8[8], byte type, bool archived,
                                   const std::vector<byte>& prog) {
    std::vector<byte> f;
    const int entry_size = (int) prog.size();
    const int data_section_len = entry_size + 17;   // 0x0D hdr: 2+2+1+8+2 + 2(size) = 17

    const char* sig = "**TI83F*";
    f.insert(f.end(), sig, sig + 8);
    f.push_back(0x1A); f.push_back(0x0A); f.push_back(0x00);

    char comment[42] = {0};
    snprintf(comment, sizeof(comment), "Exported by RetroCalc");
    f.insert(f.end(), comment, comment + 42);

    put_u16le(f, data_section_len);               // [53..54]

    const size_t ds_start = f.size();             // == 55
    put_u16le(f, 0x000D);                         // packet_length
    put_u16le(f, entry_size);
    f.push_back(type);
    f.insert(f.end(), name8, name8 + 8);
    f.push_back(0x00);                            // version
    f.push_back(archived ? 0x80 : 0x00);          // flags
    put_u16le(f, entry_size);
    f.insert(f.end(), prog.begin(), prog.end());

    uint16_t sum = 0;
    for (size_t i = ds_start; i < f.size(); i++) sum = (uint16_t)(sum + f[i]);
    put_u16le(f, sum);
    return f;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_linkLastError(JNIEnv*, jclass) {
    return (jint) g_lastLinkError.load();
}

// Returns String[] of "nameHex\ttype\tsize\tarchived" for every allowlisted
// variable on the calculator (nameHex = 16 hex chars of the raw name8).
// Empty array on failure (check linkLastError()).
extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_listPrograms(JNIEnv* env, jclass) {
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray empty = env->NewObjectArray(0, strCls, nullptr);

    if (!transfer_allowed()) { g_lastLinkError.store(LINK_ERR_UNSUPPORTED_ROM); return empty; }
    if (!link_session_begin(25)) { g_lastLinkError.store(LINK_ERR_NOT_READY); return empty; }
    std::vector<ProgRow> rows;
    int rc = dbus_list_programs(rows);
    link_session_end();
    g_lastLinkError.store(rc);
    LOGI("listPrograms: rc=%d, %zu program(s)", rc, rows.size());
    if (rc != LINK_OK) return empty;

    jobjectArray arr = env->NewObjectArray((jsize) rows.size(), strCls, nullptr);
    for (size_t i = 0; i < rows.size(); i++) {
        // Row = "<16 hex chars of the raw name8>\t<type>\t<size>\t<archived>".
        // The name is passed as hex so a token-byte name (list/matrix/Str/Pic/...)
        // round-trips to exportProgram() byte-for-byte; Kotlin decodes it only
        // for display.
        char nameHex[17] = {0};
        for (int k = 0; k < 8; k++)
            snprintf(nameHex + 2 * k, 3, "%02X", rows[i].name[k]);
        char line[64];
        snprintf(line, sizeof(line), "%s\t%d\t%d\t%d",
                 nameHex, rows[i].type, rows[i].size, rows[i].archived ? 1 : 0);
        jstring s = env->NewStringUTF(line);
        env->SetObjectArrayElement(arr, (jsize) i, s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

// Requests variable <nameJ> (16 hex chars = raw name8) of the given allowlisted
// <typeJ> from the calc and returns a complete **TI83F* container as a byte[].
// Empty array on failure (check linkLastError()).
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_exportProgram(JNIEnv* env, jclass,
                                                        jstring nameJ, jint typeJ,
                                                        jboolean archivedJ) {
    jbyteArray empty = env->NewByteArray(0);
    if (!transfer_allowed()) { g_lastLinkError.store(LINK_ERR_UNSUPPORTED_ROM); return empty; }
    if (!nameJ) { g_lastLinkError.store(LINK_ERR_BUILD); return empty; }

    byte type = (byte) (typeJ & 0xFF);
    if (!is_transferable_var_type(type)) {
        g_lastLinkError.store(LINK_ERR_WRONGTYPE);
        LOGE("exportProgram: type 0x%02X not allowlisted", type);
        return empty;
    }

    // nameJ is exactly 16 hex chars of the raw 8-byte VAR-header name (from
    // listPrograms), so token-byte names round-trip untouched. Fall back to
    // treating short/odd input as ASCII for safety.
    const char* c_name = env->GetStringUTFChars(nameJ, nullptr);
    byte name8[8] = {0};
    size_t nlen = c_name ? strlen(c_name) : 0;
    auto hexval = [](char ch) -> int {
        if (ch >= '0' && ch <= '9') return ch - '0';
        if (ch >= 'A' && ch <= 'F') return ch - 'A' + 10;
        if (ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
        return -1;
    };
    bool parsed_hex = false;
    if (nlen == 16) {
        parsed_hex = true;
        for (int i = 0; i < 8 && parsed_hex; i++) {
            int hi = hexval(c_name[2 * i]), lo = hexval(c_name[2 * i + 1]);
            if (hi < 0 || lo < 0) parsed_hex = false;
            else name8[i] = (byte) ((hi << 4) | lo);
        }
    }
    if (!parsed_hex)
        for (int i = 0; i < 8 && c_name && c_name[i]; i++) name8[i] = (byte) c_name[i];
    env->ReleaseStringUTFChars(nameJ, c_name);
    bool archived = (archivedJ == JNI_TRUE);

    if (!link_session_begin(25)) { g_lastLinkError.store(LINK_ERR_NOT_READY); return empty; }
    std::vector<byte> prog;
    int rc = dbus_receive_program(name8, type, archived, prog);
    link_session_end();

    if (rc != LINK_OK) { g_lastLinkError.store(rc); LOGE("exportProgram: recv rc=%d", rc); return empty; }

    std::vector<byte> file = build_8xp(name8, type, archived, prog);

    // Symmetry check: the file we just built must parse back the same way import does.
    std::vector<TiVarEntry> selfcheck;
    if (parse_ti_program_file(file.data(), (int) file.size(), &selfcheck) != LINK_OK
        || selfcheck.size() != 1
        || selfcheck[0].type != type
        || selfcheck[0].payload.size() != prog.size()
        || memcmp(selfcheck[0].payload.data(), prog.data(), prog.size()) != 0) {
        g_lastLinkError.store(LINK_ERR_BUILD);
        LOGE("exportProgram: build_8xp failed self-check");
        return empty;
    }

    jbyteArray out = env->NewByteArray((jsize) file.size());
    env->SetByteArrayRegion(out, 0, (jsize) file.size(), reinterpret_cast<const jbyte*>(file.data()));
    g_lastLinkError.store(LINK_OK);
    LOGI("exportProgram: '%.8s' type=0x%02X progSize=%zu fileSize=%zu",
         (const char*)name8, type, prog.size(), file.size());
    return out;
}

// ===========================================================================
// Home-screen RAM helpers (TI-84 Plus SE OS 2.55MP, verified RAM addresses).
// Read-only source for the long-press "copy" path: the real tokenised entry
// line straight from the edit gap buffer (readTiHomeEditorState / readEditBuffer
// / readHomeSnapshot) and the [2nd][ENTER] history recall (readHistoryEntry).
// getLcdFrame() + LcdGlyphs stays the fallback for RESULT / UNKNOWN rows.
//
//   cxCurApp  0x859A   0x40 == home screen
//   curRow    0x844B   cursor screen row  0..7
//   curCol    0x844C   cursor screen col  0..15
//   editTop/editCursor/editTail/editBtm 0x96F4/F6/F8/FA  edit gap-buffer pointers
//   winLeft   0x97A8   horizontal scroll offset of the entry
//
// Expression-history equates (per data/symbols/ti83p.sym, which matches this
// OS - editTop/cxCurApp/winLeft above are already confirmed against it):
//
//   numLastEntries  0x8E29  (byte)  count of stored previous entries
//   currLastEntry   0x8E2A  (byte)  index currently reached with [up] / 2nd-ENTRY
//
// All RAM read via calc->hw.z80_rdmem (bank-safe); nothing here writes RAM or
// steps the Z80.
// ===========================================================================

// Read helpers - MUST be called with emulatorMutex held.
static byte rd8(dword addr) {
    return (calc && calc->hw.z80_rdmem) ? calc->hw.z80_rdmem(calc, addr) : 0;
}
static int rd16le(dword addr) {
    return rd8(addr) | (rd8(addr + 1) << 8);
}

// Is the built-in home screen active with a sane edit buffer? (lock held)
static bool home_editing_ok_locked() {
    if (rd8(0x859A) != 0x40) return false;                 // cxCurApp != home
    int top = rd16le(0x96F4), cur = rd16le(0x96F6);
    int tail = rd16le(0x96F8), btm = rd16le(0x96FA);
    if (top < 0x8000 || btm > 0xFFFF) return false;
    if (!(top <= cur && cur <= tail && tail <= btm)) return false;
    return true;
}

// ===========================================================================
// READ-ONLY TI-OS keyboard modifier state (2nd / ALPHA / ALPHA-LOCK).
//
// Verified empirically + against TilEm's own ti83p.sym for
// TI84Psev2_55mp.rom / OS 2.55MP (model 'n' only):
//   flags = 0x89F0 (= IY, an OS invariant),  shiftFlags = 0x12h
//   byte  = (iy + shiftFlags) = 0x8A02
//   bit3 shift2nd  bit4 shiftAlpha  bit5 shiftLwrAlph  bit6 shiftALock
//   bit7 shiftKeepAlph      ; bits0-2 = indicRun/indicInUse/indicOnly (busy
//   indicator) and MUST be masked out -> read (byte & 0xF8).
//
//   0x00 NORMAL   0x08 SECOND   0x10 ALPHA   0x50 ALPHA_LOCK
//   0x58 ALPHA_LOCK_SECOND      anything else -> UNKNOWN
//
// Pure read (one z80_rdmem under emulatorMutex, no CPU stepping, no RAM write),
// same safety class as readHomeSnapshot(). Returns a packed int:
//   bits 0..7  = state  (0 NORMAL, 1 SECOND, 2 ALPHA, 3 ALPHA_LOCK,
//                        4 ALPHA_LOCK_SECOND, 5 UNKNOWN)
//   bits 8..15 = the raw (byte & 0xF8) that produced it (0 when unavailable)
// UNKNOWN (state 5) is returned when calc is gone, the model is not the
// verified 'n' profile, or the masked byte is not one of the five known values
// (e.g. shiftLwrAlph 0x20 / shiftKeepAlph 0x80 seen) - Kotlin logs the raw.
extern "C" JNIEXPORT jint JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_readTiModifierState(JNIEnv*, jclass) {
    const jint UNKNOWN = 5;
    if (!calc || !emulatorRunning) return UNKNOWN;
    int masked;
    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (!calc || !emulatorRunning) return UNKNOWN;
        // ROM/model guard: 0x8A02 is verified for OS 2.55MP (model 'n') only.
        if (calc->hw.model_id != TILEM_CALC_TI84P_NSPIRE) return UNKNOWN;
        masked = rd8(0x8A02) & 0xF8;
    }
    jint state;
    switch (masked) {
        case 0x00: state = 0; break;   // NORMAL
        case 0x08: state = 1; break;   // SECOND
        case 0x10: state = 2; break;   // ALPHA
        case 0x50: state = 3; break;   // ALPHA_LOCK
        case 0x58: state = 4; break;   // ALPHA_LOCK_SECOND
        default:   state = 5; break;   // UNKNOWN (incl. 0x20 / 0x80 combos)
    }
    return ((masked & 0xFF) << 8) | (state & 0xFF);
}

// ===========================================================================
// READ-ONLY TI-OS HOME editor state (for the "Use TI-OS copy state" path).
//
// Verified for TI84Psev2_55mp.rom / OS 2.55MP (model 'n') against ti83p.sym:
//   editTop 0x96F4  editCursor 0x96F6  editTail 0x96F8  editBtm 0x96FA  (u16 LE,
//     heap pointers - read live, never hardcode). Logical token stream =
//     [editTop,editCursor) ++ [editTail,editBtm).  cursorOffset = editCursor-
//     editTop.  empty = editCursor==editTop && editTail==editBtm.
//   textFlags (iy+0x05) = 0x89F5, bit4 textInsMode: 1 insert / 0 overwrite.
//
// Pure read under emulatorMutex, no CPU stepping, no RAM write - same safety
// class as readHomeSnapshot(). Detokenisation is Kotlin's
// (com.retrocalc.app.util.TiTokens / MathPrint), not here.
//
// Packed blob:
//   [0]   u8  ver = 1
//   [1]   u8  flags: b0 available (model 'n')  b1 homeOk  b2 empty  b3 insertMode
//   [2..3] u16 cursorOffset   (0 unless homeOk)
//   [4..5] u16 length         (total logical bytes; 0 unless homeOk)
//   [6..7] u16 tokenLen       (bytes that follow)
//   [8..]  token bytes        [editTop,editCursor) ++ [editTail,editBtm)
// UNAVAILABLE (b0 clear) when calc is gone or the model is not the verified
// 'n' profile -> Kotlin falls back to the legacy copy path.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_readTiHomeEditorState(JNIEnv* env, jclass) {
    std::vector<uint8_t> out(8, 0);
    out[0] = 1;
    if (calc && emulatorRunning) {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (calc && emulatorRunning &&
            calc->hw.model_id == TILEM_CALC_TI84P_NSPIRE) {
            uint8_t flags = 0x01;                         // b0 available
            bool homeOk = home_editing_ok_locked();
            int insMode = (rd8(0x89F5) >> 4) & 1;
            if (insMode) flags |= 0x08;                   // b3 insertMode
            if (homeOk) {
                flags |= 0x02;                            // b1 homeOk
                int top  = rd16le(0x96F4), cur = rd16le(0x96F6);
                int tail = rd16le(0x96F8), btm = rd16le(0x96FA);
                int cursorOffset = cur - top;
                int length = (cur - top) + (btm - tail);
                bool empty = (cur == top) && (tail == btm);
                if (empty) flags |= 0x04;                 // b2 empty
                out[2] = cursorOffset & 0xFF; out[3] = (cursorOffset >> 8) & 0xFF;
                out[4] = length & 0xFF;       out[5] = (length >> 8) & 0xFF;
                const size_t MAX = 4096;
                std::vector<uint8_t> tok;
                for (int a = top;  a < cur && tok.size() < MAX; a++) tok.push_back(rd8((dword) a));
                for (int a = tail; a < btm && tok.size() < MAX; a++) tok.push_back(rd8((dword) a));
                out[6] = tok.size() & 0xFF; out[7] = (tok.size() >> 8) & 0xFF;
                out.insert(out.end(), tok.begin(), tok.end());
            }
            out[1] = flags;
        }
    }
    jbyteArray arr = env->NewByteArray((jsize) out.size());
    env->SetByteArrayRegion(arr, 0, (jsize) out.size(),
                            reinterpret_cast<const jbyte*>(out.data()));
    return arr;
}

// Raw TI-BASIC token bytes of the current home-screen entry line, in logical
// order: the text before the gap-buffer cursor [editTop,editCursor) followed by
// the text after it [editTail,editBtm). Empty array unless the built-in home
// screen is up with a sane edit buffer (home_editing_ok_locked()). Read-only -
// no RAM writes, no CPU stepping - taken under
// emulatorMutex. Detokenisation to Unicode/plain text happens in Kotlin
// (com.retrocalc.app.util.TiTokens), not here.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_readEditBuffer(JNIEnv* env, jclass) {
    std::vector<uint8_t> bytes;
    if (calc && emulatorRunning) {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (home_editing_ok_locked()) {
            int top  = rd16le(0x96F4);
            int cur  = rd16le(0x96F6);
            int tail = rd16le(0x96F8);
            int btm  = rd16le(0x96FA);
            // home_editing_ok_locked() already checked 0x8000<=top<=cur<=tail<=btm<=0xFFFF
            const size_t MAX = 4096;   // defensive: a home entry is far shorter
            for (int a = top; a < cur && bytes.size() < MAX; a++)
                bytes.push_back(rd8((dword) a));
            for (int a = tail; a < btm && bytes.size() < MAX; a++)
                bytes.push_back(rd8((dword) a));
        }
    }
    jbyteArray arr = env->NewByteArray((jsize) bytes.size());
    if (arr && !bytes.empty())
        env->SetByteArrayRegion(arr, 0, (jsize) bytes.size(),
                                reinterpret_cast<const jbyte*>(bytes.data()));
    return arr;
}

// ONE atomic snapshot for the long-press copy router: the LCD frame + all
// home-screen edit metadata + the edit-buffer token bytes, captured under a
// single emulatorMutex hold so band classification and detokenisation describe
// the SAME emulator instant (no CPU steps between the frame grab and the RAM
// read - the previous three-JNI-call version raced, which showed up as the same
// expression copying via RAM one press and via LCD the next).
//
// If the edit pointers are momentarily inconsistent (TI-OS mid-update right
// after a keypress), retry a few frames before giving up.
//
// Layout, little-endian, no padding:
//   0   u8   version = 2
//   1   u8   homeOk        (cxCurApp==0x40 and edit pointers sane)
//   2   u16  editTop
//   4   u16  editCursor
//   6   u16  editTail
//   8   u16  editBtm
//   10  u8   curRow  (0x844B)
//   11  u8   curCol  (0x844C)
//   12  u8   winLeft (0x97A8)
//   13  u8   numLastEntries (0x8E29)
//   14  u8   currLastEntry  (0x8E2A)
//   15  u8   cxCurApp (0x859A)
//   16  u16  frameW
//   18  u16  frameH
//   20  u16  editLen   (edit-buffer bytes that follow; 0 if !homeOk)
//   22  ...  edit-buffer bytes  [editTop,editCursor) ++ [editTail,editBtm)
//   ..  ...  frame bytes  frameW*frameH  (0x00 / 0xFF, row-major)
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_readHomeSnapshot(JNIEnv* env, jclass) {
    if (!calc || !emulatorRunning) return env->NewByteArray(0);

    uint8_t hdr[23] = {0};
    hdr[0] = 3;
    std::vector<uint8_t> edit;
    std::vector<uint8_t> pixels;
    int fw = 0, fh = 0;
    bool ok = false;

    for (int attempt = 0; attempt < 3; attempt++) {
        edit.clear();
        {
            std::lock_guard<std::mutex> lk(emulatorMutex);

            uint8_t cx = rd8(0x859A);
            int top = rd16le(0x96F4), cur = rd16le(0x96F6);
            int tail = rd16le(0x96F8), btm = rd16le(0x96FA);
            ok = home_editing_ok_locked();

            hdr[1]  = ok ? 1 : 0;
            hdr[2]  = top & 0xFF;  hdr[3]  = (top >> 8) & 0xFF;
            hdr[4]  = cur & 0xFF;  hdr[5]  = (cur >> 8) & 0xFF;
            hdr[6]  = tail & 0xFF; hdr[7]  = (tail >> 8) & 0xFF;
            hdr[8]  = btm & 0xFF;  hdr[9]  = (btm >> 8) & 0xFF;
            hdr[10] = rd8(0x844B);
            hdr[11] = rd8(0x844C);
            hdr[12] = rd8(0x97A8);
            hdr[13] = rd8(0x8E29);
            hdr[14] = rd8(0x8E2A);
            hdr[15] = cx;

            if (ok) {
                const size_t MAX = 4096;
                for (int a = top; a < cur && edit.size() < MAX; a++)
                    edit.push_back(rd8((dword) a));
                for (int a = tail; a < btm && edit.size() < MAX; a++)
                    edit.push_back(rd8((dword) a));

                // hdr[22] mpFlags: bit0 = editBuf has a well-formed EF <2A|27>..
                // EF 2D template; bit1 = an EF 2D lies just before editTop
                // (the cursor is nested inside a MathPrint 2D template).
                uint8_t mp = 0;
                for (size_t i = 0; i + 5 < edit.size(); i++)
                    if (edit[i] == 0xEF && (edit[i+1] == 0x2A || edit[i+1] == 0x27)
                        && edit[i+4] == 0xEF && edit[i+5] == 0x2D) { mp |= 1; break; }
                for (int a = (top > 0x8060 ? top - 0x60 : 0x8000); a + 1 < top; a++)
                    if (rd8((dword) a) == 0xEF && rd8((dword) (a + 1)) == 0x2D) { mp |= 2; break; }
                hdr[22] = mp;
            }

            // LCD frame, same call/packing as capture_lcd_frame_locked(), still
            // inside this lock so it matches the RAM read above.
            if (calc->lcdmem) {
                TilemLCDBuffer* lcd = tilem_lcd_buffer_new();
                if (lcd) {
                    tilem_lcd_get_frame1(calc, lcd);
                    if (lcd->data) {
                        fw = lcd->width;
                        fh = lcd->height;
                        pixels.resize((size_t) fw * fh);
                        for (int y = 0; y < fh; y++)
                            for (int x = 0; x < fw; x++)
                                pixels[y * fw + x] =
                                    lcd->data[y * lcd->rowstride + x] ? 0xFF : 0x00;
                    }
                    tilem_lcd_buffer_free(lcd);
                }
            }
        }
        if (ok) break;
        std::this_thread::sleep_for(std::chrono::milliseconds(16));
    }

    hdr[16] = fw & 0xFF; hdr[17] = (fw >> 8) & 0xFF;
    hdr[18] = fh & 0xFF; hdr[19] = (fh >> 8) & 0xFF;
    hdr[20] = (uint8_t) (edit.size() & 0xFF);
    hdr[21] = (uint8_t) ((edit.size() >> 8) & 0xFF);

    jsize total = (jsize) (sizeof(hdr) + edit.size() + pixels.size());
    jbyteArray arr = env->NewByteArray(total);
    if (arr) {
        env->SetByteArrayRegion(arr, 0, (jsize) sizeof(hdr),
                                reinterpret_cast<const jbyte*>(hdr));
        if (!edit.empty())
            env->SetByteArrayRegion(arr, (jsize) sizeof(hdr), (jsize) edit.size(),
                                    reinterpret_cast<const jbyte*>(edit.data()));
        if (!pixels.empty())
            env->SetByteArrayRegion(arr, (jsize) (sizeof(hdr) + edit.size()),
                                    (jsize) pixels.size(),
                                    reinterpret_cast<const jbyte*>(pixels.data()));
    }
    return arr;
}

// Snapshot of the LCD for "copy visible line": the exact same pixel data the
// on-screen renderer draws (see capture_lcd_frame_locked() / send_lcd_frame()
// above) - one byte per pixel, row-major, 96x64, 0x00/0xFF. Never touches
// TI-OS RAM (no textShadow/history/VAT/program-buffer addresses) and never
// steps the Z80 - it just reads the LCD controller's current display memory
// under emulatorMutex, same as the renderer does. Empty array if the
// emulator isn't running or the LCD hasn't produced a frame yet.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_getLcdFrame(JNIEnv* env, jclass) {
    if (!calc || !emulatorRunning) return env->NewByteArray(0);

    std::vector<uint8_t> pixelData;
    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (!capture_lcd_frame_locked(calc, pixelData)) return env->NewByteArray(0);
    }

    jsize size = static_cast<jsize>(pixelData.size());
    jbyteArray arr = env->NewByteArray(size);
    env->SetByteArrayRegion(arr, 0, size, reinterpret_cast<jbyte*>(pixelData.data()));
    return arr;
}

// Step the CPU ~us_total microseconds of sim time in slices (no Thread.sleep).
static void link_run_sim(int us_total) {
    int done = 0;
    while (done < us_total) {
        if (link_deadline_passed()) return;
        if (link_step_slice() & TILEM_STOP_LINK_ERROR) return;
        done += LINK_SLICE_US;
        std::this_thread::yield();
    }
}

// Number of stored previous home-screen entries ("Last Entry" ring), i.e.
// numLastEntries (0x8E29). 0 if not on the home editor. Cheap, non-invasive.
extern "C" JNIEXPORT jint JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_getNumLastEntries(JNIEnv*, jclass) {
    if (!calc || !emulatorRunning) return 0;
    std::lock_guard<std::mutex> lk(emulatorMutex);
    if (!home_editing_ok_locked()) return 0;
    return rd8(0x8E29);
}

// Read previous home-screen entry #index (1 = most recent .. numLastEntries =
// oldest) by driving the OS's own recall: [2nd][ENTER] pastes the entry into the
// edit buffer (a flat classic-token stream, or - for a MathPrint 2D entry - the
// outer linear form EF <2A|27> <ref:u16> EF 2D). Returns a packed blob (see the
// layout at the return statement): version, restoreOk, histFlags, captured,
// then the recalled edit bytes and, for a MathPrint entry, the node blob from
// editCursor. Detokenisation / linearisation is in Kotlin (TiTokens /
// MathPrint) - the same MathPrint.linearize() used for the live edit line, fed
// the blob captured here.
//
// Requires the edit line to be EMPTY and currLastEntry (0x8E2A) at rest (0).
// Presses [2nd][ENTER] `index` times (currLastEntry 0 -> index) and ATOMICALLY
// captures the recalled edit buffer + node blob while currLastEntry == index -
// inside the recall transaction, before any restore. The <ref> serial changes
// on every recall, so the blob is single-use and must never be re-read after
// the restore. Then the state is unwound TRANSACTIONALLY back to the pre-call
// state (currLastEntry 0, empty line, numLastEntries unchanged): [2nd][MODE]
// (QUIT) zeroes currLastEntry, then a conditional [CLEAR] blanks the recalled
// line; if that does not verify, [2nd][ENTER] is cycled forward until
// currLastEntry wraps to 0 as a recovery path. The restore is verified; if it
// still cannot be confirmed the payload is dropped (deliver=0) so the caller
// aborts to the LCD fallback - a second history Copy therefore always starts
// from the expected currLastEntry==0 baseline. Only OS-key navigation, never a
// RAM write. Visible flicker is ~`index` frames (in practice 1-4 - only
// on-screen entry rows are reachable by a long-press). Empty array on any
// precondition failure. Exclusive via g_linkBusy.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_readHistoryEntry(JNIEnv* env, jclass, jint index) {
    jbyteArray empty = env->NewByteArray(0);
    if (index < 1) return empty;
    if (!link_exclusive_begin(8)) return empty;

    int n = 0;
    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (!home_editing_ok_locked()) { link_exclusive_end(); return empty; }
        int top = rd16le(0x96F4), cur = rd16le(0x96F6);
        int tail = rd16le(0x96F8), btm = rd16le(0x96FA);
        if ((cur - top) + (btm - tail) != 0) { link_exclusive_end(); return empty; } // line not empty
        if (rd8(0x8E2A) != 0) { link_exclusive_end(); return empty; }                // already cycling
        n = rd8(0x8E29);
    }
    if (n < 1 || index > n) { link_exclusive_end(); return empty; }

    auto tap = [&](int key, int gap_us) {
        { std::lock_guard<std::mutex> lk(emulatorMutex); tilem_press_key(calc, key); }
        link_run_sim(55000);
        { std::lock_guard<std::mutex> lk(emulatorMutex); tilem_release_key(calc, key); }
        link_run_sim(gap_us);
    };
    // One [2nd][ENTER] with settle. currLastEntry (0x8E2A) is our progress
    // signal; it and the edit buffer only settle a few hundred ms after the
    // keys (verified against OS 2.55MP - a shorter wait captured the previous
    // entry). Returns currLastEntry after the press.
    auto entry_tap = [&]() -> int {
        tap(TILEM_KEY_2ND, 100000);
        tap(TILEM_KEY_ENTER, 100000);
        link_run_sim(300000);
        std::lock_guard<std::mutex> lk(emulatorMutex);
        return rd8(0x8E2A);
    };
    // Atomic capture of the recalled state, taken WHILE currLastEntry == index
    // (i.e. inside the recall transaction, before any QUIT/CLEAR restore): the
    // logical edit buffer AND the MathPrint node blob that lives in the gap from
    // editCursor. For a MathPrint history entry the recalled buffer is already
    // the outer linear form (EF <2A|27> <ref:u16> EF 2D) with the cursor at the
    // end, so - unlike the live-edit path - no RIGHT navigation is needed. The
    // <ref> serial changes on every recall, so this blob is single-use: it must
    // be linearised from exactly this capture, never re-read after the restore.
    const int EDIT_CAP = 512;
    const int GAP_CAP  = 1024;
    auto capture = [&](std::vector<uint8_t>& editOut, std::vector<uint8_t>& gapOut) {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        editOut.clear();
        gapOut.clear();
        if (!home_editing_ok_locked()) return;
        int top = rd16le(0x96F4), cur = rd16le(0x96F6);
        int tail = rd16le(0x96F8), btm = rd16le(0x96FA);
        for (int a = top; a < cur && (int) editOut.size() < EDIT_CAP; a++)
            editOut.push_back(rd8((dword) a));
        for (int a = tail; a < btm && (int) editOut.size() < EDIT_CAP; a++)
            editOut.push_back(rd8((dword) a));
        for (int i = 0; i < GAP_CAP && cur + i <= 0xFFFF; i++)
            gapOut.push_back(rd8((dword) (cur + i)));
    };

    // (currLastEntry, editLen, numLastEntries, homeOk) under one lock.
    struct HState { int curr, editLen, numLast; bool homeOk; };
    auto read_state = [&]() -> HState {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        int top = rd16le(0x96F4), cur = rd16le(0x96F6);
        int tail = rd16le(0x96F8), btm = rd16le(0x96FA);
        return { rd8(0x8E2A), (cur - top) + (btm - tail), rd8(0x8E29),
                 home_editing_ok_locked() };
    };
    auto line_has_text = [&]() -> bool {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        int top = rd16le(0x96F4), cur = rd16le(0x96F6);
        int tail = rd16le(0x96F8), btm = rd16le(0x96FA);
        return (cur - top) + (btm - tail) > 0;
    };

    int currBefore = read_state().curr;   // precondition guarantees 0

    // Feedback loop: press [2nd][ENTER] exactly `index` times (currLastEntry
    // 0 -> index), capturing the edit buffer when currLastEntry reaches `index`.
    // Retries a press that didn't advance currLastEntry (dropped key). Stops as
    // soon as `index` is captured - it does NOT cycle the whole ring, so the
    // visible flicker is `index` frames (~1-4 in practice: only on-screen entry
    // rows can be long-pressed).
    std::vector<uint8_t> bytes, gapBytes;
    bool captured = false;
    int lastCurr = currBefore, guard = 0;
    while (!captured && guard++ < index * 6 + 4) {
        int curr = entry_tap();
        if (curr == lastCurr) continue;         // dropped key - press again
        lastCurr = curr;
        if (curr == index) { capture(bytes, gapBytes); captured = true; }
        else if (curr > index || curr == 0) break;   // overshot (doubled key) - bail
    }
    // bit0 = recalled buffer holds a supported EF template ..EF 2D. Supported
    // kinds must match MathPrint.render(): EF 25 (e^), EF 26 (10^), EF 27
    // (radical), EF 2A (exponent).
    uint8_t histFlags = 0;
    for (size_t i = 0; i + 5 < bytes.size(); i++) {
        uint8_t k = bytes[i+1];
        if (bytes[i] == 0xEF && (k == 0x25 || k == 0x26 || k == 0x27 || k == 0x2A)
            && bytes[i+4] == 0xEF && bytes[i+5] == 0x2D) { histFlags |= 1; break; }
    }

    // --- Transactional restore -------------------------------------------------
    // Recall leaves currLastEntry (0x8E2A) at `index`. The user's state before
    // Copy was currLastEntry==0 with an empty line, and we must return to it
    // WITHOUT a fresh calculation (that would mutate the Last Entry ring).
    // Verified on OS 2.55MP: [2nd][MODE] (QUIT) zeroes currLastEntry from any
    // value, does NOT change numLastEntries and stays on the home editor
    // (cxCurApp 0x40); it leaves the recalled expression on the line, so a
    // single CLEAR (only when the line is non-empty - CLEAR on an empty home
    // line runs ClrHome and wipes the history) blanks it.
    //   Primary : QUIT + conditional CLEAR.
    //   Recovery: if that did not verify, cycle [2nd][ENTER] forward until
    //             currLastEntry wraps back to 0 (0->..->numLast->0), then CLEAR.
    //   Both are OS-key navigation only - no RAM writes - and the result is
    //   verified. If it still cannot be verified the caller aborts to the LCD.
    auto do_clear_if_text = [&]() { if (line_has_text()) tap(TILEM_KEY_CLEAR, 140000); };
    auto restored_ok = [&]() -> bool {
        HState st = read_state();
        return st.homeOk && st.curr == 0 && st.editLen == 0 && st.numLast == n;
    };

    tap(TILEM_KEY_2ND, 100000);
    tap(TILEM_KEY_MODE, 100000);            // QUIT
    link_run_sim(400000);
    do_clear_if_text();

    if (!restored_ok()) {
        HState bad = read_state();
        LOGW("readHistoryEntry(%d): QUIT restore unverified "
             "(curr=%d editLen=%d numLast=%d homeOk=%d) - trying ring wrap",
             (int) index, bad.curr, bad.editLen, bad.numLast, bad.homeOk);
        int rlast = read_state().curr, rguard = 0;
        while (read_state().curr != 0 && rguard++ < n + 6) {
            int c = entry_tap();
            if (c == rlast) continue;          // dropped key - retry
            rlast = c;
        }
        do_clear_if_text();
    }

    bool restoreOk = restored_ok();
    if (!restoreOk) {
        HState st = read_state();
        LOGW("readHistoryEntry(%d): history/edit state NOT restored -> abort to LCD "
             "(curr=%d editLen=%d numLast=%d homeOk=%d)",
             (int) index, st.curr, st.editLen, st.numLast, st.homeOk);
    }
    bool deliver = captured && restoreOk;
    if (!deliver) { bytes.clear(); gapBytes.clear(); }
    // The gap node blob is only meaningful for a MathPrint entry; a plain entry
    // is detokenised straight from the edit bytes, so don't ship 1 KB for it.
    if (!(histFlags & 1)) gapBytes.clear();

    link_exclusive_end();

    // Packed return (little-endian), same shape as readMathPrintOuter's blob so
    // the Kotlin side can feed editBytes+gapBytes straight into MathPrint:
    //   0  u8   version = 1
    //   1  u8   restoreOk
    //   2  u8   histFlags   bit0 = edit bytes hold EF <2A|27> .. EF 2D
    //   3  u8   captured
    //   4  u16  editLen
    //   6  u16  gapLen
    //   8  ...  edit bytes  (recalled logical buffer)
    //   .. ...  gap bytes   (node blob from editCursor at recall time, or empty)
    size_t editLen = bytes.size(), gapLen = gapBytes.size();
    std::vector<uint8_t> out(8 + editLen + gapLen);
    out[0] = 1;
    out[1] = restoreOk ? 1 : 0;
    out[2] = histFlags;
    out[3] = captured ? 1 : 0;
    out[4] = (uint8_t) (editLen & 0xFF);  out[5] = (uint8_t) ((editLen >> 8) & 0xFF);
    out[6] = (uint8_t) (gapLen & 0xFF);   out[7] = (uint8_t) ((gapLen >> 8) & 0xFF);
    if (editLen) memcpy(out.data() + 8, bytes.data(), editLen);
    if (gapLen)  memcpy(out.data() + 8 + editLen, gapBytes.data(), gapLen);

    jbyteArray arr = env->NewByteArray((jsize) out.size());
    if (arr)
        env->SetByteArrayRegion(arr, 0, (jsize) out.size(),
                                reinterpret_cast<const jbyte*>(out.data()));
    return arr;
}


// ---------------------------------------------------------------------------
// MathPrint linearisation support (read-only). Delivers the material the Kotlin
// lineariser needs, captured atomically after moving the cursor to the
// OUTERMOST edit level so the edit buffer holds the full linear form
// (<tokens> EF <2A|27> <ref:u16> EF 2D ...) and the gap holds the node blob.
//
// Cursor move: press RIGHT, counting only presses that actually change the edit
// state; stop at the first no-op (cursor already at the far right / outermost).
// Then capture, then press LEFT exactly that many times and VERIFY the edit
// state is byte-identical to before. If it is not, restoreOk=0 is returned and
// the Kotlin side must abort (LCD fallback) - not disturbing the user's edit
// state is the priority, copying is not. No RAM writes; only injected keys.
//
// Packed return (little-endian, no padding):
//   0   u8   version = 1
//   1   u8   restoreOk (1 = edit state verified back to the pre-call state)
//   2   u8   rightPresses (effective RIGHT presses made and undone)
//   3   u8   flags   bit0 = editBuf contains a well-formed EF <2A|27> .. EF 2D
//   4   u16  editLen (logical edit-buffer bytes that follow)
//   6   u16  gapLen  (node-blob bytes captured from editCursor)
//   8   ...  editBuf logical bytes  ([editTop,editCursor) ++ [editTail,editBtm))
//   ..  ...  gap bytes  (rd8 from editCursor, gapLen of them)
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_readMathPrintOuter(JNIEnv* env, jclass) {
    jbyteArray empty = env->NewByteArray(0);
    if (!link_exclusive_begin(8)) return empty;

    const int MAX_RIGHT = 40;
    const int EDIT_CAP  = 512;
    const int GAP_CAP   = 1024;

    // A full edit-state signature: the four pointers + an FNV-1a hash of the
    // logical edit buffer. Two signatures equal  <=>  edit state unchanged.
    struct Sig { int top, cur, tail, btm; uint64_t h; bool ok;
        bool operator==(const Sig& o) const {
            return ok && o.ok && top==o.top && cur==o.cur && tail==o.tail && btm==o.btm && h==o.h; } };

    auto readSig = [&]() -> Sig {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        Sig s{};
        s.ok = home_editing_ok_locked();
        if (!s.ok) return s;
        s.top = rd16le(0x96F4); s.cur = rd16le(0x96F6);
        s.tail = rd16le(0x96F8); s.btm = rd16le(0x96FA);
        uint64_t h = 1469598103934665603ULL;
        for (int a = s.top; a < s.cur; a++) { h ^= rd8((dword) a); h *= 1099511628211ULL; }
        for (int a = s.tail; a < s.btm; a++) { h ^= rd8((dword) a); h *= 1099511628211ULL; }
        s.h = h;
        return s;
    };
    auto tap = [&](int key) {
        { std::lock_guard<std::mutex> lk(emulatorMutex); tilem_press_key(calc, key); }
        link_run_sim(45000);
        { std::lock_guard<std::mutex> lk(emulatorMutex); tilem_release_key(calc, key); }
        link_run_sim(90000);
    };

    Sig sig0 = readSig();
    if (!sig0.ok) { link_exclusive_end(); return empty; }

    // Move to the outermost level: RIGHT until it stops changing anything. The
    // stop test is `after == before` over the whole signature (the four pointers
    // + an FNV hash of the logical buffer).
    int presses = 0;
    for (int i = 0; i < MAX_RIGHT; i++) {
        Sig before = readSig();
        tap(TILEM_KEY_RIGHT);
        Sig after = readSig();
        if (!after.ok) break;
        if (after == before) break;      // no-op -> already outermost / at end
        presses++;
    }

    // Capture the outer edit buffer + the node blob at editCursor.
    std::vector<uint8_t> editBytes, gapBytes;
    uint8_t flags = 0;
    int capTop = 0, capCur = 0, capTail = 0, capBtm = 0;
    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (home_editing_ok_locked()) {
            capTop = rd16le(0x96F4); capCur = rd16le(0x96F6);
            capTail = rd16le(0x96F8); capBtm = rd16le(0x96FA);
            for (int a = capTop; a < capCur && (int) editBytes.size() < EDIT_CAP; a++)
                editBytes.push_back(rd8((dword) a));
            for (int a = capTail; a < capBtm && (int) editBytes.size() < EDIT_CAP; a++)
                editBytes.push_back(rd8((dword) a));
            for (int i = 0; i < GAP_CAP && capCur + i <= 0xFFFF; i++)
                gapBytes.push_back(rd8((dword) (capCur + i)));
        }
        for (size_t i = 0; i + 5 < editBytes.size(); i++)
            if (editBytes[i] == 0xEF && (editBytes[i+1] == 0x2A || editBytes[i+1] == 0x27)
                && editBytes[i+4] == 0xEF && editBytes[i+5] == 0x2D) { flags |= 1; break; }
    }

    // Restore: exactly `presses` LEFT, then verify the edit state is back.
    for (int i = 0; i < presses; i++) tap(TILEM_KEY_LEFT);
    Sig sigR = readSig();
    uint8_t restoreOk = (sigR == sig0) ? 1 : 0;
    if (!restoreOk)
        LOGW("readMathPrintOuter: edit state NOT restored after %d RIGHT/%d LEFT "
             "(cur %04X->%04X) - copy will be aborted", presses, presses,
             sig0.cur, sigR.ok ? sigR.cur : -1);

    link_exclusive_end();

    uint16_t el = (uint16_t) editBytes.size();
    uint16_t gl = (uint16_t) gapBytes.size();
    std::vector<uint8_t> out;
    out.reserve(8 + el + gl);
    out.push_back(1);
    out.push_back(restoreOk);
    out.push_back((uint8_t) presses);
    out.push_back(flags);
    out.push_back(el & 0xFF); out.push_back((el >> 8) & 0xFF);
    out.push_back(gl & 0xFF); out.push_back((gl >> 8) & 0xFF);
    out.insert(out.end(), editBytes.begin(), editBytes.end());
    out.insert(out.end(), gapBytes.begin(), gapBytes.end());

    jbyteArray arr = env->NewByteArray((jsize) out.size());
    if (arr) env->SetByteArrayRegion(arr, 0, (jsize) out.size(),
                                     reinterpret_cast<const jbyte*>(out.data()));
    return arr;
}



extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_isEmulatorRunning(JNIEnv *, jobject) {
    LOGE("Java_com_retrocalc_app_jni_TilemJniBridge_isEmulatorRunning: globalCalc=%p", globalCalc);
    return (globalCalc != nullptr) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_keepCalculatorAwake(JNIEnv*, jclass) {
    // No-op: preventing Automatic Power Down is now handled inside
    // run_emulator_loop() (see the anti-APD notes near g_lastUserKeyMs).
    // The old implementation here also called tilem_user_timers_reset() and
    // injected a real ON keypress every ~30 s, which disturbed the TI-84
    // programmable timers and any running GetKey loop. The periodic Kotlin
    // caller is now redundant and can be removed.
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_getFlagRegion(JNIEnv* env, jclass) {
    if (!calc) {
        __android_log_print(ANDROID_LOG_ERROR, "TilemJni", "calc is null");
        return nullptr;
    }

    if (!calc->mem) {
        __android_log_print(ANDROID_LOG_ERROR, "TilemJni", "calc->mem is null");
        return nullptr;
    }

    const int address = 0x89F0;  // Flag12 address in TI-83+ RAM

    uint8_t value = calc->mem[address];

    __android_log_print(ANDROID_LOG_DEBUG, "TilemJni", "Flag12 (0x%04X) = 0x%02X", address, value);

    jbyteArray result = env->NewByteArray(1);
    if (!result) return nullptr;

    env->SetByteArrayRegion(result, 0, 1, reinterpret_cast<jbyte*>(&value));
    return result;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_getRamBankArea(JNIEnv* env, jclass) {
    if (!calc) {
        __android_log_print(ANDROID_LOG_ERROR, "TilemJni", "calc is null");
        return nullptr;
    }

    const int logicalStart = 0x8000;
    const int length = 0x4000; // 16KB

    jbyteArray result = env->NewByteArray(length);
    if (!result) return nullptr;

    jbyte buffer[length];

    for (int i = 0; i < length; i++) {
        uint16_t logicalAddr = logicalStart + i;

        // Banköversättning enligt x4_mem_ltop
        uint8_t page = calc->mempagemap[logicalAddr >> 14];

        if (logicalAddr & 0x8000) {
            if (logicalAddr > (0xFFFF - 64 * calc->hwregs[PORT27])) {
                page = 0x40;
            } else if (logicalAddr < (0x8000 + 64 * calc->hwregs[PORT28])) {
                page = 0x41;
            }
        }

        uint32_t physicalAddr = (page << 14) | (logicalAddr & 0x3FFF);

        // Anta att calc->mem är en bytebuffer direkt
        buffer[i] = static_cast<jbyte>(calc->mem[physicalAddr]);
    }

    env->SetByteArrayRegion(result, 0, length, buffer);
    __android_log_print(ANDROID_LOG_DEBUG, "TilemJni", "getRamBankArea: dumped %d bytes from logical 0x8000", length);
    return result;
}