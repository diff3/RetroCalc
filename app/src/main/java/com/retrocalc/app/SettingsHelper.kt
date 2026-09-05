package com.retrocalc.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.retrocalc.app.util.LcdPalette


/**
 * Manages application settings and preferences for the TiCalc emulator.
 *
 * Uses SharedPreferences to persist user choices such as auto-save state.
 */
object SettingsHelper {

    private const val TAG = "RetroCalc SettingsHelper.kt"

    // =========================
    // Constants & Keys
    // =========================

    private const val PREFS_NAME = "tilem_prefs"
    private const val KEY_AUTO_SAVE_STATE = "auto_save_state"

    // =========================
    // Internal state
    // =========================

    /** SharedPreferences instance (must be initialized first) */
    private var prefs: SharedPreferences? = null

    // =========================
    // Initialization
    // =========================

    /**
     * Initialize the SettingsHelper with a context.
     * Required before using [autoSaveState].
     *
     * @param context Application context.
     */
    fun init(context: Context) {
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        Log.d(TAG, "init: SharedPreferences loaded")
    }

    // =========================
    // Auto-save preference (requires init)
    // =========================

    /**
     * True if auto-save is enabled (from cached prefs). Defaults to true.
     * [init] must be called before using this.
     */
    val autoSaveState: Boolean
        get() {
            val value = prefs?.getBoolean(KEY_AUTO_SAVE_STATE, true) ?: true
            Log.d(TAG, "autoSaveState = $value")
            return value
        }

    // =========================
    // Convenience wrappers
    // =========================

    /**
     * Check if a setting is enabled (by key).
     *
     * @param context Application context.
     * @param key     Preference key.
     * @param default Default value if key is unset.
     * @return True if enabled, false otherwise.
     */
    fun isEnabled(context: Context, key: String, default: Boolean = true): Boolean {
        val value = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(key, default)
        Log.d(TAG, "isEnabled: key=$key, value=$value")
        return value
    }

    /**
     * Set a setting's enabled state (by key).
     *
     * @param context Application context.
     * @param key     Preference key.
     * @param value   New value.
     */
    fun setEnabled(context: Context, key: String, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(key, value).apply()
        Log.d(TAG, "setEnabled: key=$key, value=$value")
    }

    // =========================
    // Auto-save access without init
    // =========================

    /**
     * Check auto-save using context (no init required).
     *
     * @param context Application context.
     * @return True if enabled, false otherwise.
     */
    fun isAutoSaveEnabled(context: Context): Boolean {
        val value = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_SAVE_STATE, true)
        Log.d(TAG, "isAutoSaveEnabled = $value")
        return value
    }

    /**
     * Set auto-save preference directly.
     *
     * @param context Application context.
     * @param enabled True to enable, false to disable.
     */
    fun setAutoSaveEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_SAVE_STATE, enabled).apply()
        Log.d(TAG, "setAutoSaveEnabled = $enabled")
    }

    private const val KEY_PALETTE_INDEX = "lcd_palette"

fun getCurrentPalette(context: Context): LcdPalette {
    val index = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getInt(KEY_PALETTE_INDEX, LcdPalette.TI_MONO.ordinal)
    return LcdPalette.fromOrdinal(index)
}

fun setCurrentPalette(context: Context, palette: LcdPalette) {
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit().putInt(KEY_PALETTE_INDEX, palette.ordinal).apply()
    Log.d(TAG, "setCurrentPalette index=${palette.ordinal}")
}

private const val KEY_EMULATION_SPEED_PERCENT = "emulation_speed_percent"

/** 20..200, step 10. Defaults to 100 (the app's calibrated normal pace). */
fun getEmulationSpeedPercent(context: Context): Int {
    return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getInt(KEY_EMULATION_SPEED_PERCENT, 100)
}

fun setEmulationSpeedPercent(context: Context, percent: Int) {
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit().putInt(KEY_EMULATION_SPEED_PERCENT, percent).apply()
    Log.d(TAG, "setEmulationSpeedPercent = $percent")
}
} 
