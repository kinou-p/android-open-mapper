package com.kinou.gameassist.ui.theme

import android.app.UiModeManager
import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode {
    /** Same as the phone: the default. */
    SYSTEM,
    LIGHT,
    DARK;

    fun isDark(systemIsDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemIsDark
        LIGHT -> false
        DARK -> true
    }

    companion object {
        /** [SYSTEM] when nothing (or something unknown) was saved. */
        fun fromSaved(name: String?): ThemeMode = entries.firstOrNull { it.name == name } ?: SYSTEM
    }
}

/** The theme picked on the home screen. */
object ThemeManager {
    private const val PREFS_NAME = "openmapper_prefs"
    private const val KEY_THEME = "selected_theme"

    private val _mode = MutableStateFlow(ThemeMode.SYSTEM)
    val mode: StateFlow<ThemeMode> = _mode.asStateFlow()

    fun init(context: Context) {
        val saved = ThemeMode.fromSaved(prefs(context).getString(KEY_THEME, null))
        _mode.value = saved
        // Again at every start: a backup restored on a new phone brings the choice but not Android's copy of it
        if (saved != ThemeMode.SYSTEM) applyToLaunchScreen(context, saved)
    }

    fun setMode(context: Context, mode: ThemeMode) {
        prefs(context).edit().putString(KEY_THEME, mode.name).apply()
        _mode.value = mode
        applyToLaunchScreen(context, mode)
    }

    /** Android 12+ draws the launch screen before the app runs: tell it which theme to use. */
    private fun applyToLaunchScreen(context: Context, mode: ThemeMode) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        context.getSystemService(UiModeManager::class.java).setApplicationNightMode(
            when (mode) {
                ThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
                ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
                ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
            }
        )
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
