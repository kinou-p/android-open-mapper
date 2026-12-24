package com.kinou.gameassist.e2e.input

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kinou.gameassist.MainActivity
import com.kinou.gameassist.R
import com.kinou.gameassist.e2e.input.VirtualGamepad.Companion.BTN_EAST
import com.kinou.gameassist.e2e.input.VirtualGamepad.Companion.BTN_SOUTH
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** The Diagnostic tester shows what a plugged-in controller does, through Android own input events. */
@RunWith(AndroidJUnit4::class)
class GamepadTesterE2eTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private var pad: VirtualGamepad? = null

    private fun plugAndOpenTheTester(model: VirtualGamepad.Model = VirtualGamepad.Model.XBOX): VirtualGamepad {
        val plugged = VirtualGamepad(model).also { pad = it }
        rule.onAllNodesWithText(context.getString(R.string.nav_diagnostic)).onFirst().performClick()
        rule.waitForIdle()
        return plugged
    }

    @After
    fun unplug() {
        pad?.close()
    }

    private fun waitForText(text: String) = rule.waitUntil(10_000) {
        rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun heldButtonsAreShownTogetherThenTheLastOneIsRemembered() {
        val pad = plugAndOpenTheTester()
        pad.press(BTN_SOUTH)
        pad.press(BTN_EAST)
        waitForText("A + B")

        pad.release(BTN_EAST)
        pad.release(BTN_SOUTH)
        waitForText(context.getString(R.string.gamepad_last_input, "A"))
    }

    @Test
    fun bothTriggersAreShown() {
        val pad = plugAndOpenTheTester()
        pad.leftTrigger(true)
        pad.rightTrigger(true)

        waitForText("L2 + R2")
    }

    @Test
    fun aCheapUsbJoystickShowsItsButtonsByName() {
        // Android only gives it numbered buttons (Generic.kl): button 3 is Cross / A, button 2 Circle / B (issue #54)
        val pad = plugAndOpenTheTester(VirtualGamepad.Model.USB_JOYSTICK)

        pad.press(VirtualGamepad.JOYSTICK_BUTTONS[2])
        pad.press(VirtualGamepad.JOYSTICK_BUTTONS[1])

        waitForText("A + B")
    }

    @Test
    fun aSnesStylePadShowsTheNamesOfItsOwnKeyLayout() {
        // Same names as the raw reader gives it in game: buttons 1 and 2 are X and A
        val pad = plugAndOpenTheTester(VirtualGamepad.Model.SNES_USB_JOYSTICK)

        pad.press(VirtualGamepad.JOYSTICK_BUTTONS[0])
        pad.press(VirtualGamepad.JOYSTICK_BUTTONS[1])

        waitForText("X + A")
    }

    @Test
    fun aCheapUsbJoystickRightStickMovesTheRightWay() {
        // Its right stick is X on ABS_RZ and Y on ABS_Z: the tester must show the same as the game (issue #54)
        val pad = plugAndOpenTheTester(VirtualGamepad.Model.USB_JOYSTICK)

        pad.rightStick(1f, 0f)
        waitForStick(R.string.stick_right) { x, y -> x > 0.5f && abs(y) < 0.5f }

        pad.rightStick(0f, 1f)
        waitForStick(R.string.stick_right) { x, y -> abs(x) < 0.5f && y > 0.5f }
    }

    /** Waits until the tester's stick shows a position that [matches]; it reads out as "x, y". */
    private fun waitForStick(title: Int, matches: (Float, Float) -> Boolean) = rule.waitUntil(10_000) {
        rule.onAllNodesWithContentDescription(context.getString(title)).fetchSemanticsNodes().any { node ->
            val (x, y) = node.config.getOrNull(SemanticsProperties.StateDescription)
                ?.split(", ")?.map { it.toFloat() } ?: return@any false
            matches(x, y)
        }
    }
}
