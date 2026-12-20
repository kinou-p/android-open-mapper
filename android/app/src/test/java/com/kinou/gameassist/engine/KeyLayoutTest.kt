package com.kinou.gameassist.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A cheap pad with its own Android key layout file must get the same button names from the raw
 * reader as from Android key events, or a button assigned in the editor is not the one pressed in
 * game (issue #54).
 */
class KeyLayoutTest {

    // Android's Vendor_0079_Product_0011.kl (DragonRise SNES-style USB pad)
    private val snesLayout = """
        # Copyright (C) 2015 The Android Open Source Project
        key 288 BUTTON_X
        key 289 BUTTON_A
        key 290 BUTTON_B
        key 291 BUTTON_Y
        key 292 BUTTON_L1
        key 293 BUTTON_R1
        key 297 BUTTON_START
        key 296 BUTTON_SELECT

        axis 0x00 HAT_X
        axis 0x01 HAT_Y
    """.trimIndent()

    private val snesKeys = (0x120..0x129).toSet()

    @Test
    fun aKeyLayoutFileGivesItsKeysAndAxes() {
        val layout = LinuxInputReader.parseKeyLayout(
            snesLayout + "\nkey usage 0x0c0067 POWER\naxis 0x05 split 0x7f LTRIGGER RTRIGGER\nkey 304   BUTTON_A   # trailing comment"
        )

        assertEquals("BUTTON_X", layout.keys[288])
        assertEquals("BUTTON_A", layout.keys[304])
        assertEquals(9, layout.keys.size)
        assertEquals(mapOf(0 to "HAT_X", 1 to "HAT_Y"), layout.axes)
    }

    @Test
    fun aSnesPadIsNamedFromItsOwnFileNotThePcOrder() {
        val names = LinuxInputReader.keyNamesFrom(LinuxInputReader.parseKeyLayout(snesLayout), snesKeys)

        assertEquals("BUTTON_X", names[0x120])
        assertEquals("BUTTON_A", names[0x121])
        assertEquals("BUTTON_B", names[0x122])
        assertEquals("BUTTON_Y", names[0x123])
        assertEquals("BUTTON_SELECT", names[0x128])
        assertEquals("BUTTON_START", names[0x129])
        assertNull("not in the file: Android ignores it too", names[0x126])
    }

    @Test
    fun aFileWithOnlyNumberedButtonsGivesThePlainJoystickNames() {
        val layout = LinuxInputReader.parseKeyLayout("key 288 BUTTON_1\nkey 289 BUTTON_2\nkey 290 BUTTON_3")

        val names = LinuxInputReader.keyNamesFrom(layout, setOf(288, 289, 290))

        assertEquals(mapOf(288 to "BUTTON_Y", 289 to "BUTTON_B", 290 to "BUTTON_A"), names)
    }

    @Test
    fun numberedButtonsOfAPadWithAnAButtonStayPaddles() {
        val layout = LinuxInputReader.parseKeyLayout("key 304 BUTTON_A\nkey 704 BUTTON_1")

        assertEquals("BUTTON_PADDLE1", LinuxInputReader.keyNamesFrom(layout, setOf(304, 704))[704])
    }

    @Test
    fun stickAxesTheFileCallsAHatAreTheDpad() {
        assertEquals(
            mapOf(0 to AxisTarget.HAT_X, 1 to AxisTarget.HAT_Y),
            LinuxInputReader.hatAxesFrom(LinuxInputReader.parseKeyLayout(snesLayout))
        )
    }

    @Test
    fun theDeviceIdsComeFromGeteventInfo() {
        val info = """
            add device 1: /dev/input/event9
              bus:      0003
              vendor    0079
              product   0011
              version   0110
              name:     "usb gamepad"
              location: "usb-xhci-hcd.0.auto-1/input0"
              version:  1.0.1
        """.trimIndent()

        assertEquals(Triple("0079", "0011", "0110"), LinuxInputReader.parseDeviceIds(info))
        assertNull(LinuxInputReader.parseDeviceIds("add device 1: /dev/input/event9"))
    }

    @Test
    fun keyLayoutFilesAreTriedInAndroidsOrder() {
        val paths = LinuxInputReader.keyLayoutCandidates("0079", "0011", "0110")

        assertEquals("/product/usr/keylayout/Vendor_0079_Product_0011_Version_0110.kl", paths.first())
        assertEquals("/data/system/devices/keylayout/Vendor_0079_Product_0011.kl", paths.last())
        assertTrue(paths.indexOf("/system/usr/keylayout/Vendor_0079_Product_0011_Version_0110.kl") <
            paths.indexOf("/product/usr/keylayout/Vendor_0079_Product_0011.kl"))
        assertEquals("no version file when the version is 0", 6, LinuxInputReader.keyLayoutCandidates("0079", "0011", "0000").size)
    }

    @Test
    fun everyLabelGivesTheNameOfItsAndroidKey() {
        listOf(true, false).forEach { plain ->
            assertEquals("BUTTON_X", GamepadKeys.labelToButtonName("BUTTON_X", plain))
            assertEquals("DPAD_LEFT", GamepadKeys.labelToButtonName("DPAD_LEFT", plain))
            assertNull(GamepadKeys.labelToButtonName("POWER", plain))
        }
        assertEquals("BUTTON_A", GamepadKeys.labelToButtonName("BUTTON_3", plainJoystick = true))
        assertEquals("BUTTON_PADDLE3", GamepadKeys.labelToButtonName("BUTTON_3", plainJoystick = false))
    }
}
