#ifndef VAR_IMPORT_H
#define VAR_IMPORT_H

#include <stdbool.h>
#include <stdint.h>
#include "tilem.h"

#ifdef __cplusplus
extern "C" {
#endif

bool import_var_data(TilemCalc *calc, const char *filename);
bool finalize_import(TilemCalc *calc);
bool write_program_data(TilemCalc *calc, const char *name, const uint8_t *data, uint16_t length);
bool finalize_program_import(TilemCalc *calc);

#ifdef __cplusplus
}
#endif

#endif // VAR_IMPORT_H