package com.kinou.gameassist.e2e.input

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kinou.gameassist.data.diagnostics.DiagnosticsReporter
import com.kinou.gameassist.e2e.waitFor
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The bug report names a plugged-in controller with its vendor and product ids. */
@RunWith(AndroidJUnit4::class)
class BugReportControllerE2eTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var pad: VirtualGamepad? = null

    @After
    fun unplug() {
        pad?.close()
    }

    @Test
    fun theReportShowsWhichChipANoBrandPadUses() {
        val model = VirtualGamepad.Model.USB_JOYSTICK
        pad = VirtualGamepad(model)

        var report = ""
        waitFor("the pad in the report") {
            report = DiagnosticsReporter.collect(context, null, userNote = "").format()
            model.deviceName in report
        }
        assertTrue(report, report.contains("- ${model.deviceName} (0079:0006) - "))
    }
}
