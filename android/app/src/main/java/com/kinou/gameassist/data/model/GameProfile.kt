package com.kinou.gameassist.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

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
