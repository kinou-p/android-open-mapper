package com.kinou.gameassist.ui.overlay

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorInputTest {

    @Test
    fun aSmallZoneMovesFreelyInsideTheScreen() {
        assertEquals(0.30f, EditorInput.clampZoneStart(0.30f, 0.40f), 0.0001f)
        assertEquals(0.01f, EditorInput.clampZoneStart(-0.2f, 0.40f), 0.0001f)
        assertEquals(0.59f, EditorInput.clampZoneStart(0.90f, 0.40f), 0.0001f)
    }

    @Test
    fun aZoneThatFillsTheScreenStaysAtTheEdgeInsteadOfCrashing() {
        // the #70 crash: 0.01..0.99 wide, so 0.99 - 0.98 is a hair below 0.01
        val size = 0.99f - 0.01f
        assertEquals(0.01f, EditorInput.clampZoneStart(0.5f, size), 0.0001f)
        assertEquals(0.01f, EditorInput.clampZoneStart(-1f, size), 0.0001f)
    }

    @Test
    fun aZoneBiggerThanTheScreenDoesNotCrashEither() {
        assertEquals(0.01f, EditorInput.clampZoneStart(0.3f, 1.2f), 0.0001f)
    }

    @Test
    fun aZoneBiggerThanTheScreenIsShrunkToFit() {
        assertEquals(0.98f, EditorInput.clampZoneSize(1.2f), 0.0001f)
        assertEquals(0.40f, EditorInput.clampZoneSize(0.40f), 0.0001f)
        val size = EditorInput.clampZoneSize(1.2f)
        val start = EditorInput.clampZoneStart(0.3f, size)
        assertEquals("the moved zone ends on screen", 0.99f, start + size, 0.0001f)
    }

    @Test
    fun arrowsMadeUpFromAStickAreRecognised() {
        assertTrue(EditorInput.isMadeUpFromStick(KeyEvent.FLAG_FALLBACK))
        assertTrue(EditorInput.isMadeUpFromStick(KeyEvent.FLAG_FALLBACK or KeyEvent.FLAG_FROM_SYSTEM))
    }

    @Test
    fun realButtonPressesAreKept() {
        assertFalse(EditorInput.isMadeUpFromStick(0))
        assertFalse(EditorInput.isMadeUpFromStick(KeyEvent.FLAG_FROM_SYSTEM))
    }
}
