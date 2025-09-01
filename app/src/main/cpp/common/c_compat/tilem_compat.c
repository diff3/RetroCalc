#include "tilem_compat.h"
#include "tilem.h"  // ger oss definitionen av TilemCalco

void tilem_press_key(TilemCalc* calc, int key) {
    tilem_keypad_press_key(calc, key);
}

void tilem_release_key(TilemCalc* calc, int key) {
    tilem_keypad_release_key(calc, key);
}

int tilem_calc_load_rom(TilemCalc* calc, const char* path) {
    if (!calc || !path) return 0;

    FILE* f = fopen(path, "rb");
    if (!f) return 0;

    size_t read = fread(calc->mem, 1, calc->hw.romsize, f);
    fclose(f);
    return read == calc->hw.romsize ? 1 : 0;
}