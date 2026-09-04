#ifndef restrict
#define restrict __restrict__
#endif
#include <thread>          

#include <pthread.h> 
#include <unistd.h>  
#include <jni.h>
#include <android/log.h>
#include "tilem_wrappers.h"
#include "tilem_jni_state.h"
//#include "link_receive.h"

extern "C" {
   // #include "link_receive.h"
}

#define LOG_TAG "RetroCalc tilem_jni_state.cpp"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)


extern "C" {

/**
 * JNI bridge: Save the current calculator emulator state to a file.
 *
 * @param env   JNI environment pointer.
 * @param thiz  Java object calling this method (unused here).
 * @param path  Java string representing the directory where the state file will be saved.
 *
 * The final state file name is determined inside tilem_save_state(),
 * which uses the calculator model name to generate a file like "<ModelName>.state".
 *
 * @return JNI_TRUE if the save succeeded, JNI_FALSE otherwise.
 */
JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_MainActivity_saveState(JNIEnv* env, jobject /* thiz */, jstring path) {
    if (path == nullptr) {
        LOGE("RetroCalc saveState path is null");
        return JNI_FALSE;
    }

    const char* c_path = env->GetStringUTFChars(path, nullptr);
    if (!c_path) {
        LOGE("RetroCalc saveState could not convert jstring to C-string");
        return JNI_FALSE;
    }

    LOGI("RetroCalc saveState attempting to save to %s", c_path);
    bool result = tilem_save_state(c_path);
    env->ReleaseStringUTFChars(path, c_path);

    LOGI("RetroCalc saveState result = %s", result ? "true" : "false");
    return result ? JNI_TRUE : JNI_FALSE;
}

/**
 * JNI bridge: Load a previously saved calculator emulator state from a file.
 *
 * @param env   JNI environment pointer.
 * @param thiz  Java object calling this method (unused here).
 * @param path  Java string representing the directory containing the state file.
 *
 * The actual state file name is determined inside tilem_load_state(),
 * which uses the calculator model name to find the correct file like "<ModelName>.state".
 *
 * @return JNI_TRUE if the load succeeded, JNI_FALSE otherwise.
 */
JNIEXPORT jboolean JNICALL
Java_com_retrocalc_app_MainActivity_loadState(JNIEnv* env, jobject /* thiz */, jstring path) {
    if (path == nullptr) {
        LOGE("RetroCalc loadState path is null");
        return JNI_FALSE;
    }

    const char* c_path = env->GetStringUTFChars(path, nullptr);
    if (!c_path) {
        LOGE("RetroCalc loadState could not convert jstring to C-string");
        return JNI_FALSE;
    }

    LOGI("RetroCalc loadState attempting to load from %s", c_path);
    bool result = tilem_load_state(c_path);
    env->ReleaseStringUTFChars(path, c_path);

    LOGI("RetroCalc loadState result = %s", result ? "true" : "false");
    return result ? JNI_TRUE : JNI_FALSE;
}

} 
