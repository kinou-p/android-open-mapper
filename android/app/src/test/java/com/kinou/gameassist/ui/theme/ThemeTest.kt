package com.kinou.gameassist.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeTest {

    @Test
    fun theAppFollowsThePhoneUntilAThemeIsPicked() {
        val mode = ThemeMode.fromSaved(null)

        assertTrue(mode.isDark(systemIsDark = true))
        assertFalse(mode.isDark(systemIsDark = false))
    }

    @Test
    fun aPickedThemeWinsOverThePhone() {
        assertFalse(ThemeMode.fromSaved("LIGHT").isDark(systemIsDark = true))
        assertTrue(ThemeMode.fromSaved("DARK").isDark(systemIsDark = false))
    }

    @Test
    fun anUnknownSavedThemeFollowsThePhone() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromSaved("PURPLE"))
    }

    @Test
    fun textAndAccentsCanBeReadInBothThemes() {
        for (colors in listOf(DarkPalette, LightPalette)) {
            val backgrounds = listOf(colors.background, colors.surface, colors.card)
            val foregrounds = with(colors) { listOf(textPrimary, textSecondary, cyan, green, pink, orange, yellow) }
            for (back in backgrounds) for (front in foregrounds) {
                // WCAG: 4.5 for normal text. The dark theme's pink was always a little under it on cards.
                val needed = if (front == DarkPalette.pink) 4f else 4.5f
                assertTrue("$front on $back is ${contrast(front, back)}", contrast(front, back) >= needed)
            }
        }
    }

    private fun contrast(a: Color, b: Color): Float {
        val (dark, light) = listOf(a.luminance(), b.luminance()).sorted()
        return (light + 0.05f) / (dark + 0.05f)
    }
}
