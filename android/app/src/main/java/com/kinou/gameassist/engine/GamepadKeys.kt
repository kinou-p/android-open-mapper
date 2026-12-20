package com.kinou.gameassist.engine

import android.view.InputDevice
import android.view.KeyEvent
import java.util.concurrent.ConcurrentHashMap

/** Controller button names from Android key events, shared by the engine, the HUD editor and the tester. */
object GamepadKeys {

    /**
     * Buttons 1..12 of a plain HID joystick, as most cheap no-brand USB pads are (issue #54): raw codes
     * BTN_TRIGGER (0x120) onwards, which Android's Generic.kl turns into KEYCODE_BUTTON_1 onwards.
     * Numbered like most PC pads: 1 to 4 are the top, right, bottom and left face buttons.
     */
    val JOYSTICK_BUTTONS = listOf(
        "BUTTON_Y", "BUTTON_B", "BUTTON_A", "BUTTON_X",
        "BUTTON_L1", "BUTTON_R1", "BUTTON_L2", "BUTTON_R2",
        "BUTTON_SELECT", "BUTTON_START", "BUTTON_THUMBL", "BUTTON_THUMBR"
    )

    /** Android key layout (.kl) labels of the keys [keyCodeToButtonName] knows, e.g. "BUTTON_X" or "BUTTON_3". */
    private val LABEL_KEYCODES: Map<String, Int> = mapOf(
        "BUTTON_A" to KeyEvent.KEYCODE_BUTTON_A, "BUTTON_B" to KeyEvent.KEYCODE_BUTTON_B,
        "BUTTON_X" to KeyEvent.KEYCODE_BUTTON_X, "BUTTON_Y" to KeyEvent.KEYCODE_BUTTON_Y,
        "BUTTON_L1" to KeyEvent.KEYCODE_BUTTON_L1, "BUTTON_R1" to KeyEvent.KEYCODE_BUTTON_R1,
        "BUTTON_L2" to KeyEvent.KEYCODE_BUTTON_L2, "BUTTON_R2" to KeyEvent.KEYCODE_BUTTON_R2,
        "BUTTON_THUMBL" to KeyEvent.KEYCODE_BUTTON_THUMBL, "BUTTON_THUMBR" to KeyEvent.KEYCODE_BUTTON_THUMBR,
        "BUTTON_START" to KeyEvent.KEYCODE_BUTTON_START, "BUTTON_SELECT" to KeyEvent.KEYCODE_BUTTON_SELECT,
        "BUTTON_MODE" to KeyEvent.KEYCODE_BUTTON_MODE, "BUTTON_C" to KeyEvent.KEYCODE_BUTTON_C,
        "BUTTON_Z" to KeyEvent.KEYCODE_BUTTON_Z,
        "DPAD_UP" to KeyEvent.KEYCODE_DPAD_UP, "DPAD_DOWN" to KeyEvent.KEYCODE_DPAD_DOWN,
        "DPAD_LEFT" to KeyEvent.KEYCODE_DPAD_LEFT, "DPAD_RIGHT" to KeyEvent.KEYCODE_DPAD_RIGHT
    ) + (1..16).associate { "BUTTON_$it" to KeyEvent.KEYCODE_BUTTON_1 + it - 1 }

    /** The name a key gets in Android key events when its .kl file labels it [label], so the raw reader agrees. */
    fun labelToButtonName(label: String, plainJoystick: Boolean): String? =
        LABEL_KEYCODES[label]?.let { keyCodeToButtonName(it, plainJoystick) }

    fun buttonName(event: KeyEvent): String? = keyCodeToButtonName(event.keyCode, isPlainJoystick(event.device))

    // hasKeys asks the system server, which can be slow: GamepadDetector classifies each pad when it
    // connects, so a press only reads this map. Rewritten on each connection, so a reused id is reclassified.
    private val plainJoysticks = ConcurrentHashMap<Int, Boolean>()

    fun rememberDevice(deviceId: Int, hasButtonA: Boolean) {
        plainJoysticks[deviceId] = !hasButtonA
    }

    /** A pad with no A button: Android reads it through Generic.kl, so its numbered buttons are its face buttons. */
    fun isPlainJoystick(device: InputDevice?): Boolean =
        device != null && plainJoysticks.getOrPut(device.id) { !device.hasKeys(KeyEvent.KEYCODE_BUTTON_A)[0] }

    /** On a [plainJoystick], KEYCODE_BUTTON_1.. are its [JOYSTICK_BUTTONS]; on other pads they are back paddles. */
    fun keyCodeToButtonName(keyCode: Int, plainJoystick: Boolean = false): String? {
        if (plainJoystick && keyCode in KeyEvent.KEYCODE_BUTTON_1..KeyEvent.KEYCODE_BUTTON_16) {
            return JOYSTICK_BUTTONS.getOrNull(keyCode - KeyEvent.KEYCODE_BUTTON_1)
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> "BUTTON_A"
            KeyEvent.KEYCODE_BUTTON_B -> "BUTTON_B"
            KeyEvent.KEYCODE_BUTTON_X -> "BUTTON_X"
            KeyEvent.KEYCODE_BUTTON_Y -> "BUTTON_Y"
            KeyEvent.KEYCODE_BUTTON_L1 -> "BUTTON_L1"
            KeyEvent.KEYCODE_BUTTON_R1 -> "BUTTON_R1"
            KeyEvent.KEYCODE_BUTTON_L2 -> "BUTTON_L2"
            KeyEvent.KEYCODE_BUTTON_R2 -> "BUTTON_R2"
            KeyEvent.KEYCODE_BUTTON_THUMBL -> "BUTTON_THUMBL"
            KeyEvent.KEYCODE_BUTTON_THUMBR -> "BUTTON_THUMBR"
            KeyEvent.KEYCODE_BUTTON_START -> "BUTTON_START"
            KeyEvent.KEYCODE_BUTTON_SELECT -> "BUTTON_SELECT"
            KeyEvent.KEYCODE_BUTTON_MODE -> "BUTTON_MODE"
            KeyEvent.KEYCODE_DPAD_UP -> "DPAD_UP"
            KeyEvent.KEYCODE_DPAD_DOWN -> "DPAD_DOWN"
            KeyEvent.KEYCODE_DPAD_LEFT -> "DPAD_LEFT"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "DPAD_RIGHT"
            KeyEvent.KEYCODE_BUTTON_1, KeyEvent.KEYCODE_BUTTON_5, KeyEvent.KEYCODE_BUTTON_C -> "BUTTON_PADDLE1"
            KeyEvent.KEYCODE_BUTTON_2, KeyEvent.KEYCODE_BUTTON_6, KeyEvent.KEYCODE_BUTTON_Z -> "BUTTON_PADDLE2"
            KeyEvent.KEYCODE_BUTTON_3, KeyEvent.KEYCODE_BUTTON_7 -> "BUTTON_PADDLE3"
            KeyEvent.KEYCODE_BUTTON_4, KeyEvent.KEYCODE_BUTTON_8 -> "BUTTON_PADDLE4"
            else -> null
        }
    }
}
