
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <android/log.h>
#include "tilem.h"
#include "x3.h"
#include "retrocalc_api.h"
#include <jni.h>
#include <stdbool.h>
#include "var_import.h"

#include "tilem_jni_state.h" 

// Fallback-typedefs om projektet inte tillhandahåller dem
typedef unsigned char byte;
typedef unsigned int dword;

#define LOG_TAG "RetroCalc retrocalc_api.c"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

#define TI83_RAM_SIZE (32 * 1024) // 32 KiB

// TI-83+/83 program brukar laddas i RAM runt 0x9D95 (förenklad modell)
#define LOAD_ADDR 0x9D95
#define RAM_SIZE  (32 * 1024)

// liten LE-läsare, gör namnet unikt så vi undviker krockar
static inline uint16_t rc_rd16le(const uint8_t *p) {
    return (uint16_t)(p[0] | ((uint16_t)p[1] << 8));
}

/* Writes a block into calculator RAM */
int rc_write_ram(TilemCalc *calc, unsigned int addr, const void *data, size_t size) {
    LOGD("rc_write_ram");

    if (!calc) {
        LOGE("calc is NULL");
        return -1;
    }
    if (!calc->ram) {
        LOGD("calc->ram is NULL");
        return -2;
    }
    if (!data) {
        LOGD("data is NULL");
        return -3;
    }
    if (addr + size > TI83_RAM_SIZE) {
        LOGD("Out-of-bounds write: addr=0x%X, size=%zu (RAM size=%d)",
             addr, size, TI83_RAM_SIZE);
        return -4;
    }

    LOGD("Writing %zu bytes to RAM at 0x%X", size, addr);
    memcpy(&calc->ram[addr], data, size);
    return 0;
}
int tilem_import_var_file_direct(TilemCalc *calc, const char *path) {
    LOGD("tilem_import_var_file_direct");
    LOGD("import: calc=%p path=%s", calc, path);
    if (!calc) { LOGD("calc NULL"); return -1; }
    if (!path) { LOGD("path NULL"); return -2; }

    FILE *fp = fopen(path, "rb");
    if (!fp) { LOGD("open fail: %s", path); return -3; }

    // Läs hela filen
    fseek(fp, 0, SEEK_END);
    long fsz = ftell(fp);
    fseek(fp, 0, SEEK_SET);
    if (fsz < 60) { LOGD("file too small: %ld", fsz); fclose(fp); return -4; }

    uint8_t *buf = (uint8_t*)malloc((size_t)fsz);
    if (!buf) { LOGD("oom %ld", fsz); fclose(fp); return -5; }
    if (fread(buf, 1, (size_t)fsz, fp) != (size_t)fsz) {
        LOGD("read fail"); free(buf); fclose(fp); return -6;
    }
    fclose(fp);

    const uint8_t *file_end = buf + fsz; // <-- Flyttad hit

    // --- TI container ---
    const uint8_t *p = buf;
    const uint8_t sig83p[] = {0x2A,0x2A,0x54,0x49,0x38,0x33,0x46,0x2A,0x1A,0x0A,0x00};
    const uint8_t sig83 [] = {0x2A,0x2A,0x54,0x49,0x38,0x33,0x2A,0x2A,0x1A,0x0A,0x00};
    if (memcmp(p, sig83p, 11) != 0 && memcmp(p, sig83, 11) != 0) {
        LOGE("bad signature: %02X %02X %02X %02X ...", p[0],p[1],p[2],p[3]);
        free(buf); return -7;
    }
    p += 11;

    // Comment (42 bytes)
    const char *comment = (const char*)p;
    p += 42;

    // Total data section length
    if (p + 2 > buf + fsz) { free(buf); return -8; }
    uint16_t data_section_len = rc_rd16le(p); p += 2;
    LOGD("hdr: comment='%.42s' data_section_len=%u", comment, data_section_len);

    // Var entry header
    if (p + 2 > buf + fsz) { free(buf); return -9; }
    uint16_t var_entry_len = rc_rd16le(p);
    LOGD("var_entry_len = %u", var_entry_len);
    p += 2;

    if (p + 1 + 8 + 1 + 1 + 2 > buf + fsz) { free(buf); return -10; }
    uint8_t  var_type = p[0]; p += 1;
    char     var_name[9]; memcpy(var_name, p, 8); var_name[8] = 0; p += 8;
    uint8_t  version  = p[0]; p += 1;
    uint8_t  archived = p[0]; p += 1;
    uint16_t var_data_len = rc_rd16le(p); 
    LOGD("var_data_len = %u", var_data_len);
    p += 2;

    LOGD("var: type=0x%02X name='%s' ver=%u arch=%u entry_len=%u data_len=%u",
         var_type, var_name, version, archived, var_entry_len, var_data_len);

    if (p + var_data_len > buf + fsz) {
        LOGE("payload out of file bounds");
        free(buf); return -11;
    }
    const uint8_t *payload = p;
    p += var_data_len;

    // Global checksum
    if (p + 2 > buf + fsz) { free(buf); return -12; }
    uint16_t file_ck = rc_rd16le(file_end - 2);
    LOGD("file_ck = 0x%04X", file_ck);

    uint32_t sum = 0;
    for (uint16_t i = 0; i < var_data_len; ++i) sum = (sum + payload[i]) & 0xFFFF;
    LOGD("checksum: file=0x%04X calc=0x%04X (%s)",
         file_ck, (uint16_t)sum, (file_ck == (uint16_t)sum) ? "OK" : "MISMATCH");

// --- Skriv endast payload till RAM ---
size_t wr = var_data_len;
if (LOAD_ADDR + wr > RAM_SIZE) {
    LOGE("payload truncated: addr=0x%X len=%zu (RAM=%d)", LOAD_ADDR, wr, RAM_SIZE);
    wr = (LOAD_ADDR < RAM_SIZE) ? (RAM_SIZE - LOAD_ADDR) : 0;
}

// Allokera temporär buffert så vi inte använder p från buf efter free
uint8_t *tmp = malloc(wr);
if (!tmp) {
    LOGE("oom temp buffer");
    free(buf);
    return -13;
}
memcpy(tmp, payload, wr);

int rc = rc_write_ram(calc, LOAD_ADDR, tmp, wr);
LOGD("rc_write_ram -> %d (wrote=%zu)", rc, wr);

free(tmp);
free(buf);
return rc;

}

JNIEXPORT jboolean JNICALL
Java_com_example_tilem_jni_TilemJniBridge_importProgramData(JNIEnv *env, jobject thiz, jstring jpath) {
    const char *path = (*env)->GetStringUTFChars(env, jpath, 0);
    bool ok = false;
    if (globalCalc) {
        ok = import_var_data(globalCalc, path);
    }
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_example_tilem_jni_TilemJniBridge_finalizeProgramImport(JNIEnv *env, jobject thiz) {
    if (!globalCalc) return JNI_FALSE;
    return finalize_program_import(globalCalc) ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT jboolean JNICALL
Java_com_example_tilem_jni_TilemJniBridge_isVatReady(JNIEnv *env, jobject thiz) {
    if (!globalCalc) {
        LOGD("isVatReady: globalCalc is NULL");
        return JNI_FALSE;
    }

    uint8_t low = x3_z80_rdmem(globalCalc, 0x800C);
    uint8_t high = x3_z80_rdmem(globalCalc, 0x800C + 1);
    uint16_t vatPtr = low | (high << 8);

    LOGD("isVatReady: vatPtr = 0x%04X (low=0x%02X high=0x%02X)", vatPtr, low, high);

    return (vatPtr != 0x0000 && vatPtr != 0xFFFF) ? JNI_TRUE : JNI_FALSE;
}