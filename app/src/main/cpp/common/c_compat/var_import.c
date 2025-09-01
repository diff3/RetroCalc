#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <android/log.h>
#include <stdbool.h>
#include "tilem.h"
#include "retrocalc_api.h"
#include "x3.h"
#include "vat_utils.h"

#define LOG_TAG "RetroCalc var_import.c"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_AR__)

// Primärt testad på TI-83+. Adress kan justeras för andra modeller
#define DEFAULT_PROGRAM_ADDR 0x9D95

// 🧠 Metadata för att kunna slutföra importen senare
static char pendingProgramName[9] = {0};  // 8 chars + null
static uint16_t pendingProgramAddr = 0;
static uint16_t pendingProgramLength = 0;

// Lagring för VAT-fasen
static char lastProgName[9] = {0};  // max 8 + null
static uint16_t lastProgAddr = 0;
static uint16_t lastProgLen = 0;
bool import_var_data(TilemCalc *calc, const char *filename) {
    FILE *f = fopen(filename, "rb");
    if (!f) {
        LOGD("import_var_data: Failed to open file %s", filename);
        return false;
    }

    // Header
    char header[8];
    fread(header, 1, 8, f);
    if (memcmp(header, "**TI83F*", 8) != 0 && memcmp(header, "**TI83**", 8) != 0) {
        LOGD("import_var_data: Invalid file header");
        fclose(f);
        return false;
    }

    // Läs längd (offset 0x35, 2 bytes LE)
    fseek(f, 0x35, SEEK_SET);
    uint8_t lenBuf[2];
    fread(lenBuf, 1, 2, f);
    size_t dataLength = lenBuf[0] | (lenBuf[1] << 8);
    LOGD("import_var_data: Program data length = %zu", dataLength);

    // Läs namn (offset 0x39)
    fseek(f, 0x39, SEEK_SET);
    fread(lastProgName, 1, 8, f);
    lastProgName[8] = '\0';
    LOGD("import_var_data: Program name = %.8s", lastProgName);

    // Läs datainnehåll (offset 0x3B)
    fseek(f, 0x3B, SEEK_SET);
    uint8_t *buffer = (uint8_t*) malloc(dataLength);
    if (!buffer) {
        LOGD("import_var_data: Memory allocation failed");
        fclose(f);
        return false;
    }
    fread(buffer, 1, dataLength, f);
    fclose(f);

    // Skriv till RAM
    for (size_t i = 0; i < dataLength; ++i) {
        x3_z80_wrmem(calc, DEFAULT_PROGRAM_ADDR + i, buffer[i]);
    }
    LOGD("import_var_data: Wrote %zu bytes to address 0x%04X", dataLength, DEFAULT_PROGRAM_ADDR);

    // Verifiera minne (visa upp till 16 bytes)
    LOGD("write_program_data: Verifying memory...");
    for (size_t i = 0; i < dataLength && i < 16; ++i) {
        uint8_t actual = x3_z80_rdmem(calc, DEFAULT_PROGRAM_ADDR + i);
LOGD("Memory at 0x%04X = 0x%02X (expected 0x%02X)", 
     (unsigned int)(DEFAULT_PROGRAM_ADDR + i), actual, buffer[i]);
    }

    free(buffer);

    // Spara värden till finalize (både last* och pending*)
    lastProgAddr = DEFAULT_PROGRAM_ADDR;
    lastProgLen = dataLength;

    strncpy(pendingProgramName, lastProgName, 8);
    pendingProgramName[8] = '\0';
    pendingProgramAddr = lastProgAddr;
    pendingProgramLength = lastProgLen;

    return true;
}

bool write_program_data(TilemCalc *calc, const char *name, const uint8_t *data, uint16_t length) {
    if (!calc || !name || !data || length == 0) {
        LOGD("write_program_data: Invalid input");
        return false;
    }

    strncpy(pendingProgramName, name, 8);
    pendingProgramName[8] = '\0';
    pendingProgramLength = length;
    pendingProgramAddr = DEFAULT_PROGRAM_ADDR;

    for (uint16_t i = 0; i < length; ++i) {
        x3_z80_wrmem(calc, DEFAULT_PROGRAM_ADDR + i, data[i]);
    }

    LOGD("write_program_data: Wrote %u bytes to address 0x%04X for program %s",
         length, DEFAULT_PROGRAM_ADDR, pendingProgramName);

    return true;
}
/**
 * Steg 2: Skapa VAT-entry så programmet dyker upp i PRGM-menyn.
 */
bool finalize_program_import(TilemCalc *calc) {
    LOGD("finalize_program_import: called");

    if (!calc) {
        LOGE("finalize_program_import: calc is null");
        return false;
    }

    LOGD("finalize_program_import: name=%s len=%d addr=0x%X",
          pendingProgramName, pendingProgramLength, pendingProgramAddr);

    if (pendingProgramName[0] == 0 || pendingProgramLength == 0 || pendingProgramAddr == 0) {
        LOGE("finalize_program_import: Missing metadata");
        return false;
    }

    LOGD("finalize_program_import: Creating VAT for %s", pendingProgramName);
    return create_vat_entry(calc, pendingProgramName, pendingProgramAddr, pendingProgramLength);
}