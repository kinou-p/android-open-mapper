package com.kinou.gameassist.e2e.app

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kinou.gameassist.MainActivity
import com.kinou.gameassist.R
import com.kinou.gameassist.data.model.CameraConfig
import com.kinou.gameassist.data.model.CameraMode
import com.kinou.gameassist.data.repository.ProfileRepository
import com.kinou.gameassist.e2e.Profiles
import com.kinou.gameassist.e2e.assertStays
import com.kinou.gameassist.e2e.input.VirtualGamepad
import com.kinou.gameassist.e2e.waitFor
import com.kinou.gameassist.ui.overlay.HudEditorOverlayView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** #70: in the HUD editor the left stick lit the D-pad buttons, and a full-screen swipe zone crashed when dragged. */
@RunWith(AndroidJUnit4::class)
class HudEditorStickDpadE2eTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val repository = ProfileRepository.getInstance(context)
    private fun text(id: Int) = context.getString(id)

    // the swipe zone fills the whole screen, like in the #70 report
    private val fullScreenZone = CameraConfig(
        enabled = true,
        rectX1 = 0.01f, rectY1 = 0.01f, rectX2 = 0.99f, rectY2 = 0.99f,
        mode = CameraMode.SWIPE
    )

    private var pad: VirtualGamepad? = null
    private val profileId = "e2e_dpad_hud_" + System.nanoTime()

    @Before
    fun openTheEditor() {
        val buttons = listOf(
            Profiles.button("up", "DPAD_UP", 0.10f, 0.30f),
            Profiles.button("left", "DPAD_LEFT", 0.05f, 0.40f)
        )
        repository.saveProfile(Profiles.profile(profileId, buttons, cameraConfig = fullScreenZone).copy(name = "E2E Dpad Hud"))
        rule.onAllNodesWithText(text(R.string.nav_profiles)).onFirst().performClick()
        rule.onNode(hasScrollAction()).performScrollToNode(hasText("E2E Dpad Hud"))
        rule.onNode(hasContentDescription(text(R.string.btn_edit_profile)) and hasAnySibling(hasText("E2E Dpad Hud")))
            .performClick()
        rule.onNodeWithText(text(R.string.btn_visual_editor)).performClick()
        rule.waitForIdle()
        waitFor("the HUD editor to appear") { editor() != null }
    }

    @After
    fun cleanUp() {
        pad?.close()
        repository.deleteProfile(profileId)
    }

    private fun editor(): HudEditorOverlayView? {
        var found: HudEditorOverlayView? = null
        rule.activityRule.scenario.onActivity { found = find(it.window.decorView) }
        return found
    }

    private fun find(view: View): HudEditorOverlayView? {
        if (view is HudEditorOverlayView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun litKeys(view: HudEditorOverlayView): Set<String> {
        var keys = emptySet<String>()
        instrumentation.runOnMainSync { keys = view.activeGamepadKeys.toSet() }
        return keys
    }

    private fun stick(view: HudEditorOverlayView): Pair<Float, Float> {
        var xy = 0f to 0f
        instrumentation.runOnMainSync { xy = view.liveLsX to view.liveLsY }
        return xy
    }

    @Test
    fun pushingTheLeftStickDoesNotPressTheDpad() {
        val view = editor()!!
        val gamepad = VirtualGamepad(VirtualGamepad.Model.XBOX).also { pad = it }

        gamepad.leftStick(0f, -1f)
        waitFor("the editor to see the stick pushed up") { stick(view).second < -0.5f }
        assertStays("stick up must not light DPAD_UP", 1_500) { "DPAD_UP" !in litKeys(view) }
        gamepad.leftStick(-1f, 0f)
        waitFor("the editor to see the stick pushed left") { stick(view).first < -0.5f }
        assertStays("stick left must not light DPAD_LEFT", 1_500) { "DPAD_LEFT" !in litKeys(view) }
        gamepad.leftStick(0f, 0f)

        // the real D-pad still reaches the editor
        gamepad.dpad(0, -1)
        waitFor("the real D-pad up to light DPAD_UP") { "DPAD_UP" in litKeys(view) }
        gamepad.dpad(0, 0)
        waitFor("DPAD_UP to go off again") { "DPAD_UP" !in litKeys(view) }
    }

    @Test
    fun draggingAFullScreenSwipeZoneDoesNotCrash() {
        val view = editor()!!
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, y: Float) = instrumentation.runOnMainSync {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
            view.dispatchTouchEvent(event)
            event.recycle()
        }
        val fromX = view.width * 0.50f
        val fromY = view.height * 0.60f
        send(MotionEvent.ACTION_DOWN, fromX, fromY)
        for (i in 1..10) send(MotionEvent.ACTION_MOVE, fromX + view.width * 0.02f * i, fromY - view.height * 0.02f * i)
        send(MotionEvent.ACTION_UP, fromX + view.width * 0.2f, fromY - view.height * 0.2f)
        instrumentation.waitForIdleSync()

        val cam = view.camera
        assertEquals(0.01f, cam.rectX1, 0.001f)
        assertEquals(0.01f, cam.rectY1, 0.001f)
        assertEquals(0.99f, cam.rectX2, 0.001f)
        assertEquals(0.99f, cam.rectY2, 0.001f)
    }
}
