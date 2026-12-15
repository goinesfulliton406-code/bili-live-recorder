package com.mumaomeme.bilidanmaku.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate

class UiPreferences(context: Context) {

    enum class ThemeMode(val key: String, val nightMode: Int) {
        SYSTEM("system", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
        LIGHT("light", AppCompatDelegate.MODE_NIGHT_NO),
        DARK("dark", AppCompatDelegate.MODE_NIGHT_YES);

        companion object {
            fun fromKey(key: String?): ThemeMode = entries.firstOrNull { it.key == key } ?: SYSTEM
        }
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getThemeMode(): ThemeMode = ThemeMode.fromKey(prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.key))

    fun setThemeMode(mode: ThemeMode) {
        prefs.edit().putString(KEY_THEME_MODE, mode.key).apply()
        AppCompatDelegate.setDefaultNightMode(mode.nightMode)
    }

    fun applyTheme() {
        AppCompatDelegate.setDefaultNightMode(getThemeMode().nightMode)
    }

    fun isOemStartupConfirmed(): Boolean = prefs.getBoolean(KEY_OEM_STARTUP_CONFIRMED, false)

    fun setOemStartupConfirmed(confirmed: Boolean) {
        prefs.edit().putBoolean(KEY_OEM_STARTUP_CONFIRMED, confirmed).apply()
    }

    companion object {
        private const val PREFS_NAME = "bili_ui_prefs"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_OEM_STARTUP_CONFIRMED = "oem_startup_confirmed"
    }
}
