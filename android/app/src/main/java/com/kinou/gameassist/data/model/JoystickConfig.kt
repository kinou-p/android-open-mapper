package com.kinou.gameassist.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class JoystickConfig(
    @SerialName("enabled")
    var enabled: Boolean = true,

    @SerialName("center_x")
    var centerX: Float = 0.18f,

    @SerialName("center_y")
    var centerY: Float = 0.72f,

    @SerialName("radius")
    var radius: Float = 0.12f,

    @SerialName("deadzone")
    var deadzone: Float = 0.08f,

    @SerialName("outer_deadzone")
    var outerDeadzone: Float = 0.95f,

    @SerialName("sprint_threshold")
    var sprintThreshold: Float = 0.85f,

    @SerialName("raa_keep_alive")
    var raaKeepAlive: Boolean = true,

    @SerialName("jiggle_strafe")
    var jiggleStrafe: Boolean = false,

    @SerialName("jiggle_random_pattern")
    var jiggleRandomPattern: Boolean = false,

    @SerialName("jiggle_humanize")
    var jiggleHumanize: Boolean = false,

    @SerialName("jiggle_randomness")
    var jiggleRandomness: Float = 0.35f,

    @SerialName("jiggle_speed")
    var jiggleSpeed: Float = 1.0f,

    // DRAG (shmups, issue #64): the finger stays down and the stick drags it anywhere on the
    // screen at drag_speed, staying where it is when the stick is let go.
    @SerialName("mode")
    var mode: MovementMode = MovementMode.JOYSTICK,

    @SerialName("drag_speed")
    var dragSpeed: Float = 1.0f
)

@Serializable
enum class MovementMode {
    @SerialName("joystick")
    JOYSTICK,

    @SerialName("drag")
    DRAG
}
