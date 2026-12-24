package com.kinou.gameassist.engine

import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Android key events to button names. A plain USB joystick only has numbered buttons (Generic.kl):
 * they must give the same names as the raw reader, or a button assigned in the editor is not the
 * one pressed in game (issue #54).
 */
class GamepadKeysTest {

    private val numbered = (KeyEvent.KEYCODE_BUTTON_1..KeyEvent.KEYCODE_BUTTON_12).toList()

    @Test
    fun aPlainJoystickNumberedButtonsAreItsFaceButtonsShouldersAndSticks() {
        assertEquals(
            listOf(
                "BUTTON_Y", "BUTTON_B", "BUTTON_A", "BUTTON_X", "BUTTON_L1", "BUTTON_R1",
                "BUTTON_L2", "BUTTON_R2", "BUTTON_SELECT", "BUTTON_START", "BUTTON_THUMBL", "BUTTON_THUMBR"
            ),
            numbered.map { GamepadKeys.keyCodeToButtonName(it, plainJoystick = true) }
        )
        assertNull(GamepadKeys.keyCodeToButtonName(KeyEvent.KEYCODE_BUTTON_13, plainJoystick = true))
    }

    @Test
    fun aPlainJoystickNamesMatchTheRawReader() {
        numbered.forEachIndexed { i, keyCode ->
            assertEquals(
                BinaryInputParser.evKeyToButtonName(0x0120 + i, ControllerLayoutType.GENERIC_BLUETOOTH),
                GamepadKeys.keyCodeToButtonName(keyCode, plainJoystick = true)
            )
        }
    }

    @Test
    fun onARealGamepadNumberedButtonsStayBackPaddles() {
        assertEquals("BUTTON_PADDLE1", GamepadKeys.keyCodeToButtonName(KeyEvent.KEYCODE_BUTTON_1))
        assertEquals("BUTTON_PADDLE2", GamepadKeys.keyCodeToButtonName(KeyEvent.KEYCODE_BUTTON_2))
        assertEquals("BUTTON_PADDLE3", GamepadKeys.keyCodeToButtonName(KeyEvent.KEYCODE_BUTTON_3))
        assertEquals("BUTTON_PADDLE4", GamepadKeys.keyCodeToButtonName(KeyEvent.KEYCODE_BUTTON_4))
    }

    @Test
    fun aPlainJoystickRightStickIsXOnRzAndYOnZ() {
        // Same order as the raw reader (PLAIN_JOYSTICK), so the tester and the editor agree with the game (issue #54)
        val axes = mapOf(MotionEvent.AXIS_Z to 0.2f, MotionEvent.AXIS_RZ to 0.9f)

        assertEquals(0.9f to 0.2f, GamepadKeys.rightStick(plainJoystick = true) { axes[it] ?: 0f })
        assertEquals(0.2f to 0.9f, GamepadKeys.rightStick(plainJoystick = false) { axes[it] ?: 0f })
    }

    @Test
    fun aPadWithItsRightStickOnRxRyStillWorks() {
        val axes = mapOf(MotionEvent.AXIS_RX to -0.5f, MotionEvent.AXIS_RY to 0.7f)

        listOf(true, false).forEach { plain ->
            assertEquals(-0.5f to 0.7f, GamepadKeys.rightStick(plain) { axes[it] ?: 0f })
        }
    }

    @Test
    fun namedButtonsAreTheSameOnBothKindsOfPad() {
        listOf(true, false).forEach { plain ->
            assertEquals("BUTTON_A", GamepadKeys.keyCodeToButtonName(KeyEvent.KEYCODE_BUTTON_A, plain))
            assertEquals("DPAD_UP", GamepadKeys.keyCodeToButtonName(KeyEvent.KEYCODE_DPAD_UP, plain))
            assertNull(GamepadKeys.keyCodeToButtonName(KeyEvent.KEYCODE_A, plain))
        }
    }
}
