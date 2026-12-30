package com.kinou.gameassist.engine

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** PS5 controller mode: when the virtual DualSense is plugged in, and when it gives way to touches. */
class VirtualPadSlotTest {

    private val xbox = 0x045e

    private var running = true
    private var vendors = listOf(xbox)
    private val opened = mutableListOf<VirtualDualSense>()
    // Filled by the pad's writer thread when it unplugs
    private val closed = java.util.Collections.synchronizedList(mutableListOf<VirtualDualSense>())
    private var beforeOpenReturns: () -> Unit = {}

    private fun newPad(): VirtualDualSense {
        lateinit var pad: VirtualDualSense
        pad = VirtualDualSense(ByteArrayOutputStream()) { closed += pad }.start()
        return pad
    }

    private val slot = VirtualPadSlot(
        isRunning = { running },
        gamepadVendors = { vendors },
        open = { newPad().also { opened += it; beforeOpenReturns() } }
    )

    @Test
    fun aPadSwitchedOffDuringTheOpenIsNotPluggedIn() {
        slot.setSetting(true)
        // The user switches the mode off while uinput registers (up to 3 s)
        beforeOpenReturns = { slot.setSetting(false) }

        assertEquals(VirtualPadSlot.Change.NONE, slot.sync())

        assertNull("not installed: no grab, touches as usual", slot.pad)
        assertEquals("the stale pad is unplugged", opened, closed)
    }

    @Test
    fun aPadWhoseControllerLeftDuringTheOpenIsNotPluggedIn() {
        slot.setSetting(true)
        // The Xbox pad disconnects during the open: only a real DualSense is left
        beforeOpenReturns = { vendors = listOf(DualSenseMapping.VENDOR_ID) }

        assertEquals(VirtualPadSlot.Change.NONE, slot.sync())

        assertNull(slot.pad)
        assertEquals(opened, closed)
    }

    @Test
    fun aPadStillWantedAfterTheOpenIsPluggedIn() {
        slot.setSetting(true)
        assertEquals(VirtualPadSlot.Change.PLUGGED, slot.sync())
        assertSame(opened.single(), slot.pad)
        assertTrue(closed.isEmpty())
    }

    @Test
    fun aDeadReportForAReplacedPadLeavesTheNewOneAlone() {
        slot.setSetting(true)
        slot.sync()
        val old = slot.pad!!
        // Switched off and on again: the old pad is replaced
        slot.setSetting(false)
        slot.sync()
        slot.setSetting(true)
        slot.sync()
        val replacement = slot.pad!!

        assertFalse(slot.onDead(old))

        assertSame("the replacement stays plugged in", replacement, slot.pad)
        assertFalse("the mode did not give up", slot.gaveUp)
        assertFalse(replacement in closed)
    }

    @Test
    fun theCurrentPadDyingClosesItAndGivesUpUntilSwitchedOnAgain() {
        slot.setSetting(true)
        slot.sync()
        val pad = slot.pad!!

        assertTrue(slot.onDead(pad))

        assertNull(slot.pad)
        assertTrue(pad in closed)
        assertEquals("no retry", VirtualPadSlot.Change.NONE, slot.sync())
        slot.setSetting(false)
        slot.setSetting(true)
        assertEquals(VirtualPadSlot.Change.PLUGGED, slot.sync())
    }

    @Test
    fun aRefusedGrabUnplugsThePadSoTheGameDoesNotGetTheControllerTwice() {
        assertFalse("no pad: nothing to undo", slot.onGrabFailed())
        assertFalse(slot.gaveUp)

        slot.setSetting(true)
        slot.sync()
        val pad = slot.pad!!

        assertTrue(slot.onGrabFailed())

        assertNull("back to touches", slot.pad)
        assertTrue(pad in closed)
        assertTrue("no retry loop", slot.gaveUp)
        assertEquals(VirtualPadSlot.Change.NONE, slot.sync())
    }

    @Test
    fun aFailedOpenGivesUp() {
        val failing = VirtualPadSlot(isRunning = { true }, gamepadVendors = { listOf(xbox) }, open = { null })
        failing.setSetting(true)
        assertEquals(VirtualPadSlot.Change.FAILED, failing.sync())
        assertNull(failing.pad)
        assertEquals(VirtualPadSlot.Change.NONE, failing.sync())
    }
}
