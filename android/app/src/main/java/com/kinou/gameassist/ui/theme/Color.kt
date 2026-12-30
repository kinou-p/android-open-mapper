package com.kinou.gameassist.ui.theme

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color

/** Every color of the app's screens, once for the dark theme and once for the light one. */
internal data class AppPalette(
    val background: Color,
    val surface: Color,
    val card: Color,
    val cardBorder: Color,
    val cyan: Color,
    val green: Color,
    val pink: Color,
    val orange: Color,
    val yellow: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color
)

internal val DarkPalette = AppPalette(
    background = Color(0xFF070A0F),
    surface = Color(0xFF0F141C),
    card = Color(0xFF171E2B),
    cardBorder = Color(0xFF263245),
    cyan = Color(0xFF00F0FF),
    green = Color(0xFF00FF66),
    pink = Color(0xFFFF0055),
    orange = Color(0xFFFF9900),
    yellow = Color(0xFFFFE600),
    textPrimary = Color(0xFFFFFFFF),
    textSecondary = Color(0xFF8A99AD),
    textMuted = Color(0xFF536277)
)

// The accents are darker here: neon colors cannot be read on white
internal val LightPalette = AppPalette(
    background = Color(0xFFF4F7FB),
    surface = Color(0xFFFFFFFF),
    card = Color(0xFFE9EFF6),
    cardBorder = Color(0xFFCBD5E1),
    cyan = Color(0xFF006A7D),
    green = Color(0xFF0A6B35),
    pink = Color(0xFFC2003F),
    orange = Color(0xFF944800),
    yellow = Color(0xFF755700),
    textPrimary = Color(0xFF101722),
    textSecondary = Color(0xFF46546A),
    textMuted = Color(0xFF64748B)
)

/** The palette on screen, set by [GameAssistTheme]. A Compose state: a change redraws everything that uses a color. */
internal var palette by mutableStateOf(DarkPalette)

// The "Dark" and "Neon" names come from when the app only had a dark theme.
// DarkBackground is also the text color on top of a filled accent, in both themes.
val DarkBackground: Color get() = palette.background
val DarkSurface: Color get() = palette.surface
val DarkCard: Color get() = palette.card
val DarkCardBorder: Color get() = palette.cardBorder

val NeonCyan: Color get() = palette.cyan
val NeonGreen: Color get() = palette.green
val NeonPink: Color get() = palette.pink
val NeonOrange: Color get() = palette.orange
val NeonYellow: Color get() = palette.yellow

val TextPrimary: Color get() = palette.textPrimary
val TextSecondary: Color get() = palette.textSecondary
val TextMuted: Color get() = palette.textMuted
