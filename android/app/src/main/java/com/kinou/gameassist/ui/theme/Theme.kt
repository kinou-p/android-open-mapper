package com.kinou.gameassist.ui.theme

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/** Follows the phone's theme unless the user picked one ([ThemeManager]). */
@Composable
fun GameAssistTheme(content: @Composable () -> Unit) {
    val mode by ThemeManager.mode.collectAsState()
    val dark = mode.isDark(isSystemInDarkTheme())
    val colors = if (dark) DarkPalette else LightPalette
    palette = colors

    val scheme = if (dark) darkColorScheme() else lightColorScheme()
    SystemBars(dark, colors.background.toArgb())
    MaterialTheme(
        colorScheme = scheme.copy(
            primary = colors.cyan,
            secondary = colors.green,
            tertiary = colors.pink,
            background = colors.background,
            surface = colors.surface,
            surfaceTint = colors.cyan,
            onPrimary = colors.background,
            onSecondary = colors.background,
            onBackground = colors.textPrimary,
            onSurface = colors.textPrimary
        ),
        typography = appTypography(colors),
        content = content
    )
}

/** Status and navigation bars in the app's background color, with icons that can be seen on it. */
@Suppress("DEPRECATION")
@Composable
private fun SystemBars(dark: Boolean, background: Int) {
    val view = LocalView.current
    val window = (view.context as? Activity)?.window ?: return
    SideEffect {
        window.setBackgroundDrawable(ColorDrawable(background))
        window.statusBarColor = background
        window.navigationBarColor = background
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
}
