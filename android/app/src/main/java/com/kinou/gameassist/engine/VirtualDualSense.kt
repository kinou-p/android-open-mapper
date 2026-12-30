package com.kinou.gameassist.engine

import com.kinou.gameassist.util.AppLog
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * "PS5 controller mode" (test version): a virtual DualSense plugged into the kernel with the
 * `uinput -` shell command, run as the shell user through Shizuku, which can open /dev/uinput.
 * Apps like PS Remote Play then see a PlayStation controller. Closing stdin unplugs it; so does
 * the app dying, since the pipe closes with it.
 *
 * Commands are written by one writer thread, so a stalled `uinput` never blocks the engine loop:
 * callers only queue. A failed write or a full queue means `uinput` is gone or stuck: the pad
 * turns dead, sends nothing more and calls [onDead] once.
 */
class VirtualDualSense internal constructor(
    private val toPad: OutputStream,
    private val destroyProcess: () -> Unit = {}
) {
    /** Called once, from the writer thread or a sender, when the pad stops working. */
    @Volatile var onDead: ((VirtualDualSense) -> Unit)? = null

    private val lock = Any()
    private var closed = false // guarded by lock
    private val dead = AtomicBoolean(false)
    val isDead: Boolean get() = dead.get()

    private val queue = LinkedBlockingQueue<IntArray>(QUEUE_CAPACITY)
    // Only the latest stick frame is worth sending: older ones are dropped, never queued
    private val pendingSticks = AtomicReference<IntArray?>(null)
    @Volatile private var lastSticks: IntArray? = null

    private val writer = Thread({ writeLoop() }, "VirtualDualSenseWriter").apply { isDaemon = true }

    internal fun start(): VirtualDualSense {
        writer.start()
        return this
    }

    fun button(name: String, down: Boolean, held: Set<String>) {
        DualSenseMapping.buttonEvents(name, down, held)?.let { enqueue(it) }
    }

    /** Called every engine frame: only sends when a stick actually moved. */
    fun sticks(lx: Float, ly: Float, rx: Float, ry: Float) {
        val events = DualSenseMapping.stickEvents(lx, ly, rx, ry)
        if (events.contentEquals(lastSticks)) return
        lastSticks = events
        // A frame already waiting is replaced; only an empty slot needs a wake-up in the queue
        if (pendingSticks.getAndSet(events) == null) enqueue(STICKS)
    }

    fun releaseAll() {
        lastSticks = null
        pendingSticks.set(null)
        enqueue(DualSenseMapping.neutralEvents())
    }

    private fun enqueue(events: IntArray) {
        synchronized(lock) {
            if (closed || dead.get()) return
            if (!queue.offer(events)) markDead("uinput stalled")
        }
    }

    private fun writeLoop() {
        try {
            while (true) {
                val item = queue.take()
                if (item === STOP) break
                val events = if (item === STICKS) pendingSticks.getAndSet(null) ?: continue else item
                toPad.write((DualSenseMapping.injectJson(events) + "\n").toByteArray())
                toPad.flush()
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            markDead("write failed: $e")
        } finally {
            runCatching { toPad.close() }
            destroyProcess()
        }
    }

    /** Writes the register command right away, before the writer starts. False when `uinput` is already gone. */
    internal fun register(): Boolean = try {
        toPad.write((DualSenseMapping.registerJson() + "\n").toByteArray())
        toPad.flush()
        true
    } catch (e: Exception) {
        AppLog.w(TAG, "virtual DualSense register failed: $e")
        false
    }

    private fun markDead(reason: String) {
        if (!dead.compareAndSet(false, true)) return
        AppLog.w(TAG, "virtual DualSense lost: $reason")
        queue.clear()
        queue.offer(STOP)
        onDead?.invoke(this)
    }

    /** Unplugs the pad. Later sends do nothing. Waits briefly for queued commands (the neutral reset) to go out. */
    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            queue.offer(STOP) // a full queue is already dead and stopping
        }
        if (writer.isAlive) {
            writer.join(CLOSE_WAIT_MS)
            if (writer.isAlive) {
                // Stuck in a write: tearing the process down unblocks it
                destroyProcess()
                writer.interrupt()
            }
        } else {
            runCatching { toPad.close() }
            destroyProcess()
        }
    }

    companion object {
        private const val TAG = "Input"
        internal const val QUEUE_CAPACITY = 64
        private const val CLOSE_WAIT_MS = 300L
        private val STICKS = IntArray(0)
        private val STOP = IntArray(0)

        /** How long `uinput` gets to plug the pad in before PS5 mode gives up. */
        private const val REGISTER_TIMEOUT_MS = 3000L

        /**
         * Starts `uinput -` as the shell user with a writable stdin. Shizuku in the app; the
         * end-to-end tests swap it for UiAutomation.
         */
        @Volatile
        internal var processSpawner: (Array<String>) -> Process? = { cmd -> LinuxInputReader.processSpawner(cmd) }

        /**
         * Polls until [appeared] (the pad shows up in Android) or [alive] turns false (`uinput`
         * exited: no /dev/uinput access, bad command), at most [timeoutMs].
         */
        internal fun awaitRegistered(
            timeoutMs: Long,
            alive: () -> Boolean,
            appeared: () -> Boolean,
            now: () -> Long = System::currentTimeMillis,
            sleep: (Long) -> Unit = Thread::sleep
        ): Boolean {
            val deadline = now() + timeoutMs
            while (true) {
                if (appeared()) return true
                if (!alive() || now() >= deadline) return false
                sleep(50)
            }
        }

        /**
         * Plugs the pad in, or null when it didn't show up: no Shizuku, `uinput` refused, or
         * [appeared] (does Android list a new DualSense?) stayed false.
         */
        fun open(appeared: () -> Boolean, onDead: (VirtualDualSense) -> Unit): VirtualDualSense? {
            val proc = try {
                processSpawner(arrayOf("uinput", "-"))
            } catch (e: Exception) {
                AppLog.w(TAG, "virtual DualSense: cannot start uinput: $e")
                null
            } ?: return null
            // uinput reports errors (no /dev/uinput access, bad JSON) on stderr
            Thread({
                runCatching { proc.errorStream.bufferedReader().forEachLine { AppLog.i(TAG, "uinput: $it") } }
            }, "VirtualDualSenseLog").apply { isDaemon = true }.start()
            val pad = VirtualDualSense(proc.outputStream) { runCatching { proc.destroy() } }
            if (!pad.register() || !awaitRegistered(REGISTER_TIMEOUT_MS, { isAlive(proc) }, appeared)) {
                AppLog.w(TAG, "virtual DualSense did not appear")
                runCatching { proc.outputStream.close() }
                runCatching { proc.destroy() }
                return null
            }
            AppLog.i(TAG, "virtual DualSense registered")
            pad.onDead = onDead
            return pad.start()
        }

        private fun isAlive(proc: Process): Boolean = try {
            proc.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        } catch (_: Exception) {
            true // unknown: let the device check decide
        }
    }
}
