#pragma once
#include <cstdio>    // For FILE*
#ifndef restrict
#define restrict __restrict__
#endif
#include <jni.h>     // For JNIEnv, jstring
#include "tilem.h"   // For TilemCalc definition

#ifdef __cplusplus
extern "C" {
#endif

/**
 * @brief Resets the hardware state for the TI-81.
 *
 * Initializes registers, memory mapping, CPU speed, and timers according
 * to TI-81 hardware behavior.
 *
 * @param calc Pointer to the calculator instance to reset.
 */
void x1_reset(TilemCalc* calc);

/**
 * @brief Resets the hardware state for the TI-82.
 */
void x2_reset(TilemCalc* calc);

/**
 * @brief Resets the hardware state for the TI-83.
 */
void x3_reset(TilemCalc* calc);

/**
 * @brief Resets the hardware state for the TI-84 Plus.
 */
void x4_reset(TilemCalc* calc);

/**
 * @brief Resets the hardware state for the TI-85.
 */
void x5_reset(TilemCalc* calc);

/**
 * @brief Resets the hardware state for the TI-86.
 */
void x6_reset(TilemCalc* calc);

/**
 * @brief Resets the hardware state for the TI-73.
 */
void x7_reset(TilemCalc* calc);

/**
 * @brief Resets the hardware state for the TI-Nspire (84+ emulator mode).
 */
void xn_reset(TilemCalc* calc);

/**
 * @brief Resets the hardware state for the TI-83 Plus.
 */
void xp_reset(TilemCalc* calc);

/**
 * @brief Resets the hardware state for the TI-83 Plus Silver Edition.
 */
void xs_reset(TilemCalc* calc);

/**
 * @brief Resets the hardware state for the TI-84 Plus Silver Edition.
 */
void xz_reset(TilemCalc* calc);

/**
 * @brief Detects the calculator model type from a ROM file stream.
 *
 * This function reads from the given FILE* and determines which model the ROM belongs to.
 *
 * @param romfile Opened FILE* pointing to a ROM image.
 * @return Model ID character (e.g., '3' for TI-83) or 0 if detection fails.
 */
char tilem_guess_rom_type(FILE* romfile);

#ifdef __cplusplus
}
#endif

/**
 * @brief Determines the calculator model ID from a ROM file path.
 *
 * Opens the ROM file and calls tilem_guess_rom_type() internally.
 *
 * @param path Filesystem path to the ROM file.
 * @return Model ID character or 0 if detection fails.
 */
char get_model_id_from_path(const char* path);

/**
 * @brief Determines the calculator model ID from a Java string.
 *
 * Converts a JNI jstring to a C string, calls get_model_id_from_path(),
 * then releases the JNI string.
 *
 * @param env JNI environment pointer.
 * @param romPath Java string with the ROM file path.
 * @return Model ID character or 0 if detection fails.
 */
char get_model_id_from_jstring(JNIEnv* env, jstring romPath);

/**
 * @brief Returns the human-readable calculator model name.
 *
 * Used for displaying the model in the UI and for naming save-state files.
 *
 * @param model_id The model ID character.
 * @return A string containing the model name (e.g., "TI-83") or "Unknown Model".
 */
const char* get_model_name_from_id(char model_id);

/**
 * @brief Performs a model-specific hardware reset.
 *
 * Calls the appropriate xN_reset() function for the given model.
 *
 * @param calc Pointer to the calculator instance to reset.
 * @param model_id The model ID character.
 */
void apply_model_reset(TilemCalc* calc, char model_id);

/**
 * @brief Global variable holding the active ROM’s model ID.
 *
 * This is set when a ROM is loaded and used to determine which reset
 * function to call and how to handle model-specific behavior.
 */
extern char g_model_id;
