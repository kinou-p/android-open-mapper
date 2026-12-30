package com.kinou.gameassist.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

object CursorShortcut {
    /** Pressing both of these turns the virtual cursor on and off. */
    val DEFAULT = listOf("BUTTON_THUMBL", "BUTTON_THUMBR")

    /** Buttons offered for the shortcut. */
    val SHORTCUT_BUTTONS = listOf(
        "BUTTON_THUMBL", "BUTTON_THUMBR", "BUTTON_SELECT", "BUTTON_START",
        "BUTTON_L1", "BUTTON_R1", "BUTTON_L2", "BUTTON_R2",
        "BUTTON_A", "BUTTON_B", "BUTTON_X", "BUTTON_Y"
    )

    /** Buttons offered for the cursor's click and exit: never a D-pad, it changes the cursor speed. */
    val CURSOR_BUTTONS = listOf(
        "BUTTON_A", "BUTTON_B", "BUTTON_X", "BUTTON_Y",
        "BUTTON_L1", "BUTTON_R1", "BUTTON_L2", "BUTTON_R2"
    )

    /** The two buttons to hold together, or none (off) unless [shortcut] is two different offered buttons. */
    fun buttons(shortcut: List<String>): Set<String> =
        shortcut.toSet().takeIf { shortcut.size == 2 && it.size == 2 && SHORTCUT_BUTTONS.containsAll(it) } ?: emptySet()

    /** [button] if it is offered for the cursor's click, else A (e.g. an unknown name in an imported file). */
    fun clickButton(button: String) = button.takeIf { it in CURSOR_BUTTONS } ?: "BUTTON_A"

    /** [button] if it is offered for leaving the cursor, else B. */
    fun exitButton(button: String) = button.takeIf { it in CURSOR_BUTTONS } ?: "BUTTON_B"

    /** "BUTTON_B" -> "B", "BUTTON_THUMBL" -> "L3", as printed on the controller. */
    fun label(button: String) = when (button) {
        "BUTTON_THUMBL" -> "L3"
        "BUTTON_THUMBR" -> "R3"
        else -> button.removePrefix("BUTTON_")
    }
}

@Serializable
data class GameSettings(
    @SerialName("polling_rate_hz")
    var pollingRateHz: Int = 120,

    @SerialName("haptic_feedback")
    var hapticFeedback: Boolean = true,

    @SerialName("haptic_device")
    var hapticDevice: Boolean = true,

    @SerialName("haptic_controller")
    var hapticController: Boolean = true,

    @SerialName("haptic_fire")
    var hapticFire: Boolean = true,

    @SerialName("haptic_reload")
    var hapticReload: Boolean = true,

    @SerialName("haptic_intensity")
    var hapticIntensity: Float = 0.8f,

    // Vitesse du curseur virtuel (L3+R3), réglable en jeu avec le D-pad
    @SerialName("cursor_speed")
    var cursorSpeed: Float = 1.0f,

    // The two buttons that turn the virtual cursor on and off (empty = off). Games that use
    // L3 + R3 together (GTA's focus) need another pair, or none: the toolbar keeps the cursor button.
    @SerialName("cursor_shortcut")
    var cursorShortcut: List<String> = CursorShortcut.DEFAULT,

    // In cursor mode: the button that touches the screen, and the one that leaves cursor mode
    @SerialName("cursor_click_button")
    var cursorClickButton: String = "BUTTON_A",

    @SerialName("cursor_exit_button")
    var cursorExitButton: String = "BUTTON_B",

    // MOBA buttons (aim_joystick role): drag range (fraction of the screen height)
    // and right-stick deadzone
    @SerialName("aim_radius")
    var aimRadius: Float = 0.12f,

    @SerialName("aim_deadzone")
    var aimDeadzone: Float = 0.15f,

    // Take the controller exclusively while mapping, so games that partly read it themselves
    // (inverted camera, double inputs) only see the touches. Off: today's behaviour (issue #28).
    @SerialName("exclusive_controller")
    var exclusiveController: Boolean = false,

    // Test version (improvements plan item 7): the controller is taken exclusively and replayed
    // on a virtual DualSense instead of being mapped to touches, for PS Remote Play.
    @SerialName("ps5_controller_mode")
    var ps5ControllerMode: Boolean = false
)

@Serializable
data class GameProfile(
    @SerialName("id")
    var id: String,

    @SerialName("name")
    var name: String,

    @SerialName("package_name")
    var packageName: String = "com.activision.callofduty.shooter",

    @SerialName("description")
    var description: String = "",

    @SerialName("joystick")
    var joystick: JoystickConfig = JoystickConfig(),

    @SerialName("camera")
    var camera: CameraConfig = CameraConfig(),

    @SerialName("buttons")
    var buttons: MutableList<ButtonConfig> = mutableListOf(),

    @SerialName("settings")
    var settings: GameSettings = GameSettings(),

    @SerialName("custom_screenshot_path")
    var customScreenshotPath: String? = null,

    /** Starred in the Profile Manager: listed at the top (#38). */
    @SerialName("favorite")
    var favorite: Boolean = false
)

/**
 * Copie profonde d'un profil (sous-objets et liste de boutons inclus).
 * Évite que le cache, l'UI et l'éditeur HUD ne partagent les mêmes références mutables,
 * ce qui provoquerait des mutations croisées et des rollbacks impossibles.
 */
fun GameProfile.deepCopy(): GameProfile = copy(
    joystick = joystick.copy(),
    camera = camera.copy(),
    buttons = buttons.map { it.copy() }.toMutableList(),
    settings = settings.copy()
)
