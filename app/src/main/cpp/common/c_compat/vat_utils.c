#include <stdio.h>
#include <string.h>
#include <android/log.h>
#include <stdbool.h> 
#include "tilem.h"
#include "x3.h"

#define LOG_TAG "RetroCalc var_utils.c"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

#define VAT_ENTRY_SIZE 12 // 2 (addr) + 1 (typ) + 8 (namn) + 1 (terminator)

// För att undvika duplicering
static uint16_t lastWrittenVatPtr = 0;

bool create_vat_entry(TilemCalc *calc, const char *name, uint16_t progAddr, uint16_t length) {
    if (!calc || !name || name[0] == '\0') {
        LOGE("create_vat_entry: Invalid input");
        return false;
    }

    // Läs vatPtr
    uint16_t vatPtr = x3_z80_rdmem(calc, 0x800C) | (x3_z80_rdmem(calc, 0x800C + 1) << 8);
    LOGD("create_vat_entry: Original vatPtr = 0x%04X", vatPtr);

    if (vatPtr == 0x0000) {
        LOGW("create_vat_entry: vatPtr is 0x0000 – PRGM-menu may not yet be opened. Proceeding anyway.");
    }

    if (vatPtr == lastWrittenVatPtr) {
        LOGD("create_vat_entry: Skipping duplicate VAT write to 0x%04X", vatPtr);
        return false;
    }

    // Beräkna ny VAT-plats
    uint16_t newVatPtr = vatPtr - VAT_ENTRY_SIZE;
    uint8_t entry[VAT_ENTRY_SIZE] = {0};

    entry[0] = progAddr & 0xFF;
    entry[1] = (progAddr >> 8) & 0xFF;
    entry[2] = 0x05; // Typ = program

    // Kopiera namn och pad till 8 tecken med 0x00
    for (int i = 0; i < 8; i++) {
        if (i < strlen(name)) {
            char c = name[i];
            // Konvertera till versal om nödvändigt
            if (c >= 'a' && c <= 'z') c -= 32;
            entry[3 + i] = (uint8_t) c;
        } else {
            entry[3 + i] = 0x00;
        }
    }

    // Terminator
    entry[11] = 0x00;

    // Debug: skriv ut bytes som ska skrivas
    char hexDump[64] = {0};
    for (int i = 0; i < VAT_ENTRY_SIZE; i++) {
        char tmp[6];
        snprintf(tmp, sizeof(tmp), "%02X ", entry[i]);
        strcat(hexDump, tmp);
    }
    LOGD("create_vat_entry: VAT entry dump: %s", hexDump);
    LOGD("create_vat_entry: Writing entry to 0x%04X", newVatPtr);

    for (int i = 0; i < VAT_ENTRY_SIZE; i++) {
        x3_z80_wrmem(calc, newVatPtr + i, entry[i]);
    }

    // Uppdatera vatPtr
    x3_z80_wrmem(calc, 0x800C, newVatPtr & 0xFF);
    x3_z80_wrmem(calc, 0x800C + 1, (newVatPtr >> 8) & 0xFF);

    lastWrittenVatPtr = newVatPtr;

    LOGD("create_vat_entry: Updated vatPtr = 0x%04X", newVatPtr);
    LOGD("create_vat_entry: Program data at = 0x%04X, length = %d", progAddr, length);

    return true;
}