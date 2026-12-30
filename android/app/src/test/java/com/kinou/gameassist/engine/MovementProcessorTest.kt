package com.kinou.gameassist.engine

import com.kinou.gameassist.data.model.JoystickConfig
import com.kinou.gameassist.data.model.MovementMode
import com.kinou.gameassist.injector.ShizukuTouchInjector
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class MovementProcessorTest {

    private class TestTouchInjector : ShizukuTouchInjector() {
        data class TouchEvent(
            val type: String,
            val pointerId: Int,
            val x: Float,
            val y: Float
        )

        val events = mutableListOf<TouchEvent>()
        private val down = mutableSetOf<Int>()
        /** Shizuku lost: touchDown injects nothing. */
        var injectionFails = false
        /** Runs inside touchDown, before the finger is down (another thread acting meanwhile). */
        var duringTouchDown: (() -> Unit)? = null

        init {
            screenWidth = 2400
            screenHeight = 1080
        }

        override fun isPointerDown(pointerId: Int) = pointerId in down

        override fun touchDown(pointerId: Int, x: Float, y: Float, pressure: Float?) {
            duringTouchDown?.invoke()
            if (injectionFails) return
            down += pointerId
            events.add(TouchEvent("DOWN", pointerId, x, y))
        }

        override fun touchMove(pointerId: Int, x: Float, y: Float, pressure: Float?) {
            if (pointerId !in down) return
            events.add(TouchEvent("MOVE", pointerId, x, y))
        }

        override fun touchUp(pointerId: Int, x: Float?, y: Float?) {
            if (!down.remove(pointerId)) return
            events.add(TouchEvent("UP", pointerId, x ?: 0f, y ?: 0f))
        }

        override fun resetAllPointers() {
            if (down.isNotEmpty()) events.add(TouchEvent("CANCEL", -1, 0f, 0f))
            down.clear()
        }
    }

    private lateinit var injector: TestTouchInjector
    private lateinit var processor: MovementProcessor
    private lateinit var config: JoystickConfig

    @Before
    fun setUp() {
        injector = TestTouchInjector()
        config = JoystickConfig(
            centerX = 0.20f,
            centerY = 0.80f,
            radius = 0.15f,
            deadzone = 0.15f,
            outerDeadzone = 0.95f,
            sprintThreshold = 0.90f,
            enabled = true,
            jiggleStrafe = false,
            raaKeepAlive = false
        )
        processor = MovementProcessor(injector = injector, config = config)
    }

    @Test
    fun testDeadzoneIgnoresSmallMovement() {
        // Center stick (0, 0) inside inner deadzone (0.15)
        processor.process(0.05f, 0.05f)
        assertTrue(injector.events.isEmpty())

        processor.process(0.10f, 0.0f)
        assertTrue(injector.events.isEmpty())
    }

    @Test
    fun testMovementOutsideDeadzoneProducesTouchDownAndMove() {
        // Move straight right with magnitude 0.55 (> deadzone 0.15)
        processor.process(0.55f, 0.0f)

        // Expected center: 0.20 * 2400 = 480, 0.80 * 1080 = 864
        assertEquals(2, injector.events.size)
        assertEquals("DOWN", injector.events[0].type)
        assertEquals(MovementProcessor.POINTER_JOYSTICK, injector.events[0].pointerId)
        assertEquals(480f, injector.events[0].x, 0.01f)
        assertEquals(864f, injector.events[0].y, 0.01f)

        assertEquals("MOVE", injector.events[1].type)
        assertEquals(MovementProcessor.POINTER_JOYSTICK, injector.events[1].pointerId)
        assertTrue("Target X should be greater than center X (moved right)", injector.events[1].x > 480f)
        assertEquals(864f, injector.events[1].y, 0.01f)
    }

    @Test
    fun testSprintThresholdAppliesSprintFactor() {
        // Full tilt forward: lx = 0, ly = -1.0 (magnitude 1.0 >= sprintThreshold 0.90)
        processor.process(0.0f, -1.0f)

        assertEquals(2, injector.events.size)
        val moveEvent = injector.events[1]
        val expectedRadiusPx = 0.15f * 1080f // 162px
        val sprintRadius = expectedRadiusPx * 1.25f // 202.5px
        val expectedTargetY = 864f - sprintRadius

        assertEquals(480f, moveEvent.x, 0.01f)
        assertEquals(expectedTargetY, moveEvent.y, 0.01f)
    }

    @Test
    fun testReturnToCenterReleasesTouch() {
        // 1. Move stick
        processor.process(0.6f, 0.0f)
        assertEquals(2, injector.events.size)

        // 2. Return stick to neutral (0, 0)
        processor.process(0.0f, 0.0f)
        assertEquals(3, injector.events.size)
        assertEquals("UP", injector.events[2].type)
        assertEquals(MovementProcessor.POINTER_JOYSTICK, injector.events[2].pointerId)
        assertEquals(480f, injector.events[2].x, 0.01f)
        assertEquals(864f, injector.events[2].y, 0.01f)
    }

    @Test
    fun testDisabledJoystickReleasesAndIgnoresInput() {
        config.enabled = false
        processor.config = config

        processor.process(0.8f, 0.8f)
        assertTrue(injector.events.isEmpty())
    }

    @Test
    fun testJiggleStrafeWhenFiring() {
        config.jiggleStrafe = true
        config.jiggleRandomPattern = false
        config.jiggleHumanize = false
        config.jiggleSpeed = 1.0f
        processor.config = config

        // Initialize jiggle burst
        processor.process(0f, 0f, isFiring = true)

        // Advance time for cosine interpolation to cross deadzone
        Thread.sleep(60)

        // Process next frame
        processor.process(0f, 0f, isFiring = true)

        // Jiggle strafe should initiate movement even when analog stick is at rest
        assertTrue(injector.events.size >= 2)
        assertEquals("DOWN", injector.events[0].type)
        assertEquals("MOVE", injector.events[1].type)
        // With humanize = false, Y must remain perfectly at center (864f)
        assertEquals(864f, injector.events.last().y, 0.01f)
    }

    @Test
    fun testJiggleStrafeStrictAlternationAcrossBursts() {
        config.jiggleStrafe = true
        config.jiggleRandomPattern = false
        config.jiggleHumanize = false
        config.jiggleSpeed = 2.0f
        processor.config = config

        // Burst 1: Starts moving in one direction (e.g. Right: targetX > 480)
        processor.process(0f, 0f, isFiring = true)
        Thread.sleep(50)
        processor.process(0f, 0f, isFiring = true)
        val burst1X = injector.events.last().x

        // Stop firing
        processor.process(0f, 0f, isFiring = false)

        // Clear recorded events
        injector.events.clear()

        // Burst 2: Starts moving in the opposite direction (e.g. Left: targetX < 480)
        processor.process(0f, 0f, isFiring = true)
        Thread.sleep(50)
        processor.process(0f, 0f, isFiring = true)
        val burst2X = injector.events.last().x

        // Ensure bursts alternate sides (one is to the right of center 480, one is to the left)
        assertTrue(
            "Burst 1 ($burst1X) and Burst 2 ($burst2X) must be on opposite sides of center (480)",
            (burst1X > 480f && burst2X < 480f) || (burst1X < 480f && burst2X > 480f)
        )
    }

    @Test
    fun testRaaKeepAliveWhenAiming() {
        config.raaKeepAlive = true
        processor.config = config

        // Stick neutral, not firing, but aiming active
        processor.process(0f, 0f, isAimingOrCameraActive = true, isFiring = false)

        // RAA keep-alive sends sub-pixel oscillation
        assertEquals(2, injector.events.size)
        assertEquals("DOWN", injector.events[0].type)
        assertEquals("MOVE", injector.events[1].type)
        // Y should stay centered, X should have a small dither offset
        assertEquals(864f, injector.events[1].y, 0.01f)
        assertNotEquals(480f, injector.events[1].x)
    }

    @Test
    fun testExplicitReleaseClearsActiveState() {
        processor.process(0.8f, 0.0f)
        assertEquals(2, injector.events.size)

        processor.release()
        assertEquals(3, injector.events.size)
        assertEquals("UP", injector.events[2].type)

        // Second release when already released does not produce extra UP events
        processor.release()
        assertEquals(3, injector.events.size)
    }

    // Drag mode (issue #64): engine frames every 10 ms on a fake clock
    private var now = 0L

    private fun dragFrames(lx: Float, ly: Float, frames: Int) = repeat(frames) {
        now += 10_000_000L
        processor.process(lx, ly)
    }

    private fun startDrag(speed: Float = 1f) {
        config.mode = MovementMode.DRAG
        config.dragSpeed = speed
        processor.clock = { now }
        processor.process(0f, 0f)
    }

    @Test
    fun dragModeHoldsAFingerOnTheStartPointWithoutTheStick() {
        startDrag()
        dragFrames(0f, 0f, 20)

        assertEquals(listOf("DOWN"), injector.events.map { it.type })
        assertEquals(0.20f * 2400, injector.events[0].x, 0.01f)
        assertEquals(0.80f * 1080, injector.events[0].y, 0.01f)
    }

    @Test
    fun dragModeMovesTheFingerBySpeedTimesTime() {
        // 0.25 s fully tilted: 400 px at speed 1 (1600 px/s), from x = 480
        mapOf(0.5f to 680f, 1f to 880f, 3f to 1680f).forEach { (speed, expectedX) ->
            setUp()
            now = 0L
            startDrag(speed)
            dragFrames(1f, 0f, 25)

            val last = injector.events.last()
            assertEquals("MOVE", last.type)
            assertEquals("x at speed $speed", expectedX, last.x, 1f)
            assertEquals(0.80f * 1080, last.y, 0.01f)
        }
    }

    @Test
    fun letGoTheFingerStaysWhereItIs() {
        startDrag()
        dragFrames(0f, -1f, 30)
        val reached = injector.events.last()

        dragFrames(0f, 0f, 30)

        assertEquals("no jump back, no lift", reached, injector.events.last())
        assertTrue(injector.events.none { it.type == "UP" })
    }

    @Test
    fun theDraggedFingerNeverLeavesTheScreen() {
        startDrag(speed = 4f)
        dragFrames(-1f, 1f, 300)

        val last = injector.events.last()
        assertEquals(0f, last.x, 0.01f)
        assertEquals(1079f, last.y, 0.01f)
    }

    @Test
    fun afterAPauseTheDragStartsAgainWhereItWasLifted() {
        startDrag()
        dragFrames(1f, -1f, 30)
        processor.release()
        val lifted = injector.events.last()

        processor.process(0f, 0f)

        assertEquals("UP", lifted.type)
        assertNotEquals("it moved up before the lift", 0.80f * 1080, lifted.y, 1f)
        val down = injector.events.last()
        assertEquals("DOWN", down.type)
        assertEquals(lifted.x, down.x, 0.01f)
        assertEquals(lifted.y, down.y, 0.01f)
    }

    @Test
    fun afterTheControllerIsLostTheFingerStaysUpUntilTheStickMoves() {
        startDrag()
        dragFrames(0f, 0f, 5)

        injector.resetAllPointers()
        processor.release(controllerLost = true)
        processor.release() // the input reader restarts right after
        dragFrames(0f, 0f, 20)

        assertEquals("no finger put back down with the stick at rest", 1, injector.events.count { it.type == "DOWN" })
        assertFalse(injector.isPointerDown(MovementProcessor.POINTER_JOYSTICK))

        dragFrames(1f, 0f, 1)
        assertEquals("the stick puts it down again", 2, injector.events.count { it.type == "DOWN" })
    }

    @Test
    fun aRoutineResetPutsTheFingerBackDownWithoutTheStick() {
        // The input reader resets everything just after the start: drag mode must still hold its finger
        startDrag()
        dragFrames(0f, 0f, 5)

        injector.resetAllPointers()
        processor.release()
        dragFrames(0f, 0f, 2)

        assertTrue(injector.isPointerDown(MovementProcessor.POINTER_JOYSTICK))
    }

    @Test
    fun aFailedTouchDownIsRetriedInsteadOfLeavingTheDragDead() {
        injector.injectionFails = true
        startDrag()
        dragFrames(1f, 0f, 3)
        assertTrue(injector.events.isEmpty())

        injector.injectionFails = false
        dragFrames(1f, 0f, 10)

        assertEquals("DOWN", injector.events.first().type)
        assertEquals("MOVE", injector.events.last().type)
        assertTrue("the finger was dragged right", injector.events.last().x > 0.20f * 2400)
    }

    @Test
    fun aResetDuringTheDragTouchDownDoesNotLeaveAFingerHeld() {
        startDrag()
        injector.resetAllPointers()
        processor.release()
        injector.events.clear()

        // The controller disconnects on another thread while the engine frame is putting the
        // finger down: the reset must wait for the frame, then lift that finger.
        var reset: Thread? = null
        injector.duringTouchDown = {
            injector.duringTouchDown = null
            reset = Thread {
                injector.resetAllPointers()
                processor.release(controllerLost = true)
            }.apply { start(); join(300) }
        }
        dragFrames(0f, 0f, 1)
        reset!!.join(2000)
        dragFrames(0f, 0f, 10)

        assertFalse("no finger left down after the reset", injector.isPointerDown(MovementProcessor.POINTER_JOYSTICK))
    }

    @Test
    fun switchingFromJoystickToDragGoesOnFromTheJoystickFinger() {
        processor.clock = { now }
        processor.process(1f, 0f) // joystick finger pushed right of the centre
        val joystickFinger = injector.events.last()

        config.mode = MovementMode.DRAG
        dragFrames(1f, 0f, 2)

        val dragged = injector.events.last()
        assertEquals("MOVE", dragged.type)
        assertEquals("no jump to the screen edge", joystickFinger.x + 16f, dragged.x, 1f)
        assertEquals(joystickFinger.y, dragged.y, 0.01f)
    }
}
