package com.kinou.gameassist.engine

import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PS5 controller mode: the virtual pad's writer never blocks the engine and reports a dead `uinput` once. */
class VirtualDualSenseTest {

    /** Collects what reaches `uinput`, one command per line. [gate] holds every write until opened. */
    private class FakeUinput(private val failWrites: Boolean = false, val gate: CountDownLatch = CountDownLatch(0)) : OutputStream() {
        private val buf = StringBuilder()
        val closed = CountDownLatch(1)

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (failWrites) throw IOException("Broken pipe")
            gate.await()
            synchronized(buf) { buf.append(String(b, off, len)) }
        }

        override fun close() = closed.countDown()

        fun lines(): List<String> = synchronized(buf) { buf.lines().filter { it.isNotEmpty() } }
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 2000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out: $what")
            Thread.sleep(5)
        }
    }

    private fun inject(events: IntArray) = DualSenseMapping.injectJson(events)

    @Test
    fun buttonsReachUinputInOrder() {
        val uinput = FakeUinput()
        val pad = VirtualDualSense(uinput).start()
        pad.button("BUTTON_A", true, setOf("BUTTON_A"))
        pad.button("BUTTON_A", false, emptySet())
        waitUntil("two commands") { uinput.lines().size == 2 }
        assertEquals(
            listOf(inject(intArrayOf(1, 0x130, 1)), inject(intArrayOf(1, 0x130, 0))),
            uinput.lines()
        )
        pad.close()
    }

    @Test
    fun aFailedWriteMarksThePadDeadAndReportsItOnce() {
        val reports = AtomicInteger()
        val pad = VirtualDualSense(FakeUinput(failWrites = true)).apply { onDead = { reports.incrementAndGet() } }.start()
        pad.button("BUTTON_A", true, setOf("BUTTON_A"))
        waitUntil("the pad dead") { pad.isDead }
        repeat(10) { pad.sticks(it / 10f, 0f, 0f, 0f) }
        pad.button("BUTTON_B", true, setOf("BUTTON_B"))
        Thread.sleep(50)
        assertEquals(1, reports.get())
    }

    @Test
    fun aStalledUinputNeverBlocksTheEngineAndEndsDead() {
        val uinput = FakeUinput(gate = CountDownLatch(1))
        val reports = AtomicInteger()
        val destroyed = CountDownLatch(1)
        val pad = VirtualDualSense(uinput) { destroyed.countDown() }.apply { onDead = { reports.incrementAndGet() } }.start()

        val start = System.nanoTime()
        repeat(VirtualDualSense.QUEUE_CAPACITY * 3) { pad.button("BUTTON_A", it % 2 == 0, emptySet()) }
        repeat(1000) { pad.sticks((it % 100) / 100f, 0f, 0f, 0f) }
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

        assertTrue("sends returned in ${ms}ms", ms < 500)
        assertTrue(pad.isDead)
        assertEquals(1, reports.get())

        pad.close() // the writer is stuck in a write: close tears the process down
        assertTrue("uinput process destroyed", destroyed.await(2, TimeUnit.SECONDS))
        uinput.gate.countDown()
    }

    @Test
    fun onlyTheLatestStickFrameIsSentWhileTheWriterIsBusy() {
        val uinput = FakeUinput(gate = CountDownLatch(1))
        val pad = VirtualDualSense(uinput).start()
        pad.button("BUTTON_A", true, setOf("BUTTON_A")) // the writer blocks on this one
        Thread.sleep(50)
        for (i in 1..50) pad.sticks(i / 50f, 0f, 0f, 0f)
        uinput.gate.countDown()
        waitUntil("the stick frame") { uinput.lines().size >= 2 }
        Thread.sleep(50)
        assertEquals(listOf(inject(DualSenseMapping.stickEvents(1f, 0f, 0f, 0f))), uinput.lines().drop(1))
        pad.close()
    }

    @Test
    fun unchangedSticksAreNotResent() {
        val uinput = FakeUinput()
        val pad = VirtualDualSense(uinput).start()
        repeat(5) { pad.sticks(0.5f, 0f, 0f, 0f) }
        waitUntil("one frame") { uinput.lines().isNotEmpty() }
        Thread.sleep(50)
        assertEquals(1, uinput.lines().size)
        pad.close()
    }

    @Test
    fun closeSendsWhatWasQueuedThenNothingMore() {
        val uinput = FakeUinput()
        val destroyed = AtomicInteger()
        val pad = VirtualDualSense(uinput) { destroyed.incrementAndGet() }.start()
        pad.releaseAll()
        pad.close()
        assertTrue("stdin closed", uinput.closed.await(2, TimeUnit.SECONDS))
        pad.button("BUTTON_A", true, setOf("BUTTON_A"))
        pad.sticks(1f, 1f, 1f, 1f)
        pad.close()
        Thread.sleep(50)
        assertEquals(listOf(inject(DualSenseMapping.neutralEvents())), uinput.lines())
        assertFalse("closing is not dying", pad.isDead)
        assertTrue(destroyed.get() >= 1)
    }

    @Test
    fun registeringWaitsForTheDeviceToAppear() {
        var clock = 0L
        var polls = 0
        assertTrue(VirtualDualSense.awaitRegistered(3000, alive = { true }, appeared = { ++polls >= 3 }, now = { clock }, sleep = { clock += it }))
        assertEquals(3, polls)
    }

    @Test
    fun registeringFailsAsSoonAsUinputExits() {
        var clock = 0L
        assertFalse(VirtualDualSense.awaitRegistered(3000, alive = { false }, appeared = { false }, now = { clock }, sleep = { clock += it }))
        assertEquals("no waiting", 0L, clock)
    }

    @Test
    fun registeringGivesUpAfterTheTimeout() {
        var clock = 0L
        assertFalse(VirtualDualSense.awaitRegistered(3000, alive = { true }, appeared = { false }, now = { clock }, sleep = { clock += it }))
        assertTrue(clock in 3000L..3100L)
    }
}
