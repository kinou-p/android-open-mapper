package com.kinou.gameassist.e2e.input

import android.content.Context
import android.hardware.input.InputManager
import android.os.ParcelFileDescriptor
import android.view.InputDevice
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kinou.gameassist.data.model.GameSettings
import com.kinou.gameassist.e2e.E2eRig
import com.kinou.gameassist.e2e.Profiles
import com.kinou.gameassist.e2e.waitFor
import com.kinou.gameassist.engine.DualSenseMapping
import com.kinou.gameassist.engine.VirtualDualSense
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * PS5 controller mode (test version): with the profile setting on, the engine plugs in a virtual
 * DualSense, takes the real (here: virtual Xbox) pad exclusively and replays its presses on the
 * DualSense, which Android lists with Sony's ids like a real one.
 */
@RunWith(AndroidJUnit4::class)
class Ps5ControllerModeE2eTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val context = instrumentation.targetContext
    private val inputManager = context.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val apk = context.applicationInfo.sourceDir

    private val shizukuSpawner = VirtualDualSense.processSpawner
    private var pad: VirtualGamepad? = null
    private var rig: E2eRig? = null
    private val toClose = mutableListOf<ParcelFileDescriptor>()

    /** `uinput -` needs a writable stdin, which [com.kinou.gameassist.e2e.ShellProcess] doesn't give. */
    private class RwShellProcess(cmd: Array<String>) : Process() {
        private val fds = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw(cmd.joinToString(" "))
        private val output = ParcelFileDescriptor.AutoCloseInputStream(fds[0])
        private val input = ParcelFileDescriptor.AutoCloseOutputStream(fds[1])

        override fun getInputStream(): InputStream = output
        override fun getOutputStream(): OutputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() {
            runCatching { input.close() }
            runCatching { output.close() }
        }
    }

    @Before
    fun useUiAutomationForUinput() {
        VirtualDualSense.processSpawner = { cmd -> RwShellProcess(cmd) }
    }

    @After
    fun cleanUp() {
        rig?.close()
        pad?.close()
        VirtualDualSense.processSpawner = shizukuSpawner
        shell("pkill -f getevent")
        toClose.forEach { runCatching { it.close() } }
    }

    private fun shell(cmd: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(cmd)).use { it.readBytes().decodeToString() }

    private fun dualSense(): InputDevice? = inputManager.inputDeviceIds.toList()
        .mapNotNull { inputManager.getInputDevice(it) }
        .firstOrNull { it.vendorId == DualSenseMapping.VENDOR_ID && it.productId == DualSenseMapping.PRODUCT_ID && it.name == DualSenseMapping.NAME }

    /** The kernel node of OpenMapper's DualSense: the one at its own location. */
    private fun dualSenseNode(): String? = shell("getevent -p").split("add device")
        .firstOrNull { "\"${DualSenseMapping.PORT}\"" in it }
        ?.let { Regex("""(/dev/input/event\d+)""").find(it)?.groupValues?.get(1) }

    /** Every line `getevent -q` prints for [node], collected in the background. */
    private fun listen(node: String): List<String> {
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val pfd = automation.executeShellCommand("getevent -q $node")
        toClose += pfd
        Thread {
            runCatching { ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().forEachLine { lines += it.trim() } }
        }.apply { isDaemon = true; start() }
        return lines
    }

    @Test
    fun aPressOnTheRealPadComesOutOfAVirtualDualSense() {
        val xbox = VirtualGamepad(VirtualGamepad.Model.XBOX).also { pad = it }
        val profile = Profiles.profile("ps5", emptyList(), settings = GameSettings(ps5ControllerMode = true))
        val engine = E2eRig(profile, readController = true).also { rig = it }.engine

        waitFor("Android to list a DualSense") { dualSense() != null }
        val device = dualSense()!!
        assertEquals(InputDevice.SOURCE_GAMEPAD, device.sources and InputDevice.SOURCE_GAMEPAD)

        var node: String? = null
        waitFor("the DualSense node") { dualSenseNode()?.also { node = it } != null }
        waitFor("the real pad taken exclusively") { engine.linuxReader.exclusiveApkPath == apk }
        waitFor("OpenMapper to read the real pad") { shell("ps -A -o ARGS").lines().any { xbox.node in it && "getevent" !in it } }

        val events = listen(node!!)
        Thread.sleep(500) // getevent start-up
        xbox.press(VirtualGamepad.BTN_SOUTH)
        waitFor("Cross pressed on the DualSense") { synchronized(events) { events.any { it.endsWith("0001 0130 00000001") } } }
        xbox.release(VirtualGamepad.BTN_SOUTH)
        waitFor("Cross released on the DualSense") { synchronized(events) { events.any { it.endsWith("0001 0130 00000000") } } }

        xbox.leftStick(-1f, 0f)
        waitFor("the left stick pushed all the way left") { synchronized(events) { events.any { it.endsWith("0003 0000 00000000") } } }
        assertTrue(engine.virtualPad != null)
    }
}
