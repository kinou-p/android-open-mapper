package com.kinou.gameassist.e2e

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * A command run as the shell user through UiAutomation, the way Shizuku runs the reader commands
 * in the app (`getevent -p`, `cat /dev/input/eventN`). Plugged into
 * [com.kinou.gameassist.engine.LinuxInputReader.processSpawner] by [E2eRig].
 */
class ShellProcess private constructor(private val cmd: Array<String>) : Process() {

    private val fds = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw("sh")
    private val output = ParcelFileDescriptor.AutoCloseInputStream(fds[0])

    /** The command's pid: the shell prints its own, then replaces itself with the command. */
    private val pid: String?

    init {
        // One line then end of input: the shell replaces itself with the command
        ParcelFileDescriptor.AutoCloseOutputStream(fds[1]).use { input ->
            input.write("echo \$\$; exec ${cmd.joinToString(" ", transform = ::quoted)}\n".toByteArray())
        }
        // Read byte by byte: what follows the pid line is the command's (binary) output
        val line = StringBuilder()
        while (true) {
            val b = output.read()
            if (b < 0 || b == '\n'.code) break
            line.append(b.toChar())
        }
        pid = line.toString().trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    override fun getInputStream(): InputStream = output
    override fun getOutputStream(): OutputStream = EMPTY_STREAM
    override fun getErrorStream(): InputStream = EMPTY_INPUT
    override fun waitFor(): Int = 0
    override fun exitValue(): Int = 0
    override fun destroy() {
        runCatching { output.close() }
        // Closing the pipe does not end a command waiting for input (`cat` on an idle pad): end it.
        // By pid, not by name: a restart starts the same command again, which must survive.
        runCatching {
            val fds = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw("sh")
            fds[0].close()
            ParcelFileDescriptor.AutoCloseOutputStream(fds[1]).use { input ->
                val kill = if (pid != null) "kill $pid" else "pkill -f -x ${quoted(cmd.joinToString(" "))}"
                input.write("$kill\n".toByteArray())
            }
        }
    }

    companion object {
        private val EMPTY_STREAM = object : OutputStream() {
            override fun write(b: Int) = Unit
        }
        private val EMPTY_INPUT = ByteArrayInputStream(ByteArray(0))

        fun start(cmd: Array<String>): Process = ShellProcess(cmd)

        private fun quoted(arg: String) = "'" + arg.replace("'", "'\\''") + "'"
    }
}
