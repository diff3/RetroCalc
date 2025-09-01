#ifndef VAT_UTILS_H
#define VAT_UTILS_H

#include "tilem.h"
#include <stdbool.h>
#include <stdint.h>

bool create_vat_entry(TilemCalc *calc, const char *name, uint16_t progAddr, uint16_t length);

#endif