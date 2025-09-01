#pragma once

#ifdef __cplusplus
extern "C" {
#endif

#include <stdbool.h>
#include <stdio.h>      // behövs för FILE*
#include "tilem.h"      // behövs för TilemCalc*

typedef struct _TilemLCDBuffer TilemLCDBuffer;

// Funktioner vi använder i JNI-wrappers
char tilem_guess_rom_type(FILE* romfile);
TilemCalc* tilem_calc_new(char id);
int tilem_calc_load_rom(TilemCalc* calc, const char* path);
void tilem_hw_power_on(TilemCalc* calc);
void tilem_z80_reset(TilemCalc* calc);
unsigned int tilem_z80_run_time(TilemCalc* calc, int usec, int* remaining);
void tilem_lcd_get_frame(TilemCalc* calc, TilemLCDBuffer* buffer);

// Knappfunktioner (nu korrekt definierade)
void tilem_press_key(TilemCalc* calc, int key);
void tilem_release_key(TilemCalc* calc, int key);

#ifdef __cplusplus
}
#endif
