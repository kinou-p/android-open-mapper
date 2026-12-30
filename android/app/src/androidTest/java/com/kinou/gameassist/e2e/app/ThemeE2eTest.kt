package com.kinou.gameassist.e2e.app

import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kinou.gameassist.MainActivity
import com.kinou.gameassist.R
import com.kinou.gameassist.e2e.waitFor
import com.kinou.gameassist.ui.theme.ThemeManager
import com.kinou.gameassist.ui.theme.ThemeMode
import org.junit.After
import org.junit.Assert.assertTrue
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

    private fun shell(cmd: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(cmd)).use { it.readBytes().decodeToString() }

    /** The phone's own setting ("Night mode: no"), not what the app shows. */
    private val phoneNightMode = shell("cmd uimode night").substringAfter(":").trim()

    private fun setPhoneDark(dark: Boolean) {
        shell("cmd uimode night ${if (dark) "yes" else "no"}")
    }

    @Before
    fun startWithThePhoneTheme() = ThemeManager.setMode(context, ThemeMode.SYSTEM)

    @After
    fun putThePhoneBack() {
        ThemeManager.setMode(context, ThemeMode.SYSTEM)
        shell("cmd uimode night $phoneNightMode")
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
        // The screen's title and its button in the bottom bar have the same text
        rule.onAllNodesWithText(text(R.string.community_title)).assertCountEquals(2)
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
        waitFor("the phone's bars to be hidden") { !barsVisible() }

        Espresso.pressBack()
        waitFor("the phone's bars to come back") { barsVisible() }
    }

    private fun barsVisible(): Boolean {
        val insets = ViewCompat.getRootWindowInsets(rule.activity.window.decorView)
        return insets?.isVisible(WindowInsetsCompat.Type.statusBars()) == true
    }

    @Test
    fun theShareReportButtonHasLightTextOnItsDarkColor() {
        ThemeManager.setMode(context, ThemeMode.LIGHT)
        waitForScreen(dark = false)
        rule.onNodeWithText(text(R.string.bug_report_title)).performScrollTo().performClick()

        val pixels = rule.onNodeWithText(text(R.string.bug_report_share)).captureToImage().toPixelMap()
        val luminances = (0 until pixels.width).flatMap { x -> (0 until pixels.height).map { y -> pixels[x, y].luminance() } }
        assertTrue("light text", luminances.max() > 0.8f)
        assertTrue("no black text", luminances.min() > 0.05f)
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

        ThemeManager.init(context)
        rule.activityRule.scenario.recreate()
        waitForScreen(dark = true)
    }
}
