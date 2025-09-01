#include "model_utils.h"

extern "C" {
    #include <android/log.h>
    #include <cstdio>
}

#define LOG_TAG "ModelDebug"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)

/**
 * Global variable holding the currently loaded calculator model ID.
 *
 * This is set when a ROM is loaded (via get_model_id_from_path / get_model_id_from_jstring)
 * and used throughout the emulator to determine model-specific behavior.
 *
 * Example values:
 *  '3'  = TI-83
 *  'p'  = TI-83 Plus
 *  '6'  = TI-86
 */
char g_model_id = 0;

/**
 * @brief Detects the calculator model ID from a ROM file path.
 *
 * Opens the given ROM file, reads its header, and determines the model type
 * using tilem_guess_rom_type().
 *
 * @param path Absolute or relative path to the ROM file.
 * @return The model ID character (e.g., '3' for TI-83), or 0 if detection fails.
 */
char get_model_id_from_path(const char* path) {
    LOGD("get_model_id_from_path path=%s", path);

    FILE* romfile = fopen(path, "rb");
    if (!romfile) {
        LOGW("get_model_id_from_path failed to open ROM file");
        return 0;
    }

    char model_id = tilem_guess_rom_type(romfile);
    fclose(romfile);

    LOGD("get_model_id_from_path model_id='%c'", model_id);
    return model_id;
}

/**
 * @brief Detects the calculator model ID from a Java String (JNI version).
 *
 * This is a convenience wrapper around get_model_id_from_path() that accepts a
 * jstring from the Android side, converts it to a C string, and releases it after use.
 *
 * @param env The JNI environment pointer.
 * @param romPath Java string containing the ROM file path.
 * @return The model ID character, or 0 if detection fails.
 */
char get_model_id_from_jstring(JNIEnv* env, jstring romPath) {
    const char* path = env->GetStringUTFChars(romPath, nullptr);
    LOGD("get_model_id_from_jstring path=%s", path);

    char model_id = get_model_id_from_path(path);
    env->ReleaseStringUTFChars(romPath, path);

    LOGD("get_model_id_from_jstring model_id='%c'", model_id);
    return model_id;
}

/**
 * @brief Converts a model ID to its human-readable calculator name.
 *
 * This function is used both for UI display (e.g., showing "TI-83" in menus)
 * and for naming save-state files (e.g., "TI-83.state").
 *
 * @param model_id The model ID character.
 * @return A string containing the model name, or "Unknown Model" if not recognized.
 */
const char* get_model_name_from_id(char model_id) {
    LOGD("get_model_name_from_id model_id='%c'", model_id);
    switch (model_id) {
        case '1': return "TI-81";
        case '2': return "TI-82";
        case '3': return "TI-83";
        case 'p': return "TI-83 Plus";
        case 's': return "TI-83 Plus SE";
        case '4': return "TI-84 Plus";
        case 'z': return "TI-84 Plus SE";
        case 'n': return "TI-Nspire (84+ emu)";
        case '5': return "TI-85";
        case '6': return "TI-86";
        case '7': return "TI-73";
        case 'f': return "TI-76.fr";
        default:  return "Unknown Model";
    }
}

/**
 * @brief Applies a model-specific hardware reset.
 *
 * Calls the appropriate reset function for the given model ID. This sets up
 * CPU speed, timers, and memory mapping according to the real calculator’s
 * hardware behavior.
 *
 * @param calc Pointer to the active TilemCalc instance.
 * @param model_id The model ID character.
 */
void apply_model_reset(TilemCalc* calc, char model_id) {
    LOGD("apply_model_reset model_id='%c'", model_id);
    switch (model_id) {
        case '1': x1_reset(calc); break;
        case '2': x2_reset(calc); break;
        case '3': x3_reset(calc); break;
        case 'p': xp_reset(calc); break;
        case 's': xs_reset(calc); break;
        case '4': x4_reset(calc); break;
        case 'z': xz_reset(calc); break;
        case 'n': xn_reset(calc); break;
        case '5': x5_reset(calc); break;
        case '6': x6_reset(calc); break;
        case '7': x7_reset(calc); break;
        case 'f': /* TODO: Add reset function for TI-76.fr */ break;
        default:
            LOGW("apply_model_reset: unknown model_id '%c', skipping reset", model_id);
            break;
    }
}
