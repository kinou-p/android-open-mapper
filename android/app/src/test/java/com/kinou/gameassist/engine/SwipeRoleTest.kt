package com.kinou.gameassist.engine

import com.kinou.gameassist.data.model.ButtonConfig
import com.kinou.gameassist.data.model.ButtonMode
import com.kinou.gameassist.data.model.ButtonRole
import com.kinou.gameassist.injector.ShizukuTouchInjector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** A swipe role drags one finger from the button in its direction, once per press (issue #55). */
class SwipeRoleTest {

    private class Touch(val kind: String, val pointerId: Int, val x: Float, val y: Float)

    private val touches = mutableListOf<Touch>()
    private lateinit var processor: ButtonProcessor

    // Screen is 2400x1080 (injector default)
    private val w = 2400f
    private val h = 1080f
    private val dist = ButtonProcessor.SWIPE_DISTANCE * h
    private val ms = 1_000_000L

    @Before
    fun setUp() {
        val injector = object : ShizukuTouchInjector() {
            override fun touchDown(pointerId: Int, x: Float, y: Float, pressure: Float?) {
                touches += Touch("down", pointerId, x, y)
            }
            override fun touchMove(pointerId: Int, x: Float, y: Float, pressure: Float?) {
                touches += Touch("move", pointerId, x, y)
            }
            override fun touchUp(pointerId: Int, x: Float?, y: Float?) {
                touches += Touch("up", pointerId, x ?: 0f, y ?: 0f)
            }
            override fun cancelTouch(pointerId: Int, x: Float?, y: Float?) {
                touches += Touch("cancel", pointerId, x ?: 0f, y ?: 0f)
            }
        }
        processor = ButtonProcessor(injector, CoroutineScope(Dispatchers.Unconfined), hapticManager = null)
    }

    private fun swipe(role: ButtonRole, key: String = "BUTTON_A", mode: ButtonMode = ButtonMode.TAP) =
        ButtonConfig(id = "s_$key", label = key, gamepadButton = key, x = 0.5f, y = 0.5f, mode = mode, role = role)

    /** Runs the engine loop every 8 ms until the swipe is over. */
    private fun runFrames(from: Long, untilMs: Long = ButtonProcessor.SWIPE_MS + 40) {
        var t = 0L
        while (t <= untilMs) {
            processor.processPendingTaps(from + t * ms)
            t += 8
        }
    }

    private fun pressAndRun(role: ButtonRole, mode: ButtonMode = ButtonMode.TAP) {
        processor.updateButtons(listOf(swipe(role, mode = mode)))
        val start = System.nanoTime()
        processor.onButtonDown("BUTTON_A")
        runFrames(start)
    }

    private fun assertSwipe(dx: Float, dy: Float) {
        val down = touches.first()
        val up = touches.last()
        assertEquals("down", down.kind)
        assertEquals(0.5f * w, down.x, 0.01f)
        assertEquals(0.5f * h, down.y, 0.01f)
        assertEquals("up", up.kind)
        assertEquals("same finger", down.pointerId, up.pointerId)
        assertEquals(0.5f * w + dx, up.x, 0.01f)
        assertEquals(0.5f * h + dy, up.y, 0.01f)
    }

    @Test
    fun eachDirectionEndsTheSwipeOnItsSide() {
        pressAndRun(ButtonRole.SWIPE_UP); assertSwipe(0f, -dist); touches.clear()
        pressAndRun(ButtonRole.SWIPE_DOWN); assertSwipe(0f, dist); touches.clear()
        pressAndRun(ButtonRole.SWIPE_LEFT); assertSwipe(-dist, 0f); touches.clear()
        pressAndRun(ButtonRole.SWIPE_RIGHT); assertSwipe(dist, 0f)
    }

    @Test
    fun theFingerTravelsThroughSeveralStepsSoGamesSeeAMotion() {
        pressAndRun(ButtonRole.SWIPE_RIGHT)

        val moves = touches.filter { it.kind == "move" }
        assertTrue("several moves, got ${moves.size}", moves.size >= 5)
        val xs = moves.map { it.x }
        assertEquals("moves only go right", xs.sorted(), xs)
        assertTrue("moves stay on the line", moves.all { it.y == 0.5f * h })
    }

    @Test
    fun theSwipeTakesItsFullTimeEvenIfTheButtonIsReleasedEarly() {
        processor.updateButtons(listOf(swipe(ButtonRole.SWIPE_UP)))
        val start = System.nanoTime()
        processor.onButtonDown("BUTTON_A")
        processor.onButtonUp("BUTTON_A")

        assertTrue("not lifted on release", touches.none { it.kind == "up" })
        runFrames(start)
        assertSwipe(0f, -dist)
    }

    @Test
    fun aQuickSecondPressFinishesTheFirstSwipeAndStartsANewOne() {
        processor.updateButtons(listOf(swipe(ButtonRole.SWIPE_UP)))
        val start = System.nanoTime()
        processor.onButtonDown("BUTTON_A")
        processor.onButtonUp("BUTTON_A")
        processor.onButtonDown("BUTTON_A")

        val firstUp = touches.first { it.kind == "up" }
        assertEquals("the first swipe ends at its full length", 0.5f * h - dist, firstUp.y, 0.01f)
        runFrames(start)
        assertEquals(2, touches.count { it.kind == "down" })
        assertEquals(2, touches.count { it.kind == "up" })
    }

    @Test
    fun twoSwipeButtonsAtOnceEachKeepTheirOwnFinger() {
        processor.updateButtons(listOf(swipe(ButtonRole.SWIPE_UP, "BUTTON_A"), swipe(ButtonRole.SWIPE_DOWN, "BUTTON_B")))
        val start = System.nanoTime()
        processor.onButtonDown("BUTTON_A")
        processor.onButtonDown("BUTTON_B")
        runFrames(start)

        val ups = touches.filter { it.kind == "up" }
        assertEquals(2, ups.size)
        assertEquals(2, ups.map { it.pointerId }.toSet().size)
        assertEquals(setOf(0.5f * h - dist, 0.5f * h + dist), ups.map { it.y }.toSet())
    }

    @Test
    fun aSecondPressAfterTheSwipeSwipesAgain() {
        pressAndRun(ButtonRole.SWIPE_LEFT)
        processor.onButtonUp("BUTTON_A")
        val start = System.nanoTime()
        processor.onButtonDown("BUTTON_A")
        runFrames(start)

        assertEquals(2, touches.count { it.kind == "down" })
        assertEquals(2, touches.count { it.kind == "up" })
    }

    @Test
    fun aHoldModeFromAnImportedProfileStillSwipes() {
        pressAndRun(ButtonRole.SWIPE_DOWN, mode = ButtonMode.HOLD)

        assertSwipe(0f, dist)
    }

    @Test
    fun aFullReleaseLiftsAFingerMidSwipe() {
        processor.updateButtons(listOf(swipe(ButtonRole.SWIPE_UP)))
        processor.onButtonDown("BUTTON_A")

        val start = System.nanoTime()
        processor.processPendingTaps(start + ButtonProcessor.SWIPE_MS / 2 * ms)
        val midway = touches.last()

        processor.releaseAll()

        val finger = touches.first().pointerId
        val up = touches.single { it.kind == "up" }
        assertEquals(finger, up.pointerId)
        assertEquals("lifted where the finger is, not back at the button", midway.y, up.y, 0.01f)
        assertTrue(up.y < 0.5f * h)
        val count = touches.size
        runFrames(System.nanoTime())
        assertEquals("nothing after the release", count, touches.size)
    }

    @Test
    fun swipeRolesOnlyOfferTapMode() {
        for (role in listOf(ButtonRole.SWIPE_UP, ButtonRole.SWIPE_DOWN, ButtonRole.SWIPE_LEFT, ButtonRole.SWIPE_RIGHT)) {
            assertEquals(listOf(ButtonMode.TAP), ButtonConfig.modesForRole(role))
            assertEquals(ButtonMode.TAP, ButtonConfig.coerceModeForRole(role, ButtonMode.RAPID_FIRE))
        }
    }

    @Test
    fun aSavedSwipeRoleLoadsBack() {
        val btn = Json.decodeFromString<ButtonConfig>(
            "{\"id\":\"x\",\"label\":\"x\",\"gamepad_button\":\"BUTTON_A\",\"x\":0.5,\"y\":0.5,\"role\":\"swipe_left\"}"
        )
        assertEquals(ButtonRole.SWIPE_LEFT, btn.role)
    }
}
