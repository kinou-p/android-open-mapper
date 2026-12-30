package com.kinou.gameassist.e2e.app

import android.content.res.Configuration
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.core.view.WindowCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kinou.gameassist.MainActivity
import com.kinou.gameassist.R
import com.kinou.gameassist.e2e.waitFor
import com.kinou.gameassist.ui.theme.ThemeManager
import com.kinou.gameassist.ui.theme.ThemeMode
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The app looks like the phone (light or dark) until the user picks a theme on the home screen. */
@RunWith(AndroidJUnit4::class)
class ThemeE2eTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun text(id: Int) = context.getString(id)

    private val phoneWasDark =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    private fun setPhoneDark(dark: Boolean) {
        instrumentation.uiAutomation.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}").close()
    }

    @Before
    fun startWithThePhoneTheme() = ThemeManager.setMode(context, ThemeMode.SYSTEM)

    @After
    fun putThePhoneBack() {
        ThemeManager.setMode(context, ThemeMode.SYSTEM)
        setPhoneDark(phoneWasDark)
    }

    private fun pick(option: Int) {
        rule.onNode(hasContentDescription(text(R.string.theme_title))).performClick()
        rule.onNodeWithText(text(option)).performClick()
    }

    /** How bright the page is at its left edge, from 0 (black) to 1 (white). */
    private fun brightness(): Float {
        val image = rule.onRoot().captureToImage().asAndroidBitmap()
        return android.graphics.Color.valueOf(image.getPixel(2, image.height / 3)).luminance()
    }

    /** What is really drawn: the page's left edge, and the status bar icons, which must contrast with it. */
    private fun waitForScreen(dark: Boolean) = waitFor("the screen to be ${if (dark) "dark" else "light"}") {
        val brightness = brightness()
        var darkIcons = false
        rule.runOnUiThread {
            val window = rule.activity.window
            darkIcons = WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars
        }
        (brightness < 0.1f) == dark && (brightness > 0.8f) == !dark && darkIcons == !dark
    }

    @Test
    fun theAppFollowsThePhoneAndStaysOnTheSameScreen() {
        setPhoneDark(false)
        waitForScreen(dark = false)
        rule.onNodeWithText(text(R.string.nav_community)).performClick()

        setPhoneDark(true)

        waitForScreen(dark = true)
        rule.onNode(hasContentDescription(text(R.string.theme_title))).assertDoesNotExist() // not back on the home screen
    }

    @Test
    fun theHudEditorStaysDarkInTheLightTheme() {
        ThemeManager.setMode(context, ThemeMode.LIGHT)
        rule.onAllNodesWithText(text(R.string.nav_profiles)).onFirst().performClick()
        rule.onAllNodes(hasContentDescription(text(R.string.btn_edit_profile))).onFirst().performClick()
        waitForScreen(dark = false)

        rule.onNodeWithText(text(R.string.btn_visual_editor)).performClick()

        // White labels and neon outlines cannot be seen on a light page
        waitFor("the editor's dark page") { brightness() < 0.1f }
    }

    @Test
    fun aPickedThemeWinsOverThePhoneAndIsRemembered() {
        setPhoneDark(true)
        waitForScreen(dark = true)

        pick(R.string.theme_light)
        waitForScreen(dark = false)

        ThemeManager.init(context) // what the next start of the app reads
        rule.activityRule.scenario.recreate()
        waitForScreen(dark = false)

        pick(R.string.theme_system)
        waitForScreen(dark = true)
    }
}
