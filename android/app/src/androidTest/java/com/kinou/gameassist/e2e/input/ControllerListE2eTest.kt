package com.kinou.gameassist.e2e.input

import android.view.InputDevice
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kinou.gameassist.data.model.GamepadDetector
import com.kinou.gameassist.engine.GamepadKeys
import com.kinou.gameassist.e2e.waitFor
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Which plugged-in pads OpenMapper lists as controllers (Home screen, engine start). */
@RunWith(AndroidJUnit4::class)
class ControllerListE2eTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var pad: VirtualGamepad? = null

    @After
    fun unplug() {
        pad?.close()
    }

    @Test
    fun aCheapPadWithOneStickAndNumberedButtonsIsListedAsAPlainJoystick() {
        // No A button, no second stick, no hat: only numbered buttons tell it is a controller (issue #54)
        val model = VirtualGamepad.Model.BASIC_USB_JOYSTICK
        pad = VirtualGamepad(model)

        waitFor("the pad to be listed") { GamepadDetector.getConnectedGamepads(context).any { it.name == model.deviceName } }
        val device = GamepadDetector.getConnectedGamepads(context).first { it.name == model.deviceName }
        assertTrue("its numbered buttons are its face buttons", GamepadKeys.isPlainJoystick(InputDevice.getDevice(device.id)))
    }
}
