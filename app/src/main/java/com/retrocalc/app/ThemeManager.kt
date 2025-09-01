package com.retrocalc.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Log

/**
 * ThemeManager handles saving, loading, and applying the UI theme
 * for the TiCalc emulator.
 *
 * Stores the currently selected theme in SharedPreferences and
 * maps theme names to actual style resources.
 */
object ThemeManager {

    private const val TAG = "RetroCalc ThemeManager.kt"

    /** Name of the SharedPreferences file for theme settings. */
    private const val PREF_NAME = "tilem_prefs"

    /** Key used to store the current theme in preferences. */
    private const val THEME_KEY = "current_theme"

    /**
     * Retrieve the name of the currently active theme.
     *
     * @param context The application context.
     * @return The current theme name (e.g., `"classic"`, `"simple"`).
     *         Defaults to `"classic"` if not set.
     */
    fun getCurrentTheme(context: Context): String {
        val theme = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(THEME_KEY, "classic") ?: "classic"
        Log.d(TAG, "getCurrentTheme: Selected theme: $theme")
        return theme
    }

    /**
     * Set the current theme name.
     *
     * @param context The application context.
     * @param theme   The name of the theme to store (e.g., `"classic"`, `"simple"`).
     */
    fun setCurrentTheme(context: Context, theme: String) {
        Log.d(TAG, "setCurrentTheme: New theme set: $theme")
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(THEME_KEY, theme)
            .apply()
    }

    /**
     * Get the style resource ID for the currently active theme.
     *
     * @param context The application context.
     * @return The style resource ID corresponding to the active theme.
     *         Defaults to ClassicTheme if the theme name is unknown.
     */
    fun getStyleForTheme(context: Context): Int {
        val themeName = getCurrentTheme(context)
        val styleId = when (themeName) {
            "simple" -> R.style.SimpleTheme
            else -> R.style.ClassicTheme
        }
        Log.d(TAG, "getStyleForTheme: Theme $themeName → Style ID: $styleId")
        return styleId
    }
}
