package com.kinou.gameassist.engine

import com.kinou.gameassist.data.model.JoystickConfig
import com.kinou.gameassist.data.model.MovementMode
import com.kinou.gameassist.injector.ShizukuTouchInjector
import kotlin.random.Random
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class MovementProcessor(
    private val injector: ShizukuTouchInjector,
    @Volatile var config: JoystickConfig = JoystickConfig()
) {
    companion object {
        const val POINTER_JOYSTICK = 0
        const val BASE_HALF_CYCLE_MS = 180L
        const val BASE_AMPLITUDE_X = 0.75f

        /** Drag mode at speed 1 with the stick fully tilted: about one screen width in 1.5 s. */
        const val DRAG_PX_PER_SEC = 1600f
        const val DRAG_SPEED_MIN = 0.25f
        const val DRAG_SPEED_MAX = 4f
        const val DRAG_SPEED_STEP = 0.25f
        private const val MAX_DRAG_STEP_S = 0.05f
    }

    /** Engine time, replaced by the unit tests. */
    internal var clock: () -> Long = System::nanoTime

    @Volatile private var isActive = false
    // Drag mode: where the finger is (-1 = not placed yet), and when it last moved
    private var dragX = -1f
    private var dragY = -1f
    private var lastDragNanos = 0L
    // False while the held finger was put down by joystick mode: drag mode then goes on from there
    private var dragOwnsTouch = false
    // Once the controller is lost, drag mode waits for the stick before putting a finger down
    private var waitForInput = false
    @Volatile private var ditherPhase = 0f

    // Organic humanization state
    @Volatile private var isJigglingActive = false
    @Volatile private var currentDirection = 1 // 1 = Right, -1 = Left
    @Volatile private var lastFinishedDirection = -1 // Memory of last direction completed across bursts
    @Volatile private var halfCycleStartTime = 0L
    @Volatile private var currentHalfCycleDuration = BASE_HALF_CYCLE_MS
    @Volatile private var currentTargetAmplitudeX = BASE_AMPLITUDE_X
    @Volatile private var currentTargetDriftY = 0f
    @Volatile private var startAmplitudeX = 0f
    @Volatile private var startDriftY = 0f
    private val random = Random

    fun process(
        lx: Float,
        ly: Float,
        isAimingOrCameraActive: Boolean = false,
        isFiring: Boolean = false
    ) {
        // Snapshot local immuable de la config pour toute la frame :
        // évite de mixer plusieurs snapshots si setProfile() échange la référence.
        val cfg = config
        if (!cfg.enabled) {
            if (isActive) release()
            return
        }
        if (cfg.mode == MovementMode.DRAG) {
            // Locked like release(): a reset on another thread can't slip between touchDown and isActive
            synchronized(this) { processDrag(lx, ly, cfg) }
            return
        }

        val screenW = injector.screenWidth
        val screenH = injector.screenHeight

        val centerX = cfg.centerX * screenW
        val centerY = cfg.centerY * screenH
        val radiusPx = cfg.radius * screenH

        val innerDeadzone = cfg.deadzone
        val outerDeadzone = cfg.outerDeadzone.coerceIn(innerDeadzone + 0.05f, 1.0f)

        // 1. Calculate Jiggle Strafe modifier if enabled and firing
        val isJiggling = cfg.jiggleStrafe && isFiring
        var effectiveLx = lx
        var effectiveLy = ly

        if (isJiggling) {
            val now = System.currentTimeMillis()
            val speedFactor = cfg.jiggleSpeed.coerceIn(0.5f, 2.0f)
            val baseDuration = (BASE_HALF_CYCLE_MS / speedFactor).toLong()

            if (!isJigglingActive) {
                // Initialize a new jiggle burst
                isJigglingActive = true
                halfCycleStartTime = now
                currentDirection = if (cfg.jiggleRandomPattern) {
                    if (random.nextBoolean()) 1 else -1
                } else {
                    // Strict 1:1 alternating mode: alternate from the last finished direction
                    if (lastFinishedDirection == 1) -1 else 1
                }
                startAmplitudeX = 0f
                startDriftY = 0f
                computeNextHalfCycle(baseDuration, cfg)
            }

            var elapsed = now - halfCycleStartTime
            if (elapsed >= currentHalfCycleDuration) {
                // Step transition to the next side
                halfCycleStartTime = now
                startAmplitudeX = currentTargetAmplitudeX
                startDriftY = currentTargetDriftY
                lastFinishedDirection = currentDirection

                if (cfg.jiggleRandomPattern) {
                    // Random pattern / feint / multiple strafes on the same side
                    val doFeint = random.nextFloat() < 0.25f
                    currentDirection = if (doFeint) currentDirection else -currentDirection
                } else {
                    // Strict 1:1 alternating mode: strictly alternate 1 side then the other
                    currentDirection = -currentDirection
                }

                computeNextHalfCycle(baseDuration, cfg)
                elapsed = 0L
            }

            // Smooth cosine interpolation between previous point and target point
            val progress = (elapsed.toFloat() / currentHalfCycleDuration.toFloat()).coerceIn(0f, 1f)
            val smoothT = 0.5f * (1f - cos(progress * Math.PI.toFloat()))

            val jiggleAmountX = startAmplitudeX + (currentTargetAmplitudeX - startAmplitudeX) * smoothT
            val jiggleAmountY = startDriftY + (currentTargetDriftY - startDriftY) * smoothT

            if (hypot(lx, ly) <= innerDeadzone) {
                // Standing still: pure lateral strafe oscillation + subtle human Y-drift
                effectiveLx = jiggleAmountX
                effectiveLy = jiggleAmountY
            } else {
                // Moving: blend manual stick input with humanized lateral oscillation
                effectiveLx = (lx + jiggleAmountX * 0.50f).coerceIn(-1f, 1f)
                effectiveLy = (ly + jiggleAmountY * 0.50f).coerceIn(-1f, 1f)
            }
        } else {
            if (isJigglingActive) {
                isJigglingActive = false
                lastFinishedDirection = currentDirection
                startAmplitudeX = 0f
                startDriftY = 0f
            }
        }

        val mag = hypot(effectiveLx, effectiveLy)

        if (mag > innerDeadzone) {
            ditherPhase = 0f
            val normalizedMag = ((mag - innerDeadzone) / (outerDeadzone - innerDeadzone)).coerceIn(0f, 1f)
            val dirX = effectiveLx / mag
            val dirY = effectiveLy / mag

            // Sprint acceleration factor
            val sprintFactor = if (mag >= cfg.sprintThreshold) 1.25f else 1.0f
            val currentRadius = radiusPx * normalizedMag * sprintFactor

            val targetX = centerX + (dirX * currentRadius)
            val targetY = centerY + (dirY * currentRadius)

            joystickMove(centerX, centerY, targetX, targetY)
        } else if (cfg.raaKeepAlive && isAimingOrCameraActive) {
            // Rotational Aim Assist (RAA) Keep-Alive:
            // Injects sub-pixel micro-strafe oscillations (3.5% radius) to maintain active in-game tracking bubble
            ditherPhase += 0.40f
            val ditherOffset = sin(ditherPhase.toDouble()).toFloat() * (radiusPx * 0.035f)
            val targetX = centerX + ditherOffset
            val targetY = centerY

            joystickMove(centerX, centerY, targetX, targetY)
        } else {
            if (isActive) {
                release()
            }
        }
    }

    private fun joystickMove(centerX: Float, centerY: Float, targetX: Float, targetY: Float) {
        if (!isActive) {
            injector.touchDown(POINTER_JOYSTICK, centerX, centerY)
            isActive = true
        }
        injector.touchMove(POINTER_JOYSTICK, targetX, targetY)
        // If the profile switches to drag mode now, the drag goes on from here
        dragX = targetX
        dragY = targetY
        dragOwnsTouch = false
    }

    /**
     * Drag mode (issue #64): one finger stays down, first on the joystick centre, and the stick
     * moves it across the whole screen at a speed set by its tilt and [JoystickConfig.dragSpeed].
     * Letting go of the stick leaves the finger where it is.
     */
    private fun processDrag(lx: Float, ly: Float, cfg: JoystickConfig) {
        val now = clock()
        val screenW = injector.screenWidth
        val screenH = injector.screenHeight
        val mag = hypot(lx, ly)
        val deadzone = cfg.deadzone
        // The finger is gone (its touchDown failed or a reset cancelled it): put it down again
        if (isActive && !injector.isPointerDown(POINTER_JOYSTICK)) isActive = false
        if (!isActive) {
            if (waitForInput) {
                if (mag <= deadzone) return
                waitForInput = false
            }
            if (dragX < 0f) {
                dragX = cfg.centerX * screenW
                dragY = cfg.centerY * screenH
            }
            injector.touchDown(POINTER_JOYSTICK, dragX, dragY)
            isActive = injector.isPointerDown(POINTER_JOYSTICK)
            dragOwnsTouch = true
            lastDragNanos = now
            return
        }
        if (!dragOwnsTouch) {
            // Switched from joystick mode with its finger down: dragX/dragY hold where it is
            dragOwnsTouch = true
            lastDragNanos = now
        }
        // A long pause (engine stalled) must not throw the finger across the screen
        val dt = ((now - lastDragNanos) / 1_000_000_000f).coerceIn(0f, MAX_DRAG_STEP_S)
        lastDragNanos = now

        if (mag <= deadzone) return
        val outer = cfg.outerDeadzone.coerceIn(deadzone + 0.05f, 1.0f)
        val tilt = ((mag - deadzone) / (outer - deadzone)).coerceIn(0f, 1f)
        val step = DRAG_PX_PER_SEC * cfg.dragSpeed.coerceIn(DRAG_SPEED_MIN, DRAG_SPEED_MAX) * tilt * dt
        dragX = (dragX + lx / mag * step).coerceIn(0f, screenW - 1f)
        dragY = (dragY + ly / mag * step).coerceIn(0f, screenH - 1f)
        injector.touchMove(POINTER_JOYSTICK, dragX, dragY)
    }

    private fun computeNextHalfCycle(baseDuration: Long, cfg: JoystickConfig) {
        if (cfg.jiggleHumanize) {
            val rand = cfg.jiggleRandomness.coerceIn(0f, 1f)
            // Duration jitter: +/- 40% of randomness (e.g. at 0.35 randomness -> +/- 14% timing jitter)
            val durationNoise = (random.nextFloat() * 2f - 1f) * (0.40f * rand)
            currentHalfCycleDuration = (baseDuration * (1.0f + durationNoise)).toLong().coerceIn(60L, 450L)

            // Amplitude variance: +/- 25% of randomness
            val ampNoise = (random.nextFloat() * 2f - 1f) * (0.25f * rand)
            val amplitude = (BASE_AMPLITUDE_X * (1.0f + ampNoise)).coerceIn(0.40f, 0.95f)
            currentTargetAmplitudeX = currentDirection * amplitude

            // Micro Y-axis drift (subtle thumb tilt): up to +/- 10%
            currentTargetDriftY = (random.nextFloat() * 2f - 1f) * (0.10f * rand)
        } else {
            currentHalfCycleDuration = baseDuration
            currentTargetAmplitudeX = currentDirection * BASE_AMPLITUDE_X
            currentTargetDriftY = 0f
        }
    }

    /** [controllerLost]: drag mode keeps the finger up until the stick moves, instead of the next frame. */
    fun release(controllerLost: Boolean = false) {
        synchronized(this) {
            if (controllerLost) waitForInput = true
            if (isActive) {
                val cfg = config
                val screenW = injector.screenWidth
                val screenH = injector.screenHeight
                if (cfg.mode == MovementMode.DRAG && dragX >= 0f) {
                    // The next touch starts where this one was lifted
                    injector.touchUp(POINTER_JOYSTICK, dragX, dragY)
                } else {
                    injector.touchUp(POINTER_JOYSTICK, cfg.centerX * screenW, cfg.centerY * screenH)
                }
                // A lifted joystick finger leaves no drag position: drag starts on the centre again
                if (!dragOwnsTouch) dragX = -1f
                isActive = false
                ditherPhase = 0f
                isJigglingActive = false
                startAmplitudeX = 0f
                startDriftY = 0f
            }
        }
    }
}

