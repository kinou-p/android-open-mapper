package com.kinou.gameassist.ui.screens

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kinou.gameassist.R
import com.kinou.gameassist.ui.theme.NeonCyan
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProfileTabsTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Which third of the tab row, counted from the left, has the line under it. */
    private fun underlinedThirds(): List<Int> {
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        return (0..2).filter { third ->
            val x = pixels.width * (2 * third + 1) / 6
            (0 until pixels.height).any { y -> pixels[x, y] == NeonCyan && pixels[x - 40, y] == NeonCyan && pixels[x + 40, y] == NeonCyan }
        }
    }

    @Test
    fun theLineIsUnderTheOpenTabInBothDirections() {
        var direction by mutableStateOf(LayoutDirection.Ltr)
        rule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                var selected by remember { mutableIntStateOf(0) }
                ProfileTabs(selected, onSelect = { selected = it })
            }
        }

        listOf(R.string.tab_aim_title, R.string.tab_movement_title, R.string.tab_haptic_title).forEachIndexed { index, title ->
            for (dir in LayoutDirection.entries) {
                direction = dir
                rule.onNodeWithText(context.getString(title)).performClick()
                val expected = if (dir == LayoutDirection.Ltr) index else 2 - index
                assertEquals("tab $index in $dir", listOf(expected), underlinedThirds())
            }
        }
    }
}
