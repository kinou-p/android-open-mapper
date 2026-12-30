package com.kinou.gameassist.e2e.input

import android.content.Context
import android.hardware.input.InputManager
import android.os.ParcelFileDescriptor
import android.view.InputDevice
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kinou.gameassist.data.model.ButtonMode
import com.kinou.gameassist.data.model.GameSettings
import com.kinou.gameassist.data.model.JoystickConfig
import com.kinou.gameassist.e2e.E2eRig
import com.kinou.gameassist.e2e.GameE2eTest
import com.kinou.gameassist.e2e.Profiles
import com.kinou.gameassist.e2e.assertStays
import com.kinou.gameassist.e2e.games.TapGameActivity
import com.kinou.gameassist.e2e.games.TapGameView
import com.kinou.gameassist.e2e.games.TapLayout
import com.kinou.gameassist.e2e.waitFor
import com.kinou.gameassist.engine.DualSenseMapping
import com.kinou.gameassist.engine.VirtualDualSense
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * PS5 controller mode (test version): with the profile setting on, the engine plugs in a virtual
 * DualSense, takes the real (here: virtual Xbox) pad exclusively and replays its presses on the
 * DualSense, which Android lists with Sony's ids like a real one. And the real controller never
 * goes dead: no virtual pad, or a lost one, means normal touch mapping without the grab; a real
 * PlayStation pad is left alone.
 */
@RunWith(AndroidJUnit4::class)
class Ps5ControllerModeE2eTest : GameE2eTest<TapGameActivity, TapGameView>(TapGameActivity::class.java) {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val context = instrumentation.targetContext
    private val inputManager = context.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val apk = context.applicationInfo.sourceDir

    private val shizukuSpawner = VirtualDualSense.processSpawner
    private var pad: VirtualGamepad? = null
    private val toClose = mutableListOf<ParcelFileDescriptor>()

    /** Every `uinput -` the engine started, newest last. */
    private val uinputs = Collections.synchronizedList(mutableListOf<RwShellProcess>())

    /** `uinput -` needs a writable stdin, which [com.kinou.gameassist.e2e.ShellProcess] doesn't give. */
    private class RwShellProcess(cmd: Array<String>) : Process() {
        private val fds = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw(cmd.joinToString(" "))
        private val output = ParcelFileDescriptor.AutoCloseInputStream(fds[0])
        private val input = ParcelFileDescriptor.AutoCloseOutputStream(fds[1])

        override fun getInputStream(): InputStream = output
        override fun getOutputStream(): OutputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        // Can't tell through UiAutomation: "still running", the device check decides
        override fun exitValue(): Int = throw IllegalThreadStateException()
        override fun destroy() {
            runCatching { input.close() }
            runCatching { output.close() }
        }
    }

    /** A `uinput` that has already exited (no /dev/uinput access): it says so, like a real Process. */
    private class ExitedProcess : Process() {
        @Volatile var endedAt = 0L // when the engine gave up on it and tore it down
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) = Unit // the register command, sent before the exit is noticed
        }
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 1
        override fun exitValue(): Int = 1
        override fun destroy() {
            if (endedAt == 0L) endedAt = System.currentTimeMillis()
        }
    }

    @Before
    fun useUiAutomationForUinput() {
        VirtualDualSense.processSpawner = { cmd -> RwShellProcess(cmd).also { uinputs += it } }
    }

    @After
    fun cleanUp() {
        pad?.close()
        VirtualDualSense.processSpawner = shizukuSpawner
        shell("pkill -f getevent")
        toClose.forEach { runCatching { it.close() } }
    }

    private fun shell(cmd: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(cmd)).use { it.readBytes().decodeToString() }

    private fun devicesWithIds(vendor: Int, product: Int): List<InputDevice> = inputManager.inputDeviceIds.toList()
        .mapNotNull { inputManager.getInputDevice(it) }
        .filter { it.vendorId == vendor && it.productId == product }

    private fun dualSense(): InputDevice? = devicesWithIds(DualSenseMapping.VENDOR_ID, DualSenseMapping.PRODUCT_ID)
        .firstOrNull { it.name == DualSenseMapping.NAME }

    /** The kernel node of OpenMapper's DualSense: the one at its own location. */
    private fun dualSenseNode(): String? = shell("getevent -pi").split("add device")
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

    private fun List<String>.has(suffix: String) = synchronized(this) { any { it.endsWith(suffix) } }

    private fun openMapperReads(node: String) = shell("ps -A -o ARGS").lines().any { node in it && "getevent" !in it }

    // R2 counts as fire and keeps a finger on the stick: off, so only the button taps show
    private val noKeepAlive = JoystickConfig(enabled = true, centerX = 0.15f, centerY = 0.70f, radius = 0.12f, raaKeepAlive = false)

    /** PS5 mode on, A mapped to the first cell, read through the real /dev/input reader. */
    private fun startPs5Mode(model: VirtualGamepad.Model): Pair<VirtualGamepad, E2eRig> {
        val plugged = VirtualGamepad(model).also { pad = it }
        val a = Profiles.button("a", "BUTTON_A", TapLayout.cellX(0), TapLayout.cellY(0), ButtonMode.TAP)
        val profile = Profiles.profile("ps5", listOf(a), settings = GameSettings(ps5ControllerMode = true), joystick = noKeepAlive)
        return plugged to startEngine(profile, readController = true)
    }

    @Test
    fun aPressOnTheRealPadComesOutOfAVirtualDualSense() {
        val (xbox, rig) = startPs5Mode(VirtualGamepad.Model.XBOX)

        waitFor("Android to list a DualSense") { dualSense() != null }
        assertEquals(InputDevice.SOURCE_GAMEPAD, dualSense()!!.sources and InputDevice.SOURCE_GAMEPAD)

        var node: String? = null
        waitFor("the DualSense node") { dualSenseNode()?.also { node = it } != null }
        waitFor("the real pad taken exclusively") { rig.engine.linuxReader.exclusiveApkPath == apk }
        waitFor("OpenMapper to read the real pad") { openMapperReads(xbox.node) }
        // The grabbing reader is listed before app_process has started reading: a press sent now
        // would be lost. A stick nudge the engine sees proves it reads.
        var nudge = 0.5f
        waitFor("the engine to see the real pad") {
            nudge = if (nudge == 0.5f) 0.7f else 0.5f // a new value each time: the kernel drops repeats
            xbox.leftStick(nudge, 0f)
            Thread.sleep(100)
            rig.engine.lx > 0.4f
        }
        xbox.leftStick(0f, 0f)
        waitFor("the stick back in the centre") { rig.engine.lx == 0f }

        val events = listen(node!!)
        Thread.sleep(500) // getevent start-up
        xbox.press(VirtualGamepad.BTN_SOUTH)
        waitFor("Cross pressed on the DualSense") { events.has("0001 0130 00000001") }
        xbox.release(VirtualGamepad.BTN_SOUTH)
        waitFor("Cross released on the DualSense") { events.has("0001 0130 00000000") }

        xbox.leftStick(-1f, 0f)
        waitFor("the left stick pushed all the way left") { events.has("0003 0000 00000000") }
        assertEquals("no touches while the DualSense plays", emptyList<Int>(), game.snapshotState().taps)
    }

    /** No grab, normal reading with `cat`, and A taps the game: the controller works as without the mode. */
    private fun assertTheRealPadStillTapsTheGame(xbox: VirtualGamepad, rig: E2eRig) {
        xbox.waitUntilReadByOpenMapper() // read with `cat`: not grabbed
        assertNull("not grabbed", rig.engine.linuxReader.exclusiveApkPath)
        assertNull(rig.engine.virtualPad)
        waitFor("a tap after the press") {
            xbox.tap(VirtualGamepad.BTN_SOUTH)
            Thread.sleep(300)
            game.snapshotState().taps.isNotEmpty()
        }
        assertEquals(0, game.snapshotState().taps.first())
    }

    @Test
    fun whenUinputCannotStartTheRealPadStillTapsTheGame() {
        VirtualDualSense.processSpawner = { null } // no Shizuku / uinput missing
        val (xbox, rig) = startPs5Mode(VirtualGamepad.Model.XBOX)
        assertTheRealPadStillTapsTheGame(xbox, rig)
        assertNull("no DualSense", dualSense())
    }

    @Test
    fun whenUinputExitsAtOnceTheRealPadStillTapsTheGame() {
        // A process that ends right away, like `uinput` without access to /dev/uinput
        val uinput = ExitedProcess()
        var spawnedAt = 0L
        VirtualDualSense.processSpawner = { spawnedAt = System.currentTimeMillis(); uinput }
        val (xbox, rig) = startPs5Mode(VirtualGamepad.Model.XBOX)
        waitFor("the engine to give up on uinput") { uinput.endedAt != 0L }
        // Seen as exited at once, not after the 3 s wait for a DualSense that never comes
        assertTrue("gave up after ${uinput.endedAt - spawnedAt} ms", uinput.endedAt - spawnedAt < 1_500)
        assertTheRealPadStillTapsTheGame(xbox, rig)
        assertNull("no DualSense", dualSense())
    }

    @Test
    fun whenUinputDiesMidSessionTheRealPadGoesBackToTouches() {
        val (xbox, rig) = startPs5Mode(VirtualGamepad.Model.XBOX)
        waitFor("Android to list a DualSense") { dualSense() != null }
        waitFor("the real pad taken exclusively") { rig.engine.linuxReader.exclusiveApkPath == apk }

        uinputs.last().destroy() // uinput's stdin closes: it exits and unplugs the DualSense
        waitFor("the DualSense gone") { dualSense() == null }

        // The next input finds the pad dead: the engine lets go of the real pad and maps to touches again
        xbox.tap(VirtualGamepad.BTN_SOUTH)
        waitFor("the grab released", timeoutMs = 5_000) {
            rig.engine.virtualPad == null && rig.engine.linuxReader.exclusiveApkPath == null
        }
        assertTheRealPadStillTapsTheGame(xbox, rig)
    }

    @Test
    fun aRealPlayStationPadIsLeftAloneInPs5Mode() {
        val spawned = uinputs.size
        val (dualSensePad, rig) = startPs5Mode(VirtualGamepad.Model.DUALSENSE)
        val sonyIds = { devicesWithIds(VirtualGamepad.Model.DUALSENSE.vid, VirtualGamepad.Model.DUALSENSE.pid).size }

        assertStays("no second DualSense, no grab, OpenMapper not reading the pad", forMs = 3_000) {
            sonyIds() == 1 && uinputs.size == spawned &&
                rig.engine.virtualPad == null && rig.engine.linuxReader.exclusiveApkPath == null &&
                !openMapperReads(dualSensePad.node)
        }

        // Its key events reach Android's input as usual: nobody holds the node
        val events = listen(dualSensePad.node)
        Thread.sleep(500) // getevent start-up
        dualSensePad.tap(VirtualGamepad.BTN_SOUTH)
        waitFor("Cross from the real pad") { events.has("0001 0130 00000001") }
        assertStays("passed through, not mapped to a touch") { game.snapshotState().taps.isEmpty() }
    }
}
