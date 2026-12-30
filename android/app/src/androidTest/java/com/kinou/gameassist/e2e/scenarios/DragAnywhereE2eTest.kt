package com.kinou.gameassist.e2e.scenarios

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kinou.gameassist.data.model.JoystickConfig
import com.kinou.gameassist.data.model.MovementMode
import com.kinou.gameassist.e2e.GameE2eTest
import com.kinou.gameassist.e2e.Profiles
import com.kinou.gameassist.e2e.assertStays
import com.kinou.gameassist.e2e.games.FpsGameActivity
import com.kinou.gameassist.e2e.games.FpsGameView
import com.kinou.gameassist.e2e.waitFor
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Shmups where the ship follows a held finger (issue #64): in drag mode the stick drags one finger
 * that never lifts, and it stays where it is when the stick is let go.
 */
@RunWith(AndroidJUnit4::class)
class DragAnywhereE2eTest : GameE2eTest<FpsGameActivity, FpsGameView>(FpsGameActivity::class.java) {

    private fun dragProfile() = Profiles.profile(
        "drag", emptyList(), camera = false,
        joystick = JoystickConfig(enabled = true, centerX = 0.15f, centerY = 0.70f, radius = 0.12f, raaKeepAlive = false, mode = MovementMode.DRAG)
    )

    @Test
    fun theFingerIsDownBeforeTheStickMoves() {
        startEngine(dragProfile())

        waitFor("the finger to be down") { game.snapshotState().pointersDown == 1 }
        assertStays("it does not move on its own") { game.snapshotState().moveX == 0f }
    }

    @Test
    fun letGoOfTheStickAndTheFingerStaysWhereItWas() {
        val rig = startEngine(dragProfile())

        waitFor("the finger to be down") { game.snapshotState().pointersDown == 1 }

        rig.leftStick(1f, 0f)
        waitFor("the finger to be dragged right") { game.snapshotState().moveX > 0.9f }
        rig.leftStick(0f, 0f)

        // A joystick would lift its finger or spring back to the centre
        assertStays("still down, still on the right") {
            val s = game.snapshotState()
            s.pointersDown == 1 && s.moveX > 0.9f
        }
    }

    @Test
    fun aControllerDisconnectLiftsTheFingerUntilTheStickMovesAgain() {
        val rig = startEngine(dragProfile())
        waitFor("the finger to be down") { game.snapshotState().pointersDown == 1 }

        rig.engine.resetAllInputs(controllerLost = true)

        waitFor("the finger to be lifted") { game.snapshotState().pointersDown == 0 }
        assertStays("it does not go down again on its own") { game.snapshotState().pointersDown == 0 }

        rig.leftStick(1f, 0f)
        waitFor("the stick to put it down again") { game.snapshotState().pointersDown == 1 }
    }

    @Test
    fun theDpadDragsTheFingerToo() {
        val rig = startEngine(dragProfile())
        waitFor("the finger to be down") { game.snapshotState().pointersDown == 1 }

        rig.press("DPAD_UP")
        waitFor("the finger to go up") { game.snapshotState().moveY < -0.9f }
        rig.release("DPAD_UP")

        assertStays("it stays up") { game.snapshotState().moveY < -0.9f }
        assertEquals("one finger all along", 1, game.snapshotState().pointersDown)
    }
}
