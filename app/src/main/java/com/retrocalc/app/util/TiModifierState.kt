package com.retrocalc.app.util

import android.util.Log
import com.retrocalc.app.CalculatorMode
import com.retrocalc.app.ModeManager
import com.retrocalc.app.jni.TilemJniBridge

/**
 * The keyboard modifier state as reported by TI-OS itself (RAM 0x8A02 & 0xF8 on
 * TI84Psev2_55mp.rom / OS 2.55MP, model 'n'). See the native
 * `readTiModifierState()` and memory `ti-os-modifier-flag`.
 */
enum class TiModifierState {
    NORMAL,
    SECOND,
    ALPHA,
    ALPHA_LOCK,
    ALPHA_LOCK_SECOND,
    UNKNOWN;

    companion object {
        fun fromOrdinal(o: Int): TiModifierState =
            entries.getOrNull(o) ?: UNKNOWN
    }
}

/**
 * The single resolver the on-screen keyboard asks for its 2nd / ALPHA /
 * ALPHA-LOCK indication.
 *
 * On the verified reference ROM the source is always TI-OS's own RAM flag - it
 * tracks OS-driven changes RetroCalc never initiated (CATALOG auto alpha-lock,
 * a 2nd consumed by a menu, error dialogs). Outside that ROM the native read
 * returns UNKNOWN and the indicator falls back to [ModeManager]'s state so the
 * keyboard still shows something sane.
 *
 * Read-only: it never writes RAM. How key presses are *generated* still belongs
 * entirely to [ModeManager] (unchanged).
 */
object ModifierIndicator {
    private const val TAG = "RetroCalc ModifierIndicator"

    /** Effective display state after source selection (never UNKNOWN). */
    @Volatile var effective: TiModifierState = TiModifierState.NORMAL
        private set

    /** Last raw state read from TI-OS (UNKNOWN outside the verified ROM). */
    @Volatile var lastTiOs: TiModifierState = TiModifierState.UNKNOWN
        private set

    private fun usingTiOs(): Boolean = lastTiOs != TiModifierState.UNKNOWN

    /**
     * Re-read the TI-OS flag and recompute [effective]. Returns true if
     * [effective] changed. Cheap: one JNI int read.
     */
    fun refresh(): Boolean {
        val packed = try {
            TilemJniBridge.readTiModifierState()
        } catch (t: Throwable) {
            Log.e(TAG, "readTiModifierState threw", t)
            TiModifierState.UNKNOWN.ordinal
        }
        lastTiOs = TiModifierState.fromOrdinal(packed and 0xFF)

        val resolved = if (usingTiOs()) lastTiOs else fromModeManager()
        val changed = resolved != effective
        effective = resolved
        return changed
    }

    /** Effective modifier state; TI-OS when available, else ModeManager. */
    fun effectiveState(): TiModifierState =
        if (usingTiOs()) lastTiOs else fromModeManager()

    /** 2nd pending? (drives btn2nd highlight) */
    fun isSecondPending(): Boolean =
        if (usingTiOs()) lastTiOs == TiModifierState.SECOND || lastTiOs == TiModifierState.ALPHA_LOCK_SECOND
        else ModeManager.isSecondActive()

    /** ALPHA active? (drives btnAlpha highlight) */
    fun isAlphaActive(): Boolean =
        if (usingTiOs()) lastTiOs == TiModifierState.ALPHA || lastTiOs == TiModifierState.ALPHA_LOCK ||
            lastTiOs == TiModifierState.ALPHA_LOCK_SECOND
        else ModeManager.isAlphaActive()

    /**
     * Which label set the key buttons should show. A pending 2nd (incl. the
     * one-shot inside ALPHA-LOCK) shows the 2nd labels; a plain ALPHA /
     * ALPHA-LOCK shows the letter labels.
     */
    fun activeLabelModifier(): CalculatorMode? =
        if (usingTiOs()) when (lastTiOs) {
            TiModifierState.SECOND, TiModifierState.ALPHA_LOCK_SECOND -> CalculatorMode.Second
            TiModifierState.ALPHA, TiModifierState.ALPHA_LOCK -> CalculatorMode.Alpha
            else -> null
        }
        else ModeManager.getActiveModifier()

    /** Read-only projection of ModeManager.currentMode - no state change. */
    private fun fromModeManager(): TiModifierState = when (ModeManager.currentMode) {
        is CalculatorMode.Normal      -> TiModifierState.NORMAL
        is CalculatorMode.Second      -> TiModifierState.SECOND
        is CalculatorMode.Alpha       -> TiModifierState.ALPHA
        is CalculatorMode.AlphaLocked -> TiModifierState.ALPHA_LOCK
        is CalculatorMode.TempSecond  -> TiModifierState.ALPHA_LOCK_SECOND
    }
}
