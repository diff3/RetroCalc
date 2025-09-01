package com.retrocalc.app
import android.view.KeyEvent

/**
 * @object TilemKeycodes
 * @brief Defines constant key codes for the TiCalc emulator's keypad.
 *
 * These constants map calculator key positions to integer values
 * recognized by the native emulator core. They are used when sending
 * key press/release events via JNI.
 *
 * Example:
 * @code
 * pressKey(TilemKeycodes.TILEM_KEY_ON)
 * @endcode
 */
object TilemKeycodes {
    const val TILEM_KEY_DOWN     = 0x01
    const val TILEM_KEY_LEFT     = 0x02
    const val TILEM_KEY_RIGHT    = 0x03
    const val TILEM_KEY_UP       = 0x04
    const val TILEM_KEY_ENTER    = 0x09
    const val TILEM_KEY_ADD      = 0x0A
    const val TILEM_KEY_SUB      = 0x0B
    const val TILEM_KEY_MUL      = 0x0C
    const val TILEM_KEY_DIV      = 0x0D
    const val TILEM_KEY_POWER    = 0x0E
    const val TILEM_KEY_CLEAR    = 0x0F
    const val TILEM_KEY_CHS      = 0x11
    const val TILEM_KEY_3        = 0x12
    const val TILEM_KEY_6        = 0x13
    const val TILEM_KEY_9        = 0x14
    const val TILEM_KEY_RPAREN   = 0x15
    const val TILEM_KEY_TAN      = 0x16
    const val TILEM_KEY_VARS     = 0x17
    const val TILEM_KEY_DECPNT   = 0x19
    const val TILEM_KEY_2        = 0x1A
    const val TILEM_KEY_5        = 0x1B
    const val TILEM_KEY_8        = 0x1C
    const val TILEM_KEY_LPAREN   = 0x1D
    const val TILEM_KEY_COS      = 0x1E
    const val TILEM_KEY_PRGM     = 0x1F
    const val TILEM_KEY_STAT     = 0x20
    const val TILEM_KEY_0        = 0x21
    const val TILEM_KEY_1        = 0x22
    const val TILEM_KEY_4        = 0x23
    const val TILEM_KEY_7        = 0x24
    const val TILEM_KEY_COMMA    = 0x25
    const val TILEM_KEY_SIN      = 0x26
    const val TILEM_KEY_MATRIX   = 0x27
    const val TILEM_KEY_GRAPHVAR = 0x28
    const val TILEM_KEY_ON       = 0x29
    const val TILEM_KEY_STORE    = 0x2A
    const val TILEM_KEY_LN       = 0x2B
    const val TILEM_KEY_LOG      = 0x2C
    const val TILEM_KEY_SQUARE   = 0x2D
    const val TILEM_KEY_RECIP    = 0x2E
    const val TILEM_KEY_MATH     = 0x2F
    const val TILEM_KEY_ALPHA    = 0x30
    const val TILEM_KEY_GRAPH    = 0x31
    const val TILEM_KEY_TRACE    = 0x32
    const val TILEM_KEY_ZOOM     = 0x33
    const val TILEM_KEY_WINDOW   = 0x34
    const val TILEM_KEY_YEQU     = 0x35
    const val TILEM_KEY_2ND      = 0x36
    const val TILEM_KEY_MODE     = 0x37
    const val TILEM_KEY_DEL      = 0x38
}
