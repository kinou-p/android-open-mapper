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

    private val titles = listOf(R.string.tab_aim_title, R.string.tab_movement_title, R.string.tab_haptic_title)

    /** The tabs with the line at their bottom edge, below the text, which has the same colour. */
    private fun underlinedTabs(): List<Int> = titles.indices.filter { index ->
        val pixels = rule.onNodeWithText(context.getString(titles[index])).captureToImage().toPixelMap()
        val bottom = pixels.height * 9 / 10 until pixels.height
        listOf(1, 2, 3).all { quarter -> bottom.any { y -> pixels[pixels.width * quarter / 4, y] == NeonCyan } }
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

        titles.forEachIndexed { index, title ->
            for (dir in LayoutDirection.entries) {
                direction = dir
                rule.onNodeWithText(context.getString(title)).performClick()
                assertEquals("tab $index in $dir", listOf(index), underlinedTabs())
            }
        }
    }
}
