package com.kinou.gameassist.engine

import kotlin.math.roundToInt

/**
 * "PS5 controller mode" (test version): how the engine's raw inputs become the events of a virtual
 * DualSense, laid out like the kernel's hid-playstation driver, which is what Android's
 * Vendor_054c_Product_0ce6.kl expects. Pure Kotlin, no Android: see [VirtualDualSense] for the device.
 *
 * Events are flat (type, code, value) triples, as the `uinput` shell command takes them.
 */
object DualSenseMapping {
    const val VENDOR_ID = 0x054c
    const val PRODUCT_ID = 0x0ce6
    const val NAME = "Sony Interactive Entertainment Wireless Controller"

    /**
     * Physical location of the virtual pad (`location:` in `getevent -pi`, `Phys=` in /proc):
     * [LinuxInputReader] skips the device that has it, so OpenMapper never reads its own pad back.
     */
    const val PORT = "openmapper-uinput-dualsense"

    // linux/input-event-codes.h
    const val EV_SYN = 0
    const val EV_KEY = 1
    const val EV_ABS = 3
    const val BTN_SOUTH = 0x130 // Cross
    const val BTN_EAST = 0x131 // Circle
    const val BTN_NORTH = 0x133 // Triangle
    const val BTN_WEST = 0x134 // Square
    const val BTN_TL = 0x136
    const val BTN_TR = 0x137
    const val BTN_TL2 = 0x138
    const val BTN_TR2 = 0x139
    const val BTN_SELECT = 0x13a // Create
    const val BTN_START = 0x13b // Options
    const val BTN_MODE = 0x13c // PS
    const val BTN_THUMBL = 0x13d
    const val BTN_THUMBR = 0x13e
    const val ABS_X = 0x00
    const val ABS_Y = 0x01
    const val ABS_Z = 0x02 // L2
    const val ABS_RX = 0x03
    const val ABS_RY = 0x04
    const val ABS_RZ = 0x05 // R2
    const val ABS_HAT0X = 0x10
    const val ABS_HAT0Y = 0x11

    const val STICK_CENTER = 128
    const val AXIS_MAX = 255

    /** Engine button names, as Android names them (BUTTON_X is the left face button, BUTTON_Y the top one). */
    val BUTTON_CODES = mapOf(
        "BUTTON_A" to BTN_SOUTH,
        "BUTTON_B" to BTN_EAST,
        "BUTTON_X" to BTN_WEST,
        "BUTTON_Y" to BTN_NORTH,
        "BUTTON_L1" to BTN_TL,
        "BUTTON_R1" to BTN_TR,
        "BUTTON_L2" to BTN_TL2,
        "BUTTON_R2" to BTN_TR2,
        "BUTTON_SELECT" to BTN_SELECT,
        "BUTTON_BACK" to BTN_SELECT,
        "BUTTON_START" to BTN_START,
        "BUTTON_MODE" to BTN_MODE,
        "BUTTON_THUMBL" to BTN_THUMBL,
        "BUTTON_THUMBR" to BTN_THUMBR
    )

    private val KEYS = listOf(
        BTN_SOUTH, BTN_EAST, BTN_NORTH, BTN_WEST, BTN_TL, BTN_TR, BTN_TL2, BTN_TR2,
        BTN_SELECT, BTN_START, BTN_MODE, BTN_THUMBL, BTN_THUMBR
    )
    private val STICKS = listOf(ABS_X, ABS_Y, ABS_RX, ABS_RY)

    /**
     * In PS5 controller mode a real PlayStation pad (DualSense, DualSense Edge, DualShock 4...) is
     * never grabbed, read or mapped: apps like Remote Play see it directly.
     */
    fun passesThrough(vendorId: Int?, ps5Mode: Boolean): Boolean = ps5Mode && vendorId == VENDOR_ID

    /** The virtual DualSense is only needed for a connected pad that isn't already a PlayStation one. */
    fun needsVirtualPad(gamepadVendorIds: Collection<Int>): Boolean = gamepadVendorIds.any { it != VENDOR_ID }

    /** -1..1 (up and left negative) to the DualSense 0..255, centre 128. Inverse of the reader's 8-bit normalization. */
    fun stickValue(v: Float): Int {
        if (v.isNaN()) return STICK_CENTER // roundToInt would throw, every frame
        val c = v.coerceIn(-1f, 1f)
        return STICK_CENTER + if (c > 0f) (c * 127f).roundToInt() else (c * 128f).roundToInt()
    }

    /** -1, 0 or 1 on a hat axis; both directions held count as none. */
    fun hatValue(negative: Boolean, positive: Boolean): Int = when {
        negative && !positive -> -1
        positive && !negative -> 1
        else -> 0
    }

    /**
     * Events for a button change. [held] is every engine button held after the change, which the
     * D-pad needs: its hat axis carries both directions. Null for buttons a DualSense doesn't have
     * (back paddles), and for a release while another held button still holds the same key.
     */
    fun buttonEvents(name: String, down: Boolean, held: Set<String>): IntArray? {
        val v = if (down) 1 else 0
        return when (name) {
            "DPAD_UP", "DPAD_DOWN" -> intArrayOf(EV_ABS, ABS_HAT0Y, hatValue("DPAD_UP" in held, "DPAD_DOWN" in held))
            "DPAD_LEFT", "DPAD_RIGHT" -> intArrayOf(EV_ABS, ABS_HAT0X, hatValue("DPAD_LEFT" in held, "DPAD_RIGHT" in held))
            // The engine only knows the triggers pulled or not: full or nothing, with the digital button
            "BUTTON_L2" -> intArrayOf(EV_KEY, BTN_TL2, v, EV_ABS, ABS_Z, if (down) AXIS_MAX else 0)
            "BUTTON_R2" -> intArrayOf(EV_KEY, BTN_TR2, v, EV_ABS, ABS_RZ, if (down) AXIS_MAX else 0)
            else -> BUTTON_CODES[name]?.let { code ->
                // BUTTON_SELECT and BUTTON_BACK share Create: it stays down while either is held
                if (!down && held.any { BUTTON_CODES[it] == code }) null else intArrayOf(EV_KEY, code, v)
            }
        }
    }

    /**
     * Is this Android input device the virtual DualSense OpenMapper just plugged in? A real DualSense
     * has the same ids but another name ("DualSense Wireless Controller"): it must never be taken
     * for ours, or the engine would grab the real pad and replay it on a pad that doesn't exist.
     */
    fun isOurVirtualPad(vendorId: Int, productId: Int, name: String?): Boolean =
        vendorId == VENDOR_ID && productId == PRODUCT_ID && name == NAME

    /** Both sticks, left on ABS_X / ABS_Y and right on ABS_RX / ABS_RY. */
    fun stickEvents(lx: Float, ly: Float, rx: Float, ry: Float): IntArray = intArrayOf(
        EV_ABS, ABS_X, stickValue(lx),
        EV_ABS, ABS_Y, stickValue(ly),
        EV_ABS, ABS_RX, stickValue(rx),
        EV_ABS, ABS_RY, stickValue(ry)
    )

    /** Everything released and centred. */
    fun neutralEvents(): IntArray =
        KEYS.flatMap { listOf(EV_KEY, it, 0) }.toIntArray() +
            stickEvents(0f, 0f, 0f, 0f) +
            intArrayOf(EV_ABS, ABS_Z, 0, EV_ABS, ABS_RZ, 0, EV_ABS, ABS_HAT0X, 0, EV_ABS, ABS_HAT0Y, 0)

    /** The `uinput -` command that plugs the virtual DualSense in. */
    fun registerJson(): String {
        val axes = STICKS.map { Triple(it, 0, AXIS_MAX) } +
            listOf(ABS_Z, ABS_RZ).map { Triple(it, 0, AXIS_MAX) } +
            listOf(ABS_HAT0X, ABS_HAT0Y).map { Triple(it, -1, 1) }
        val absInfo = axes.joinToString(",") { (code, min, max) ->
            val value = if (code in STICKS) STICK_CENTER else 0
            """{"code":$code,"info":{"value":$value,"minimum":$min,"maximum":$max,"fuzz":0,"flat":0,"resolution":0}}"""
        }
        return """{"id":1,"command":"register","name":"$NAME","vid":$VENDOR_ID,"pid":$PRODUCT_ID,"bus":"usb","port":"$PORT",""" +
            """"configuration":[{"type":100,"data":[$EV_KEY,$EV_ABS]},{"type":101,"data":[${KEYS.joinToString(",")}]},""" +
            """{"type":103,"data":[${axes.joinToString(",") { it.first.toString() }}]}],"abs_info":[$absInfo]}"""
    }

    /** The `uinput -` command that sends [events] followed by a sync. */
    fun injectJson(events: IntArray): String =
        """{"id":1,"command":"inject","events":[${(events + intArrayOf(EV_SYN, 0, 0)).joinToString(",")}]}"""
}
