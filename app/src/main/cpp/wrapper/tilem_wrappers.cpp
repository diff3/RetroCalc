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
static bool load_into_calc(const char* path) {
    FILE* f = fopen(path, "rb");
    if (!f) return false;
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

    std::lock_guard<std::mutex> lock(emulatorMutex);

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

    if (calc) {
        LOGE("tilem_load_state: freeing existing calc instance");
        tilem_calc_free(calc);
        calc = nullptr;
    }

    calc = tilem_calc_new(g_model_id);
    if (!calc) {
        LOGE("tilem_load_state: tilem_calc_new returned null");
        return false;
    }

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
    emulatorRunning = true;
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
    const long APD_MANUAL_OFF_GRACE_MS  = 4000;  // key within this window => manual OFF
    bool wasPoweredOff   = false;
    bool userPoweredOff  = false;
    int  onPulseCooldown = 0;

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

            if (poweredOff && !userPoweredOff) {
                if (--onPulseCooldown <= 0) {
                    // Same effect as TilEm's tilem_em_wake_up(): a bare ON pulse.
                    tilem_press_key(calc, TILEM_KEY_ON);
                    tilem_release_key(calc, TILEM_KEY_ON);
                    onPulseCooldown = ON_PULSE_COOLDOWN_FRAMES;
                }
            }
            wasPoweredOff = poweredOff;

            }  // end if (!g_linkBusy)
        }

        std::this_thread::sleep_until(nextFrameTime);
        nextFrameTime += std::chrono::milliseconds(FRAME_INTERVAL_MS);
    }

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


extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_startEmulator(JNIEnv* env, jobject, jstring romPath) {
    std::lock_guard<std::mutex> lock(emulatorMutex);

    if (emulatorRunning) {
        LOGW("startEmulator: emulator already running");
        return JNI_FALSE;
    }

    const char* path = env->GetStringUTFChars(romPath, nullptr);
    currentRomPath = path;
    g_model_id = get_model_id_from_path(path);
    env->ReleaseStringUTFChars(romPath, path);

    if (g_model_id == 0) {
        LOGE("startEmulator: invalid ROM");
        return JNI_FALSE;
    }

    calc = tilem_calc_new(g_model_id);
    globalCalc = calc;

    if (!calc || !tilem_calc_load_rom(calc, currentRomPath.c_str())) {
        LOGE("startEmulator: failed to load calculator");
        return JNI_FALSE;
    }

    apply_model_reset(calc, g_model_id);

    // ⚙️ Sätt CPU-hastighet i kHz (standard för TI-83+ är ~6 MHz)
    tilem_z80_set_speed(calc, 6000);

    // ⏰ WAKE_TIMER håller CPU vaken – simulerar TI-OS timer interrupts
    const int WAKE_INTERVAL_US = 20000; // 20ms ≈ 50Hz
    tilem_z80_set_timer(calc, WAKE_TIMER_ID, WAKE_INTERVAL_US, WAKE_INTERVAL_US, 0);
    tilem_z80_set_timer_period(calc, WAKE_TIMER_ID, WAKE_INTERVAL_US);

    // 🔌 Starta om den om displayen verkar vara "av"
    if (!calc->lcd.active) {
        tilem_press_key(calc, TILEM_KEY_ON);
        tilem_release_key(calc, TILEM_KEY_ON);
    }

    emulatorRunning = true;
    g_status.lastUpdate = std::chrono::steady_clock::now();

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

    LOGI("startEmulator: emulator started");
    return JNI_TRUE;
}


extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_pressKey(JNIEnv*, jobject, jint keycode) {
    if (!calc) return;
    g_stateDirty.store(true);   // user interaction -> state may change
    note_user_key(keycode);
    { std::lock_guard<std::mutex> lock(emulatorMutex); tilem_press_key(calc, keycode); }
    usleep(30000);
    { std::lock_guard<std::mutex> lock(emulatorMutex); tilem_release_key(calc, keycode); }
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_pressOnly(JNIEnv*, jobject, jint keycode) {
    if (!calc) return;
    g_stateDirty.store(true);
    note_user_key(keycode);
    std::lock_guard<std::mutex> lock(emulatorMutex);
    tilem_press_key(calc, keycode);
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_releaseOnly(JNIEnv*, jobject, jint keycode) {
    if (!calc) return;
    g_stateDirty.store(true);
    note_user_key(keycode);
    std::lock_guard<std::mutex> lock(emulatorMutex);
    tilem_release_key(calc, keycode);
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_stopEmulator(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(emulatorMutex);

    if (!emulatorRunning) {
        LOGI("Java_com_retrocalc_app_jni_TilemJniBridge_stopEmulator: no emulator running");
        return;
    }

    emulatorRunning = false;
    LOGI("Java_com_retrocalc_app_jni_TilemJniBridge_stopEmulator: emulator flagged to stop");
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
static dword link_step_slice() {
    std::lock_guard<std::mutex> lk(emulatorMutex);
    if (!emulatorRunning || !calc) return TILEM_STOP_LINK_ERROR;
    dword sr = tilem_z80_run_time(calc, LINK_SLICE_US, nullptr);
    g_status.lastUpdate = std::chrono::steady_clock::now();
    return sr;
}

// Clock one byte out to the calc. 0 on success, -1 on timeout/error.
static int link_send_byte(byte value) {
    // wait until the graylink is idle, then submit
    for (;;) {
        {
            std::lock_guard<std::mutex> lk(emulatorMutex);
            if (!emulatorRunning || !calc) return -1;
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
        {
            std::lock_guard<std::mutex> lk(emulatorMutex);
            if (!emulatorRunning || !calc) return -1;
            if (tilem_linkport_graylink_ready(calc)) return 0;
        }
        if (link_deadline_passed()) return -1;
        if (link_step_slice() & TILEM_STOP_LINK_ERROR) return -1;
        std::this_thread::yield();
    }
}

// Clock one byte in from the calc. 0..255 on success, -1 on timeout/error.
static int link_get_byte() {
    for (;;) {
        {
            std::lock_guard<std::mutex> lk(emulatorMutex);
            if (!emulatorRunning || !calc) return -1;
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
    if (link_send_byte(DB_PC_TI84P)) return -1;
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

// Parse a TI-83+/84+ variable-file container and return every PRGM /
// protected-PRGM entry it holds, in file order.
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

        if (type == 0x05 || type == 0x06) {   // program / protected program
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
    if (!g_programTransferAllowed.load()) return LINK_ERR_UNSUPPORTED_ROM;
    if (!calc || !emulatorRunning) return LINK_ERR_NOT_READY;
    if (!bytesJ) return LINK_ERR_READ;

    jsize n = env->GetArrayLength(bytesJ);
    if (n <= 0) return LINK_ERR_READ;
    std::vector<byte> file((size_t) n);
    env->GetByteArrayRegion(bytesJ, 0, n, reinterpret_cast<jbyte*>(file.data()));

    byte name8[8], type = 0;
    std::vector<byte> vardata;
    int prc = parse_8xp(file.data(), (int) n, name8, &type, &vardata);
    if (prc != LINK_OK) {
        LOGE("sendProgram: parse_8xp -> %d", prc);
        return prc;
    }
    LOGI("sendProgram: '%.8s' type=0x%02X size=%zu", (const char*)name8, type, vardata.size());

    if (g_linkBusy.exchange(true)) return LINK_ERR_XFER;   // another transfer in flight
    g_linkDeadline = std::chrono::steady_clock::now() + std::chrono::seconds(20);

    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        // Make sure the calc is awake so its link ISR runs.
        if (calc->z80.halted && !calc->poweronhalt) {
            tilem_press_key(calc, TILEM_KEY_ON);
            tilem_release_key(calc, TILEM_KEY_ON);
        }
        tilem_linkport_graylink_reset(calc);
        calc->linkport.linkemu = TILEM_LINK_EMULATOR_GRAY;
    }

    int rc = dbus_send_variable(name8, type, vardata.data(), (int) vardata.size());

    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        calc->linkport.linkemu = TILEM_LINK_EMULATOR_NONE;
        tilem_linkport_graylink_reset(calc);
    }
    g_linkBusy.store(false);

    if (rc == LINK_OK) g_stateDirty.store(true);   // calc RAM changed
    LOGI("sendProgram: rc=%d", rc);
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

// Claim the link, connect the virtual GrayLink, wake the calc if asleep.
// Returns false if another transfer is already running.
static bool link_session_begin(int deadline_secs) {
    if (!calc || !emulatorRunning) return false;
    if (g_linkBusy.exchange(true)) return false;
    g_linkDeadline = std::chrono::steady_clock::now() + std::chrono::seconds(deadline_secs);
    std::lock_guard<std::mutex> lk(emulatorMutex);
    if (calc->z80.halted && !calc->poweronhalt) {
        tilem_press_key(calc, TILEM_KEY_ON);
        tilem_release_key(calc, TILEM_KEY_ON);
    }
    tilem_linkport_graylink_reset(calc);
    calc->linkport.linkemu = TILEM_LINK_EMULATOR_GRAY;
    return true;
}

static void link_session_end() {
    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (calc) {
            calc->linkport.linkemu = TILEM_LINK_EMULATOR_NONE;
            tilem_linkport_graylink_reset(calc);
        }
    }
    g_linkBusy.store(false);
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
    byte name[8];
    byte type;      // 0x05 program, 0x06 protected/locked program
    int  size;
    bool archived;
};

// libticalcs calc_73.c::get_dirlist  (silent REQ for TI83p_DIR)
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

        if (type == 0x05 || type == 0x06) {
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

// Returns String[] of "name\ttype\tsize\tarchived" for every PRGM / protected
// PRGM on the calculator. Empty array on failure (check linkLastError()).
extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_listPrograms(JNIEnv* env, jclass) {
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray empty = env->NewObjectArray(0, strCls, nullptr);

    if (!g_programTransferAllowed.load()) { g_lastLinkError.store(LINK_ERR_UNSUPPORTED_ROM); return empty; }
    if (!link_session_begin(25)) { g_lastLinkError.store(LINK_ERR_NOT_READY); return empty; }
    std::vector<ProgRow> rows;
    int rc = dbus_list_programs(rows);
    link_session_end();
    g_lastLinkError.store(rc);
    LOGI("listPrograms: rc=%d, %zu program(s)", rc, rows.size());
    if (rc != LINK_OK) return empty;

    jobjectArray arr = env->NewObjectArray((jsize) rows.size(), strCls, nullptr);
    for (size_t i = 0; i < rows.size(); i++) {
        char nm[9] = {0};
        memcpy(nm, rows[i].name, 8);
        for (int k = 7; k >= 0 && (nm[k] == 0 || nm[k] == ' '); k--) nm[k] = 0;
        char line[64];
        snprintf(line, sizeof(line), "%s\t%d\t%d\t%d",
                 nm, rows[i].type, rows[i].size, rows[i].archived ? 1 : 0);
        jstring s = env->NewStringUTF(line);
        env->SetObjectArrayElement(arr, (jsize) i, s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

// Requests program <name> (type 0x05/0x06) from the calc and returns a complete
// .8xp as a byte[]. Empty array on failure (check linkLastError()).
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_exportProgram(JNIEnv* env, jclass,
                                                        jstring nameJ, jint typeJ,
                                                        jboolean archivedJ) {
    jbyteArray empty = env->NewByteArray(0);
    if (!g_programTransferAllowed.load()) { g_lastLinkError.store(LINK_ERR_UNSUPPORTED_ROM); return empty; }
    if (!nameJ) { g_lastLinkError.store(LINK_ERR_BUILD); return empty; }

    const char* c_name = env->GetStringUTFChars(nameJ, nullptr);
    byte name8[8] = {0};
    for (int i = 0; i < 8 && c_name && c_name[i]; i++) name8[i] = (byte) c_name[i];
    env->ReleaseStringUTFChars(nameJ, c_name);
    byte type = (byte)(typeJ == 6 ? 0x06 : 0x05);
    bool archived = (archivedJ == JNI_TRUE);

    if (!link_session_begin(25)) { g_lastLinkError.store(LINK_ERR_NOT_READY); return empty; }
    std::vector<byte> prog;
    int rc = dbus_receive_program(name8, type, archived, prog);
    link_session_end();

    if (rc != LINK_OK) { g_lastLinkError.store(rc); LOGE("exportProgram: recv rc=%d", rc); return empty; }

    std::vector<byte> file = build_8xp(name8, type, archived, prog);

    // Symmetry check: the file we just built must parse back the same way import does.
    byte pn[8]; byte pt = 0; std::vector<byte> pd;
    if (parse_8xp(file.data(), (int) file.size(), pn, &pt, &pd) != LINK_OK
        || pt != type || pd.size() != prog.size()
        || memcmp(pd.data(), prog.data(), prog.size()) != 0) {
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
// LCD touch helpers - cursor movement only (TI-84 Plus OS 2.55MP, verified
// RAM addresses). "Copy visible line" does NOT use any of this - see
// getLcdFrame() above, which reads the LCD framebuffer instead.
//
//   cxCurApp  0x859A   0x40 == home screen
//   curRow    0x844B   cursor screen row  0..7
//   curCol    0x844C   cursor screen col  0..15
//   editTop/editCursor/editTail/editBtm 0x96F4/F6/F8/FA  edit gap-buffer pointers
//   winLeft   0x97A8   horizontal scroll offset of the entry
//
// All RAM read via calc->hw.z80_rdmem (bank-safe); nothing here writes RAM.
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

// [state, curRow, curCol, winLeft]  (state: 1 = home + editing, 0 = not usable)
extern "C" JNIEXPORT jintArray JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_readHomeCursor(JNIEnv* env, jclass) {
    jint v[4] = {0, 0, 0, 0};
    if (calc && emulatorRunning) {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (home_editing_ok_locked()) {
            v[0] = 1;
            v[1] = rd8(0x844B);
            v[2] = rd8(0x844C);
            v[3] = rd8(0x97A8);
        }
    }
    jintArray arr = env->NewIntArray(4);
    env->SetIntArrayRegion(arr, 0, 4, v);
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

// Feedback-loop cursor move: press LEFT/RIGHT and re-read curCol after each,
// letting TI-OS move its own cursor. Returns the number of presses sent, -1 on
// failure. Runs on a Kotlin worker thread (exclusive via g_linkBusy).
extern "C" JNIEXPORT jint JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_moveHomeCursor(JNIEnv*, jclass, jint targetRow, jint targetCol) {
    if (!link_exclusive_begin(8)) return -1;

    int moves = 0, stalled = 0;
    const int MAX_ITERS = 40;
    int result = -1;

    // Confirm we are still on the home editor with winLeft == 0.
    {
        std::lock_guard<std::mutex> lk(emulatorMutex);
        if (!home_editing_ok_locked() || rd8(0x97A8) != 0 || rd8(0x844B) != targetRow) {
            link_exclusive_end();
            return -1;
        }
    }

    for (int i = 0; i < MAX_ITERS; i++) {
        int curRow, curCol;
        { std::lock_guard<std::mutex> lk(emulatorMutex); curRow = rd8(0x844B); curCol = rd8(0x844C); }

        if (curRow != targetRow) { result = moves; break; }   // wrapped off the row
        if (curCol == targetCol) { result = moves; break; }

        int key = (curCol > targetCol) ? TILEM_KEY_LEFT : TILEM_KEY_RIGHT;
        { std::lock_guard<std::mutex> lk(emulatorMutex); tilem_press_key(calc, key); }
        link_run_sim(25000);
        { std::lock_guard<std::mutex> lk(emulatorMutex); tilem_release_key(calc, key); }
        link_run_sim(25000);
        moves++;

        int newRow, newCol;
        { std::lock_guard<std::mutex> lk(emulatorMutex); newRow = rd8(0x844B); newCol = rd8(0x844C); }

        if (newRow == curRow && newCol == curCol) {           // did not move -> edge
            if (++stalled >= 2) { result = moves; break; }
        } else {
            stalled = 0;
        }
        // overshoot: went past the target column -> one step back and stop
        if (newRow == targetRow &&
            ((key == TILEM_KEY_LEFT  && newCol < targetCol) ||
             (key == TILEM_KEY_RIGHT && newCol > targetCol))) {
            int back = (key == TILEM_KEY_LEFT) ? TILEM_KEY_RIGHT : TILEM_KEY_LEFT;
            { std::lock_guard<std::mutex> lk(emulatorMutex); tilem_press_key(calc, back); }
            link_run_sim(25000);
            { std::lock_guard<std::mutex> lk(emulatorMutex); tilem_release_key(calc, back); }
            link_run_sim(25000);
            moves++;
            result = moves;
            break;
        }
    }
    if (result < 0) result = moves;

    link_exclusive_end();
    LOGI("moveHomeCursor: target=(%d,%d) moves=%d", targetRow, targetCol, moves);
    return result;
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