package com.retrocalc.app

import android.util.Log
import com.retrocalc.app.jni.TilemJniBridge
import com.retrocalc.app.TilemKeycodes

/**
 * Owns HOW RetroCalc generates key presses for 2nd / ALPHA / ALPHA-LOCK.
 *
 * This is the input state machine and is intentionally left untouched while the
 * new read-only TI-OS modifier flag (see
 * [com.retrocalc.app.util.ModifierIndicator]) is introduced for the *visual*
 * keyboard only. Do not fold RAM reads back in here.
 *
 * NOTE: the old RAM-prospecting helpers that used to live here (dumpFlag*,
 * pollFlagByte, Flag12Interpreter, snapshots at 0x8445 / 0x89FC, ...) were
 * exploratory only, never wired into production, and are removed. The verified
 * flag is 0x8A02 & 0xF8 on OS 2.55MP - read it via
 * TilemJniBridge.readTiModifierState(), not from here.
 */
object ModeManager {
    private const val TAG = "RetroCalc ModeManager"

    var currentMode: CalculatorMode = CalculatorMode.Normal
        private set

    fun reset() {
        Log.d(TAG, "reset: Returning to NORMAL")
        currentMode = CalculatorMode.Normal
    }

    fun handleModifierPress(modifier: CalculatorMode, onUiUpdate: (() -> Unit)? = null) {
        Log.d(TAG, "handleModifierPress: incoming=$modifier, current=$currentMode")

        currentMode = when (modifier) {
            is CalculatorMode.Second -> {
                // sendKey() holds the key ~30 ms so the TI-OS keyscan registers it.
                TilemJniBridge.sendKey(TilemKeycodes.TILEM_KEY_2ND)

                when (currentMode) {
                    is CalculatorMode.Second -> CalculatorMode.Normal
                    is CalculatorMode.AlphaLocked -> CalculatorMode.TempSecond(CalculatorMode.AlphaLocked)
                    else -> CalculatorMode.Second
                }
            }

            is CalculatorMode.Alpha -> {
                TilemJniBridge.sendKey(TilemKeycodes.TILEM_KEY_ALPHA)

                when (currentMode) {
                    is CalculatorMode.Second -> CalculatorMode.AlphaLocked
                    is CalculatorMode.Alpha -> CalculatorMode.Normal
                    is CalculatorMode.AlphaLocked -> CalculatorMode.Normal
                    else -> CalculatorMode.Alpha
                }
            }

            else -> CalculatorMode.Normal
        }

        // currentMode is the single source of truth for the visual keyboard; the
        // callback repaints labels immediately. No RAM read, no frame wait.
        onUiUpdate?.invoke()
    }

    fun handleNormalKeyPress(keyCode: Int, onUiUpdate: (() -> Unit)? = null) {
        Log.d(TAG, "handleNormalKeyPress: currentMode=$currentMode, key=$keyCode")

        // sendKey/pressKey hold the key ~30 ms natively so the TI-OS keyscan sees
        // it. The visual keyboard state is derived only from currentMode below.
        TilemJniBridge.pressKey(keyCode)

        currentMode = when (val mode = currentMode) {
            is CalculatorMode.Second,
            is CalculatorMode.Alpha -> CalculatorMode.Normal
            // ALPHA_LOCK + 2nd is a one-shot: this key consumes the temporary 2nd
            // (TI-OS itself applies the 2nd-shifted meaning to it, same as real
            // hardware), then the keyboard must return to ALPHA_LOCK - not Normal.
            is CalculatorMode.TempSecond -> mode.returnTo
            else -> currentMode
        }

        onUiUpdate?.invoke()
    }

    fun isAlphaActive(): Boolean =
        currentMode is CalculatorMode.Alpha || currentMode is CalculatorMode.AlphaLocked

    fun isSecondActive(): Boolean =
        currentMode is CalculatorMode.Second

    fun getActiveModifier(): CalculatorMode? = when (currentMode) {
        is CalculatorMode.Second, is CalculatorMode.TempSecond -> CalculatorMode.Second
        is CalculatorMode.Alpha, is CalculatorMode.AlphaLocked -> CalculatorMode.Alpha
        else -> null
    }
}
