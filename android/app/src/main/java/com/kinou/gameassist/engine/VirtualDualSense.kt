package com.kinou.gameassist.engine

import com.kinou.gameassist.util.AppLog
import java.io.OutputStream

/**
 * "PS5 controller mode" (test version): a virtual DualSense plugged into the kernel with the
 * `uinput -` shell command, run as the shell user through Shizuku, which can open /dev/uinput.
 * Apps like PS Remote Play then see a PlayStation controller. Closing stdin unplugs it; so does
 * the app dying, since the pipe closes with it.
 */
class VirtualDualSense private constructor(private val proc: Process, private val toPad: OutputStream) {

    private val lock = Any()
    private var lastSticks: IntArray? = null

    fun button(name: String, down: Boolean, held: Set<String>) {
        DualSenseMapping.buttonEvents(name, down, held)?.let { send(it) }
    }

    /** Called every engine frame: only sends when a stick actually moved. */
    fun sticks(lx: Float, ly: Float, rx: Float, ry: Float) {
        val events = DualSenseMapping.stickEvents(lx, ly, rx, ry)
        synchronized(lock) {
            if (events.contentEquals(lastSticks)) return
            lastSticks = events
        }
        send(events)
    }

    fun releaseAll() {
        synchronized(lock) { lastSticks = null }
        send(DualSenseMapping.neutralEvents())
    }

    private fun send(events: IntArray) = write(DualSenseMapping.injectJson(events))

    private fun write(json: String) {
        synchronized(lock) {
            try {
                toPad.write((json + "\n").toByteArray())
                toPad.flush()
            } catch (e: Exception) {
                AppLog.w(TAG, "virtual DualSense write failed: $e")
            }
        }
    }

    fun close() {
        runCatching { toPad.close() }
        runCatching { proc.destroy() }
    }

    companion object {
        private const val TAG = "Input"

        /**
         * Starts `uinput -` as the shell user with a writable stdin. Shizuku in the app; the
         * end-to-end tests swap it for UiAutomation.
         */
        @Volatile
        internal var processSpawner: (Array<String>) -> Process? = { cmd -> LinuxInputReader.processSpawner(cmd) }

        /** Plugs the pad in, or null when the shell can't start `uinput` (no Shizuku). */
        fun open(): VirtualDualSense? {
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
            val pad = VirtualDualSense(proc, proc.outputStream)
            pad.write(DualSenseMapping.registerJson())
            AppLog.i(TAG, "virtual DualSense registered")
            return pad
        }
    }
}
