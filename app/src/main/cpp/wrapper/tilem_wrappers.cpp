#ifndef restrict
#define restrict __restrict__
#endif

#include "tilem_wrappers.h"
#include "model_utils.h"

#include <sys/stat.h>
#include <sys/types.h>
#include <chrono>
#include <cstdio>
#include <jni.h>
#include <android/log.h>
#include <vector>
#include <unistd.h>
#include <mutex>

extern "C" {
    #include "tilem_compat.h"
    #include "tilem.h"
    #include "tilem_jni_state.h"
    #include "scancodes.h"
    #include "var_import.h"
    #include "x3.h"
}
#include <thread>

#define LOG_TAG "RetroCalc tilem_wrappers.cpp"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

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


// === Emulator loophantering ===
void lcd_update_loop();
void run_emulator_loop();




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
void send_lcd_frame(TilemCalc* calc, JNIEnv* env) {
    if (!calc || !calc->lcdmem || !env || !g_lcdUtilsClass) return;

    TilemLCDBuffer* lcd = tilem_lcd_buffer_new();
    if (!lcd) return;

    tilem_lcd_get_frame1(calc, lcd);
    if (!lcd->data) {
        tilem_lcd_buffer_free(lcd);
        return;
    }

    std::vector<uint8_t> pixelData;
    convert_lcd_to_bw_pixels(lcd, pixelData);
    tilem_lcd_buffer_free(lcd);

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

void run_emulator_loop() {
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

        // 🔎 Logga VAT-ptr var 50:e frame ≈ 1 gång/sekund
  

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
Java_com_retrocalc_app_jni_TilemJniBridge_startEmulator(JNIEnv* env, jobject, jstring romPath) {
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
    tilem_z80_run_time(calc, 50000, nullptr);
    send_lcd_frame(calc, env);

    const int WAKE_INTERVAL_US = 20 * 1000;
    tilem_z80_set_timer(calc, WAKE_TIMER_ID, WAKE_INTERVAL_US, WAKE_INTERVAL_US, 0);
    tilem_z80_set_timer_period(calc, WAKE_TIMER_ID, WAKE_INTERVAL_US);

    if (!calc->lcd.active) {
        tilem_press_key(calc, TILEM_KEY_ON);
        tilem_release_key(calc, TILEM_KEY_ON);
    }

    emulatorRunning = true;
    std::thread(run_emulator_loop).detach();
    LOGI("Java_com_retrocalc_app_jni_TilemJniBridge_startEmulator: emulator started");

    return JNI_TRUE;
}


extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_pressKey(JNIEnv*, jobject, jint keycode) {
    if (!calc) return;
    tilem_press_key(calc, keycode);
    usleep(30000);
    tilem_release_key(calc, keycode);
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_pressOnly(JNIEnv*, jobject, jint keycode) {
    if (!calc) return;
    tilem_press_key(calc, keycode);
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_releaseOnly(JNIEnv*, jobject, jint keycode) {
    if (!calc) return;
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

extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_loadState(JNIEnv* env, jclass, jstring pathJ) {
    if (!calc) {
        LOGE("Java_com_retrocalc_app_jni_TilemJniBridge_loadState: calc is null!");
        return JNI_FALSE;
    }

    const char* path = env->GetStringUTFChars(pathJ, nullptr);

    FILE* f = fopen(path, "rb");
    if (!f) {
        env->ReleaseStringUTFChars(pathJ, path);
        LOGE("Java_com_retrocalc_app_jni_TilemJniBridge_loadState: could not open file: %s", path);
        return JNI_FALSE;
    }

    int result = tilem_calc_load_state(calc, f, f);
    fclose(f);
    env->ReleaseStringUTFChars(pathJ, path);

    LOGI("Java_com_retrocalc_app_jni_TilemJniBridge_loadState: result = %d", result);
    return result ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_saveState(JNIEnv* env, jclass, jstring pathJ) {
    if (!calc) {
        LOGE("Java_com_retrocalc_app_jni_TilemJniBridge_saveState: calc is null");
        return JNI_FALSE;
    }

    const char* path = env->GetStringUTFChars(pathJ, nullptr);

    FILE* f = fopen(path, "wb");
    if (!f) {
        env->ReleaseStringUTFChars(pathJ, path);
        LOGE("Java_com_retrocalc_app_jni_TilemJniBridge_saveState: could not open file: %s", path);
        return JNI_FALSE;
    }

    // Pass the same file as both romfile and savfile (or split if needed)
    int result = tilem_calc_save_state(calc, f, f);
    fclose(f);

    env->ReleaseStringUTFChars(pathJ, path);

    LOGI("Java_com_retrocalc_app_jni_TilemJniBridge_saveState: result = %d", result);
    return result ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_sendProgramToEmulator(
        JNIEnv *env, jobject /* this */, jstring jname, jbyteArray jdata)
{
    if (!globalCalc) return JNI_FALSE;

    const char *name = env->GetStringUTFChars(jname, nullptr);
    jsize length = env->GetArrayLength(jdata);
    std::vector<uint8_t> data(length);
    env->GetByteArrayRegion(jdata, 0, length, reinterpret_cast<jbyte *>(data.data()));

    bool result = write_program_data(globalCalc, name, data.data(), static_cast<uint16_t>(length));

    env->ReleaseStringUTFChars(jname, name);
    return result ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_sendFileToEmulator(JNIEnv* env, jclass, jstring jpath)
{
    if (!globalCalc) return JNI_FALSE;

    const char* path = env->GetStringUTFChars(jpath, nullptr);

    // Öppna filen
    FILE* f = fopen(path, "rb");
    if (!f) {
        env->ReleaseStringUTFChars(jpath, path);
        return JNI_FALSE;
    }

    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);

    if (size <= 0 || size > 65535) {
        fclose(f);
        env->ReleaseStringUTFChars(jpath, path);
        return JNI_FALSE;
    }

    std::vector<uint8_t> buffer(size);
    fread(buffer.data(), 1, size, f);
    fclose(f);
    env->ReleaseStringUTFChars(jpath, path);

    // Nu: använd emulatorns var-import-funktioner
    // Förslag: använd tilem_var_import (finns i tilem_compat.h)

    // bool success = tilem_var_import(globalCalc, buffer.data(), (uint16_t)size);

//    return success ? JNI_TRUE : JNI_FALSE;
}



extern "C" JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_isEmulatorRunning(JNIEnv *, jobject) {
    LOGE("Java_com_retrocalc_app_jni_TilemJniBridge_isEmulatorRunning: globalCalc=%p", globalCalc);
    return (globalCalc != nullptr) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_retrocalc_app_jni_TilemJniBridge_keepCalculatorAwake(JNIEnv*, jclass) {
    if (!globalCalc) return;
    LOGD("Java_com_retrocalc_app_jni_TilemJniBridge_keepCalculatorAwake: globalCalc=%p", globalCalc);
    tilem_user_timers_reset(globalCalc);
    tilem_press_key(globalCalc, TILEM_KEY_ON);
    usleep(25 * 1000); // 10 ms delay
    tilem_release_key(globalCalc, TILEM_KEY_ON);
}