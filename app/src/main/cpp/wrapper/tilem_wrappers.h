#pragma once

#include <stdint.h>
#include <jni.h>
#include <stdio.h>     // For FILE*
#include "tilem.h"     // For TilemCalc*

#ifdef __cplusplus
extern "C" {
#endif


extern TilemCalc* globalCalc;  

void send_lcd_frame(TilemCalc* calc, JNIEnv* env);

/**
 * Save the current emulator state to a file.
 *
 * The implementation typically creates a save file named after the
 * calculator model (e.g., "TI-83.state") in the given directory.
 *
 * @param path Path to the directory or file where the state will be saved.
 * @return true if saving was successful, false otherwise.
 */
bool tilem_save_state(const char* path);

/**
 * Load an emulator state from a file.
 *
 * The implementation searches for a state file named after the current
 * calculator model (e.g., "TI-83.state") in the given directory.
 *
 * @param path Path to the directory or file from which the state will be loaded.
 * @return true if loading was successful, false otherwise.
 */
bool tilem_load_state(const char* path);


#ifdef __cplusplus
}
#endif
