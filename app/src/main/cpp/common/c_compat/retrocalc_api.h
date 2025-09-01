#pragma once
#include <stddef.h>   // for size_t
#include <stdio.h>    // for FILE (tilem.h använder FILE*)
extern TilemCalc *globalCalc;
#ifdef __cplusplus
extern "C" {
#endif

typedef struct _TilemCalc TilemCalc;  // Forward-deklaration från tilem.h

/**
 * Write a block of data into calculator RAM.
 * @param calc Pointer to an initialized TilemCalc instance.
 * @param addr RAM address to start writing at.
 * @param data Pointer to source data.
 * @param size Number of bytes to write.
 * @return 0 on success, negative on error.
 */
int rc_write_ram(TilemCalc *calc, unsigned int addr, const void *data, size_t size);

/**
 * Import a TI variable file directly into RAM.
 * This function reads the file and writes its contents to the correct RAM address.
 * @param calc Pointer to an initialized TilemCalc instance.
 * @param path Path to the variable file (.8xp, .83p, etc.).
 * @return 0 on success, negative on error.
 */
int tilem_import_var_file_direct(TilemCalc *calc, const char *path);

#ifdef __cplusplus
}
#endif

