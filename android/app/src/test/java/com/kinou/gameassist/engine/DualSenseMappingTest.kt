package com.kinou.gameassist.engine

import com.kinou.gameassist.data.model.GameSettings
import com.kinou.gameassist.engine.DualSenseMapping.ABS_HAT0X
import com.kinou.gameassist.engine.DualSenseMapping.ABS_HAT0Y
import com.kinou.gameassist.engine.DualSenseMapping.ABS_RX
import com.kinou.gameassist.engine.DualSenseMapping.ABS_RY
import com.kinou.gameassist.engine.DualSenseMapping.ABS_RZ
import com.kinou.gameassist.engine.DualSenseMapping.ABS_X
import com.kinou.gameassist.engine.DualSenseMapping.ABS_Y
import com.kinou.gameassist.engine.DualSenseMapping.ABS_Z
import com.kinou.gameassist.engine.DualSenseMapping.EV_ABS
import com.kinou.gameassist.engine.DualSenseMapping.EV_KEY
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** PS5 controller mode (test version): the engine's raw inputs become the right DualSense events. */
class DualSenseMappingTest {

    private fun press(name: String, held: Set<String> = setOf(name)) = DualSenseMapping.buttonEvents(name, true, held)
    private fun release(name: String, held: Set<String> = emptySet()) = DualSenseMapping.buttonEvents(name, false, held)

    @Test
    fun everyFaceAndShoulderButtonPressesItsHidPlaystationKey() {
        // linux/input-event-codes.h, as hid-playstation reports a DualSense
        val expected = mapOf(
            "BUTTON_A" to 0x130, // BTN_SOUTH, Cross
            "BUTTON_B" to 0x131, // BTN_EAST, Circle
            "BUTTON_Y" to 0x133, // BTN_NORTH, Triangle
            "BUTTON_X" to 0x134, // BTN_WEST, Square
            "BUTTON_L1" to 0x136, // BTN_TL
            "BUTTON_R1" to 0x137, // BTN_TR
            "BUTTON_SELECT" to 0x13a, // Create
            "BUTTON_BACK" to 0x13a,
            "BUTTON_START" to 0x13b, // Options
            "BUTTON_MODE" to 0x13c, // PS
            "BUTTON_THUMBL" to 0x13d,
            "BUTTON_THUMBR" to 0x13e
        )
        expected.forEach { (name, code) ->
            assertArrayEquals(name, intArrayOf(EV_KEY, code, 1), press(name))
            assertArrayEquals(name, intArrayOf(EV_KEY, code, 0), release(name))
        }
    }

    @Test
    fun theTriggersPressTheirButtonAndPullTheAxisAllTheWay() {
        assertArrayEquals(intArrayOf(EV_KEY, 0x138, 1, EV_ABS, ABS_Z, 255), press("BUTTON_L2"))
        assertArrayEquals(intArrayOf(EV_KEY, 0x138, 0, EV_ABS, ABS_Z, 0), release("BUTTON_L2"))
        assertArrayEquals(intArrayOf(EV_KEY, 0x139, 1, EV_ABS, ABS_RZ, 255), press("BUTTON_R2"))
        assertArrayEquals(intArrayOf(EV_KEY, 0x139, 0, EV_ABS, ABS_RZ, 0), release("BUTTON_R2"))
    }

    @Test
    fun theDpadIsAHat() {
        assertArrayEquals(intArrayOf(EV_ABS, ABS_HAT0Y, -1), press("DPAD_UP"))
        assertArrayEquals(intArrayOf(EV_ABS, ABS_HAT0Y, 1), press("DPAD_DOWN"))
        assertArrayEquals(intArrayOf(EV_ABS, ABS_HAT0X, -1), press("DPAD_LEFT"))
        assertArrayEquals(intArrayOf(EV_ABS, ABS_HAT0X, 1), press("DPAD_RIGHT"))
        assertArrayEquals(intArrayOf(EV_ABS, ABS_HAT0Y, 0), release("DPAD_UP"))
        assertArrayEquals(intArrayOf(EV_ABS, ABS_HAT0X, 0), release("DPAD_RIGHT"))
    }

    @Test
    fun releasingOneDpadDirectionKeepsTheOtherOneHeld() {
        // Rolling from up to down: up released while down is still held
        assertArrayEquals(intArrayOf(EV_ABS, ABS_HAT0Y, 1), release("DPAD_UP", held = setOf("DPAD_DOWN")))
        // Diagonal up-left: pressing left does not touch the vertical axis
        assertArrayEquals(intArrayOf(EV_ABS, ABS_HAT0X, -1), press("DPAD_LEFT", held = setOf("DPAD_UP", "DPAD_LEFT")))
    }

    @Test
    fun buttonsADualSenseDoesNotHaveAreDropped() {
        assertNull(press("BUTTON_PADDLE1"))
        assertNull(press("SOMETHING_ELSE"))
    }

    @Test
    fun sticksGoFrom0To255CentredOn128() {
        assertEquals(128, DualSenseMapping.stickValue(0f))
        assertEquals(0, DualSenseMapping.stickValue(-1f))
        assertEquals(255, DualSenseMapping.stickValue(1f))
        assertEquals(64, DualSenseMapping.stickValue(-0.5f))
        assertEquals(192, DualSenseMapping.stickValue(0.5f)) // 128 + 63.5 rounded
        assertEquals("clamped", 0, DualSenseMapping.stickValue(-3f))
        assertEquals("clamped", 255, DualSenseMapping.stickValue(3f))
        assertEquals("NaN must not throw every frame", 128, DualSenseMapping.stickValue(Float.NaN))
    }

    @Test
    fun aStickValueSurvivesTheTripBackThroughTheReader() {
        for (v in listOf(-1f, -0.5f, -0.25f, 0f, 0.3f, 0.75f, 1f)) {
            val back = BinaryInputParser.normalizeStick(DualSenseMapping.stickValue(v).toLong(), StickRangeMode.UNSIGNED_8BIT)
            assertEquals("$v", v, back, 0.01f)
        }
    }

    @Test
    fun theSticksUseTheHidPlaystationAxes() {
        assertArrayEquals(
            intArrayOf(EV_ABS, ABS_X, 0, EV_ABS, ABS_Y, 255, EV_ABS, ABS_RX, 128, EV_ABS, ABS_RY, 64),
            DualSenseMapping.stickEvents(-1f, 1f, 0f, -0.5f)
        )
        assertEquals(listOf(0, 1, 3, 4), listOf(ABS_X, ABS_Y, ABS_RX, ABS_RY))
        assertEquals(listOf(2, 5, 16, 17), listOf(ABS_Z, ABS_RZ, ABS_HAT0X, ABS_HAT0Y))
    }

    @Test
    fun neutralReleasesEveryKeyAndCentresEveryAxis() {
        val events = DualSenseMapping.neutralEvents().toList().chunked(3)
        assertTrue(events.filter { it[0] == EV_KEY }.all { it[2] == 0 })
        assertEquals(13, events.count { it[0] == EV_KEY })
        val axes = events.filter { it[0] == EV_ABS }.associate { it[1] to it[2] }
        assertEquals(mapOf(ABS_X to 128, ABS_Y to 128, ABS_RX to 128, ABS_RY to 128, ABS_Z to 0, ABS_RZ to 0, ABS_HAT0X to 0, ABS_HAT0Y to 0), axes)
    }

    @Test
    fun theRegisterCommandIntroducesAUsbDualSense() {
        val json = Json.parseToJsonElement(DualSenseMapping.registerJson()).jsonObject
        assertEquals("register", json["command"]!!.jsonPrimitive.content)
        assertEquals("Sony Interactive Entertainment Wireless Controller", json["name"]!!.jsonPrimitive.content)
        assertEquals(0x054c, json["vid"]!!.jsonPrimitive.int)
        assertEquals(0x0ce6, json["pid"]!!.jsonPrimitive.int)
        assertEquals("usb", json["bus"]!!.jsonPrimitive.content)

        val config = json["configuration"]!!.jsonArray.associate {
            it.jsonObject["type"]!!.jsonPrimitive.int to it.jsonObject["data"]!!.jsonArray.map { d -> d.jsonPrimitive.int }
        }
        assertEquals("UI_SET_EVBIT", listOf(EV_KEY, EV_ABS), config[100])
        assertEquals(
            "UI_SET_KEYBIT",
            listOf(0x130, 0x131, 0x133, 0x134, 0x136, 0x137, 0x138, 0x139, 0x13a, 0x13b, 0x13c, 0x13d, 0x13e).sorted(),
            config[101]!!.sorted()
        )
        assertEquals("UI_SET_ABSBIT", listOf(0, 1, 2, 3, 4, 5, 16, 17), config[103]!!.sorted())

        val abs = json["abs_info"]!!.jsonArray.associate {
            val info = it.jsonObject["info"]!!.jsonObject
            it.jsonObject["code"]!!.jsonPrimitive.int to listOf("value", "minimum", "maximum").map { k -> info[k]!!.jsonPrimitive.int }
        }
        listOf(ABS_X, ABS_Y, ABS_RX, ABS_RY).forEach { assertEquals("stick $it", listOf(128, 0, 255), abs[it]) }
        listOf(ABS_Z, ABS_RZ).forEach { assertEquals("trigger $it", listOf(0, 0, 255), abs[it]) }
        listOf(ABS_HAT0X, ABS_HAT0Y).forEach { assertEquals("hat $it", listOf(0, -1, 1), abs[it]) }
    }

    @Test
    fun theInjectCommandEndsWithASync() {
        val json = Json.parseToJsonElement(DualSenseMapping.injectJson(intArrayOf(EV_KEY, 0x130, 1))).jsonObject
        assertEquals("inject", json["command"]!!.jsonPrimitive.content)
        assertEquals(listOf(EV_KEY, 0x130, 1, 0, 0, 0), json["events"]!!.jsonArray.map { it.jsonPrimitive.int })
    }

    @Test
    fun openMapperNeverReadsItsOwnVirtualPadBack() {
        fun block(location: String) = """add device 7: /dev/input/event12
  bus:      0003
  vendor    054c
  product   0ce6
  version   0000
  name:     "${DualSenseMapping.NAME}"
  location: "$location"
  id:       ""
  version:  1.0.1
  events:
    KEY (0001): 0130  0131  0133  0134  0136  0137  0138  0139  013a  013b  013c  013d  013e
    ABS (0003): 0000  : value 128, min 0, max 255, fuzz 0, flat 0, resolution 0
                0001  : value 128, min 0, max 255, fuzz 0, flat 0, resolution 0
                0003  : value 128, min 0, max 255, fuzz 0, flat 0, resolution 0
                0004  : value 128, min 0, max 255, fuzz 0, flat 0, resolution 0
"""
        assertNull("the virtual DualSense", LinuxInputReader.parseGamepadNodeInfo(block(DualSenseMapping.PORT)))
        assertNotNull("a real DualSense with the same name", LinuxInputReader.parseGamepadNodeInfo(block("usb-xhci-hcd.0-1/input3")))
    }

    @Test
    fun aRealPlayStationPadIsLeftAloneInPs5Mode() {
        // DualSense, DualSense Edge, DualShock 4: whatever the product, Sony's vendor id decides
        assertTrue(DualSenseMapping.passesThrough(0x054c, ps5Mode = true))
        assertFalse("mode off: read and mapped as usual", DualSenseMapping.passesThrough(0x054c, ps5Mode = false))
        assertFalse("Xbox", DualSenseMapping.passesThrough(0x045e, ps5Mode = true))
        assertFalse("unknown vendor", DualSenseMapping.passesThrough(null, ps5Mode = true))
    }

    @Test
    fun createStaysDownWhileSelectOrBackIsStillHeld() {
        val select = DualSenseMapping.BTN_SELECT
        // SELECT and BACK both press Create: releasing one while the other is held sends nothing
        assertNull(DualSenseMapping.buttonEvents("BUTTON_BACK", false, setOf("BUTTON_SELECT")))
        assertNull(DualSenseMapping.buttonEvents("BUTTON_SELECT", false, setOf("BUTTON_BACK", "BUTTON_A")))
        // The last one released lets go of Create
        assertArrayEquals(intArrayOf(EV_KEY, select, 0), DualSenseMapping.buttonEvents("BUTTON_SELECT", false, emptySet()))
        assertArrayEquals(intArrayOf(EV_KEY, select, 0), DualSenseMapping.buttonEvents("BUTTON_BACK", false, setOf("BUTTON_A")))
        // Other buttons are untouched by it
        assertArrayEquals(intArrayOf(EV_KEY, DualSenseMapping.BTN_SOUTH, 0), DualSenseMapping.buttonEvents("BUTTON_A", false, setOf("BUTTON_SELECT")))
    }

    @Test
    fun onlyOurOwnVirtualPadCountsAsRegistered() {
        val vid = DualSenseMapping.VENDOR_ID
        val pid = DualSenseMapping.PRODUCT_ID
        assertTrue("ours", DualSenseMapping.isOurVirtualPad(vid, pid, DualSenseMapping.NAME))
        // A real DualSense plugged in during the wait must not pass for ours
        assertFalse("real DualSense, Bluetooth", DualSenseMapping.isOurVirtualPad(vid, pid, "DualSense Wireless Controller"))
        assertFalse("real DualSense, USB", DualSenseMapping.isOurVirtualPad(vid, pid, "Sony Interactive Entertainment DualSense Wireless Controller"))
        assertFalse("no name", DualSenseMapping.isOurVirtualPad(vid, pid, null))
        assertFalse("DualShock 4 v2", DualSenseMapping.isOurVirtualPad(vid, 0x09cc, DualSenseMapping.NAME))
        assertFalse("other vendor", DualSenseMapping.isOurVirtualPad(0x045e, pid, DualSenseMapping.NAME))
    }

    @Test
    fun theVirtualPadIsOnlyNeededForANonPlayStationPad() {
        assertFalse("a real DualSense alone", DualSenseMapping.needsVirtualPad(listOf(0x054c)))
        assertFalse("no controller", DualSenseMapping.needsVirtualPad(emptyList()))
        assertTrue("an Xbox pad", DualSenseMapping.needsVirtualPad(listOf(0x045e)))
        assertTrue("an Xbox pad next to a DualSense", DualSenseMapping.needsVirtualPad(listOf(0x054c, 0x045e)))
    }

    @Test
    fun theReaderKnowsEachPadsVendor() {
        val getevent = """add device 3: /dev/input/event5
  bus:      0003
  vendor    054c
  product   0ce6
  version   8111
  name:     "Sony Interactive Entertainment DualSense Wireless Controller"
  location: "usb-xhci-hcd.0-1/input3"
  events:
    KEY (0001): 0130  0131  0133  0134
"""
        assertEquals(0x054c, LinuxInputReader.parseGamepadNodeInfo(getevent)!!.vendorId)
        // Any uinput pad gets a "uinput:..." location: only OpenMapper's own one is skipped
        val uinputXbox = """add device 1: /dev/input/event13
  bus:      0003
  vendor    045e
  product   028e
  version   0001
  name:     "OM Test Xbox 360 Controller"
  location: "uinput:1:1118:654"
  id:       ""
  version:  1.0.1
  events:
    KEY (0001): 0130  0131
    ABS (0003): 0000  : value 0, min -32768, max 32767, fuzz 0, flat 0, resolution 0
"""
        assertEquals(0x045e, LinuxInputReader.parseGamepadNodeInfo(uinputXbox)!!.vendorId)
        val proc = """I: Bus=0003 Vendor=045e Product=02ea Version=0301
N: Name="Microsoft X-Box One S pad"
H: Handlers=event7 js0
B: EV=1b
"""
        assertEquals(0x045e, LinuxInputReader.parseGamepadNodeInfo(proc)!!.vendorId)
    }

    @Test
    fun theModeIsOffByDefaultSavedInTheProfileAndTakesTheController() {
        assertFalse(GameSettings().ps5ControllerMode)
        val json = Json { encodeDefaults = true }
        val saved = json.encodeToString(GameSettings.serializer(), GameSettings(ps5ControllerMode = true))
        assertTrue(json.decodeFromString(GameSettings.serializer(), saved).ps5ControllerMode)

        assertTrue("pad plugged: the game must not also get the real pad", GamepadEngine.exclusiveWanted(setting = false, ps5PadPlugged = true, suspended = false))
        assertFalse("setting on but no virtual pad: touches, real pad left to the game", GamepadEngine.exclusiveWanted(setting = false, ps5PadPlugged = false, suspended = false))
        assertTrue("the user's own grab still applies", GamepadEngine.exclusiveWanted(setting = true, ps5PadPlugged = false, suspended = false))
        assertFalse("HUD editor open", GamepadEngine.exclusiveWanted(setting = false, ps5PadPlugged = true, suspended = true))
        assertFalse(GamepadEngine.exclusiveWanted(setting = false, ps5PadPlugged = false, suspended = false))
    }
}
