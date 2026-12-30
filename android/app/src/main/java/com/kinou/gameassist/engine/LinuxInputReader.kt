package com.kinou.gameassist.engine

import android.os.Build
import com.kinou.gameassist.util.AppLog
import kotlinx.coroutines.*
import rikka.shizuku.Shizuku
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads physical controller events directly from the Linux Kernel (/dev/input/event*)
 * via Shizuku elevated shell privileges (UID 2000).
 * 
 * Features:
 * - Direct raw binary streaming (`struct input_event` 24-byte / 16-byte) with 0 GC overhead.
 * - Zero-allocation ASCII hex parser fallback for `getevent -q`.
 * - Multi-controller axis normalization and trigger handling.
 */
class LinuxInputReader(
    private val engine: GamepadEngine,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "Input"

        // linux/input-event-codes.h
        private const val ABS_Z = 0x02
        private const val ABS_RX = 0x03
        private const val ABS_RY = 0x04
        private const val ABS_RZ = 0x05
        private const val ABS_GAS = 0x09
        private const val ABS_BRAKE = 0x0a

        private val VENDOR_REGEX = Regex("""(?:Vendor=|\bvendor\s+)([0-9a-fA-F]{4})""")

        private val ABS_CODE_REGEX = Regex("""\b([0-9a-fA-F]{4})\s*:\s*value""")
        private val KEY_CODE_REGEX = Regex("""\b([0-9a-fA-F]{4})\b""")
        private val NEXT_EVENT_TYPE = Regex("""[A-Z]+ \(00[0-9a-fA-F]{2}\):|input props""")

        private val PROC_KEY_BITMASK = Regex("""B: KEY=([0-9a-fA-F ]+)""")

        /** Where Android looks for a device's key layout file, in its order. */
        private val KEYLAYOUT_DIRS = listOf(
            "/product/usr/keylayout", "/system_ext/usr/keylayout", "/odm/usr/keylayout",
            "/vendor/usr/keylayout", "/system/usr/keylayout", "/data/system/devices/keylayout"
        )

        /**
         * A plain joystick's own Android key layout file (e.g. Vendor_0079_Product_0011.kl), or null when
         * Android uses Generic.kl for it, whose numbering [GamepadKeys.JOYSTICK_BUTTONS] follows. The
         * shell cannot read the device ids in sysfs, so they come from `getevent -i`.
         */
        private fun readDeviceKeyLayout(nodePath: String): String? {
            val ids = runShell(arrayOf("getevent", "-i", nodePath))?.let(::parseDeviceIds) ?: return null
            val paths = keyLayoutCandidates(ids)
            val script = "for f in ${paths.joinToString(" ")}; do [ -f \$f ] && { cat \$f; exit 0; }; done"
            return runShell(arrayOf("sh", "-c", script))?.takeIf { it.isNotBlank() }
        }

        private fun runShell(cmd: Array<String>): String? {
            val proc = spawnShizukuProcess(cmd) ?: return null
            return try {
                readProcessWithTimeout(proc)
            } finally {
                closeProcessQuietly(proc)
            }
        }

        private val DEVICE_ID_REGEX = Regex("""^\s*(vendor|product|version)\s+([0-9a-fA-F]{4})\s*$""", RegexOption.MULTILINE)

        private val DEVICE_NAME_REGEX = Regex("""^\s*name:\s*"(.*)"\s*$""", RegexOption.MULTILINE)
        private val NOT_IN_FILE_NAME = Regex("""[^A-Za-z0-9_.-]""")

        /** A device as `getevent -i` describes it, ids as lowercase hex like Android's file names. */
        internal data class DeviceIds(val vendor: String, val product: String, val version: String, val name: String)

        internal fun parseDeviceIds(text: String): DeviceIds? {
            val ids = DEVICE_ID_REGEX.findAll(text).associate { it.groupValues[1] to it.groupValues[2].lowercase() }
            val name = DEVICE_NAME_REGEX.find(text)?.groupValues?.get(1).orEmpty()
            return DeviceIds(ids["vendor"] ?: return null, ids["product"] ?: return null, ids["version"] ?: "0000", name)
        }

        /**
         * The key layout files Android tries for a device, in its order (InputDevice.cpp): with the version
         * (unless 0), then without, when the ids are known; then the device name, with every character
         * other than a letter, digit, '-', '_' or '.' turned into '_'. Quoted for the shell.
         */
        internal fun keyLayoutCandidates(ids: DeviceIds): List<String> {
            val hasIds = ids.vendor != "0000" && ids.product != "0000"
            val names = listOfNotNull(
                "Vendor_${ids.vendor}_Product_${ids.product}_Version_${ids.version}".takeIf { hasIds && ids.version != "0000" },
                "Vendor_${ids.vendor}_Product_${ids.product}".takeIf { hasIds },
                ids.name.replace(NOT_IN_FILE_NAME, "_").takeIf { it.isNotEmpty() }
            )
            return names.flatMap { name -> KEYLAYOUT_DIRS.map { "'$it/$name.kl'" } }
        }

        /** A plain joystick that has its own key layout file names its buttons (and maybe its D-pad axes) from it. */
        private fun withDeviceKeyLayout(info: GamepadNodeInfo): GamepadNodeInfo {
            val layout = try {
                readDeviceKeyLayout(info.nodePath)?.let(::parseKeyLayout)
            } catch (_: Exception) {
                null
            } ?: return info
            return info.copy(keyNames = keyNamesFrom(layout, info.keyCodes), hatAxes = hatAxesFrom(layout))
        }

        /** The `key` and `axis` lines of an Android key layout file: `key 288 BUTTON_X`, `axis 0x00 HAT_X`. */
        internal class KeyLayout(val keys: Map<Int, String>, val axes: Map<Int, LayoutAxis>)

        /** One `axis` line: `axis 0x01 HAT_Y`, or `axis 0x01 invert HAT_Y`. */
        internal data class LayoutAxis(val name: String, val inverted: Boolean = false)

        internal fun parseKeyLayout(text: String): KeyLayout {
            fun code(s: String) = if (s.startsWith("0x")) s.substring(2).toIntOrNull(16) else s.toIntOrNull()
            val keys = mutableMapOf<Int, String>()
            val axes = mutableMapOf<Int, LayoutAxis>()
            text.lineSequence().map { it.substringBefore('#').trim().split(Regex("""\s+""")) }.forEach { t ->
                when {
                    // `key usage 0x0c0067 ...` (HID usages) are not scan codes; `axis 0x05 split ...` is not handled
                    t.size >= 3 && t[0] == "key" && t[1] != "usage" -> code(t[1])?.let { keys[it] = t[2] }
                    t.size == 3 && t[0] == "axis" -> code(t[1])?.let { axes[it] = LayoutAxis(t[2]) }
                    t.size == 4 && t[0] == "axis" && t[2] == "invert" -> code(t[1])?.let { axes[it] = LayoutAxis(t[3], inverted = true) }
                }
            }
            return KeyLayout(keys, axes)
        }

        /**
         * Button names for the scan codes of [layout], the same Android key events give: a pad whose
         * buttons include none labelled BUTTON_A is a plain joystick for both (see [GamepadKeys.isPlainJoystick]).
         * Null when it names none of the node's scan codes (e.g. only `key usage` lines): the default names stay.
         */
        internal fun keyNamesFrom(layout: KeyLayout, nodeKeyCodes: Set<Int>): Map<Int, String>? {
            val plain = layout.keys.none { (code, label) -> label == "BUTTON_A" && code in nodeKeyCodes }
            return layout.keys.mapNotNull { (code, label) -> GamepadKeys.labelToButtonName(label, plain)?.let { code to it } }.toMap()
                .takeIf { names -> names.keys.any { it in nodeKeyCodes } }
        }

        /** Axes the layout turns into a D-pad, e.g. a SNES-style pad whose D-pad is ABS_X / ABS_Y. */
        internal fun hatAxesFrom(layout: KeyLayout): Map<Int, LayoutAxis> =
            layout.axes.filterValues { it.name == "HAT_X" || it.name == "HAT_Y" }

        /**
         * -1, 0 or 1 for a D-pad axis, from its own reported range (a real hat is -1..1, a stick-axis
         * D-pad 0..255): the node-wide stick range would misread one or the other.
         */
        internal fun hatDirection(rawValue: Long, range: LongRange?, fallback: StickRangeMode, inverted: Boolean): Long {
            val v = if (range != null && range.last > range.first) {
                val center = (range.first + range.last) / 2.0
                ((rawValue - center) / ((range.last - range.first) / 2.0)).toFloat()
            } else {
                BinaryInputParser.normalizeStick(rawValue, fallback)
            }
            val direction = if (v < -0.5f) -1L else if (v > 0.5f) 1L else 0L
            return if (inverted) -direction else direction
        }

        /**
         * KEY codes of one device: listed by `getevent -p` (`KEY (0001): 0120  0121  0122`), or the
         * `B: KEY=fff00000000 0 0 0 0` bitmask of `/proc/bus/input/devices`, written in kernel
         * longs of [kernelWordBits] bits, highest first.
         */
        internal fun parseKeyCodes(block: String, kernelWordBits: Int = 64): Set<Int> {
            val keySection = block.substringAfter("KEY (0001):", missingDelimiterValue = "")
            if (keySection.isNotEmpty()) {
                return KEY_CODE_REGEX.findAll(keySection.split(NEXT_EVENT_TYPE)[0]).mapNotNull { it.groupValues[1].toIntOrNull(16) }.toSet()
            }
            val words = PROC_KEY_BITMASK.find(block)?.groupValues?.get(1)?.trim()?.split(' ') ?: return emptySet()
            return words.reversed().flatMapIndexed { i, word ->
                val bits = word.toULongOrNull(16) ?: 0uL
                (0 until kernelWordBits).filter { (bits shr it) and 1uL == 1uL }.map { i * kernelWordBits + it }
            }.toSet()
        }

        internal fun isKernel64Bit(): Boolean {
            return try {
                val arch = System.getProperty("os.arch") ?: ""
                arch.contains("64") || android.os.Process.is64Bit()
            } catch (e: Exception) {
                true
            }
        }

        /**
         * ABS axis codes listed by `getevent -p` for one device, e.g. `0005  : value 128, min 0, max 255`.
         * Empty for `/proc/bus/input/devices` blocks, which only carry a bitmask.
         */
        internal fun parseAbsCodes(block: String): Set<Int> {
            val absSection = block.substringAfter("ABS (0003):", missingDelimiterValue = "")
            if (absSection.isEmpty()) return emptySet()
            return ABS_CODE_REGEX.findAll(absSection)
                .mapNotNull { it.groupValues[1].toIntOrNull(16) }
                .toSet()
        }

        private val absNames = mapOf(
            0x00 to "ABS_X", 0x01 to "ABS_Y", 0x02 to "ABS_Z",
            0x03 to "ABS_RX", 0x04 to "ABS_RY", 0x05 to "ABS_RZ",
            0x06 to "ABS_THROTTLE", 0x07 to "ABS_RUDDER", 0x08 to "ABS_WHEEL",
            0x09 to "ABS_GAS", 0x0a to "ABS_BRAKE", 0x10 to "ABS_HAT0X", 0x11 to "ABS_HAT0Y"
        )

        private val ABS_AXIS_LINE = Regex("""^([0-9a-fA-F]{4})\s*:\s*(value\b.*)$""")

        /**
         * The raw `ABS (0003)` axis lines of one `getevent -p` block, e.g.
         * `ABS_Z (0002): value 128, min 0, max 255, flat 15, fuzz 0`. One entry per axis, used by the
         * bug report so a remote reader can see exactly which axes a pad exposes and their ranges.
         * Empty for `/proc/bus/input/devices` blocks, which only carry a bitmask.
         */
        internal fun parseAbsAxisLines(block: String): List<String> {
            val absSection = block.substringAfter("ABS (0003):", missingDelimiterValue = "")
            if (absSection.isEmpty()) return emptyList()
            return absSection.lineSequence()
                .map { it.trim() }
                .mapNotNull { line ->
                    val m = ABS_AXIS_LINE.find(line) ?: return@mapNotNull null
                    val code = m.groupValues[1].toIntOrNull(16) ?: return@mapNotNull null
                    val name = absNames[code] ?: "ABS_${m.groupValues[1].lowercase()}"
                    "$name (${m.groupValues[1]}): ${m.groupValues[2]}"
                }
                .toList()
        }

        private val ABS_RANGE_LINE = Regex("""^([0-9a-fA-F]{4})\s*:\s*value\s*-?\d+\s*,\s*min\s*(-?\d+)\s*,\s*max\s*(-?\d+)""")

        /** Min..max of each `ABS_*` code of one `getevent -p` block; empty for `/proc/bus/input/devices`. */
        internal fun parseAbsRanges(block: String): Map<Int, LongRange> {
            val absSection = block.substringAfter("ABS (0003):", missingDelimiterValue = "")
            if (absSection.isEmpty()) return emptyMap()
            return absSection.lineSequence()
                .mapNotNull { ABS_RANGE_LINE.find(it.trim()) }
                .mapNotNull { m ->
                    val code = m.groupValues[1].toIntOrNull(16) ?: return@mapNotNull null
                    val min = m.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                    val max = m.groupValues[3].toLongOrNull() ?: return@mapNotNull null
                    code to (min..max)
                }
                .toMap()
        }

        /** How far a trigger must be pulled to count as pressed, when its range is known. */
        private const val TRIGGER_PULL_FRACTION = 0.2f

        /**
         * Is a trigger pulled? With the range the driver reports, a fifth of the travel: one value
         * can mean a full pull on one pad and a light touch on another (1023 is the end of an Xbox
         * One trigger on USB, 0..1023, but 3% of a 0..32767 trigger). Without it (no `getevent -p`),
         * the range is guessed per layout from the value.
         */
        internal fun isTriggerDown(rawValue: Long, layoutType: ControllerLayoutType, range: LongRange? = null): Boolean {
            if (range != null && range.last > range.first) {
                // Counted from zero on a signed axis: it may rest at its middle, so its minimum is not "released"
                val rest = if (range.first < 0L) 0L else range.first
                return rawValue - rest > (range.last - rest) * TRIGGER_PULL_FRACTION
            }
            return when (layoutType) {
                ControllerLayoutType.XBOX_BLUETOOTH -> {
                    // ABS_BRAKE / ABS_GAS: range 0..1023
                    rawValue > 200L
                }
                ControllerLayoutType.PLAYSTATION, ControllerLayoutType.PLAYSTATION_HID_DRIVER -> {
                    // 0..255
                    rawValue > 60L
                }
                ControllerLayoutType.XBOX_WIRED_USB -> {
                    // ABS_Z / ABS_RZ: range 0..32767 or 0..65535 or -32768..32767 or 0..255
                    when {
                        rawValue < 0L -> (rawValue + 32768L) > 8000L
                        rawValue > 32767L -> rawValue > 16000L // 0..65535
                        rawValue > 255L -> rawValue > 8000L    // 0..32767 (threshold 25% = ~8192)
                        else -> rawValue > 60L                 // 0..255
                    }
                }
                ControllerLayoutType.NINTENDO_SWITCH -> {
                    if (rawValue < 0L) (rawValue + 32768L) > 8000L
                    else if (rawValue > 255L) rawValue > 8000L
                    else rawValue > 60L
                }
                ControllerLayoutType.GENERIC_BLUETOOTH, ControllerLayoutType.GENERIC_USB, ControllerLayoutType.PLAIN_JOYSTICK -> {
                    when {
                        rawValue < 0L -> (rawValue + 32768L) > 8000L
                        rawValue > 32767L -> rawValue > 16000L
                        rawValue > 1023L -> rawValue > 8000L
                        rawValue > 255L -> rawValue > 250L
                        else -> rawValue > 60L
                    }
                }
            }
        }

        /**
         * What a raw `ABS_*` code drives for a given detected layout. Pure so the routing (the heart
         * of the right-stick mapping) is unit-testable without a live engine — see LinuxInputReaderTest.
         */
        internal fun axisTarget(layoutType: ControllerLayoutType, code: Int): AxisTarget =
            when (layoutType) {
                ControllerLayoutType.PLAYSTATION -> when (code) {
                    0x0000 -> AxisTarget.LEFT_X
                    0x0001 -> AxisTarget.LEFT_Y
                    0x0002 -> AxisTarget.RIGHT_X
                    0x0005 -> AxisTarget.RIGHT_Y
                    0x0003, 0x000a -> AxisTarget.TRIGGER_L2
                    0x0004, 0x0009 -> AxisTarget.TRIGGER_R2
                    0x0010 -> AxisTarget.HAT_X
                    0x0011 -> AxisTarget.HAT_Y
                    else -> AxisTarget.NONE
                }
                ControllerLayoutType.PLAYSTATION_HID_DRIVER -> when (code) {
                    0x0000 -> AxisTarget.LEFT_X
                    0x0001 -> AxisTarget.LEFT_Y
                    0x0003 -> AxisTarget.RIGHT_X
                    0x0004 -> AxisTarget.RIGHT_Y
                    0x0002 -> AxisTarget.TRIGGER_L2
                    0x0005 -> AxisTarget.TRIGGER_R2
                    0x0010 -> AxisTarget.HAT_X
                    0x0011 -> AxisTarget.HAT_Y
                    else -> AxisTarget.NONE
                }
                ControllerLayoutType.XBOX_BLUETOOTH -> when (code) {
                    0x0000 -> AxisTarget.LEFT_X
                    0x0001 -> AxisTarget.LEFT_Y
                    0x0002 -> AxisTarget.RIGHT_X
                    0x0005 -> AxisTarget.RIGHT_Y
                    0x000a, 0x0006 -> AxisTarget.TRIGGER_L2
                    0x0009, 0x0007 -> AxisTarget.TRIGGER_R2
                    0x0010 -> AxisTarget.HAT_X
                    0x0011 -> AxisTarget.HAT_Y
                    else -> AxisTarget.NONE
                }
                ControllerLayoutType.XBOX_WIRED_USB -> when (code) {
                    0x0000 -> AxisTarget.LEFT_X
                    0x0001 -> AxisTarget.LEFT_Y
                    0x0003 -> AxisTarget.RIGHT_X
                    0x0004 -> AxisTarget.RIGHT_Y
                    0x0002, 0x000a -> AxisTarget.TRIGGER_L2
                    0x0005, 0x0009 -> AxisTarget.TRIGGER_R2
                    0x0010 -> AxisTarget.HAT_X
                    0x0011 -> AxisTarget.HAT_Y
                    else -> AxisTarget.NONE
                }
                ControllerLayoutType.NINTENDO_SWITCH -> when (code) {
                    0x0000 -> AxisTarget.LEFT_X
                    0x0001 -> AxisTarget.LEFT_Y
                    0x0002, 0x0003 -> AxisTarget.RIGHT_X
                    0x0005, 0x0004 -> AxisTarget.RIGHT_Y
                    0x000a -> AxisTarget.TRIGGER_L2
                    0x0009 -> AxisTarget.TRIGGER_R2
                    0x0010 -> AxisTarget.HAT_X
                    0x0011 -> AxisTarget.HAT_Y
                    else -> AxisTarget.NONE
                }
                ControllerLayoutType.GENERIC_BLUETOOTH -> when (code) {
                    0x0000 -> AxisTarget.LEFT_X
                    0x0001 -> AxisTarget.LEFT_Y
                    0x0002 -> AxisTarget.RIGHT_X
                    0x0005 -> AxisTarget.RIGHT_Y
                    0x000a, 0x0003 -> AxisTarget.TRIGGER_L2
                    0x0009, 0x0004 -> AxisTarget.TRIGGER_R2
                    0x0010 -> AxisTarget.HAT_X
                    0x0011 -> AxisTarget.HAT_Y
                    else -> AxisTarget.NONE
                }
                ControllerLayoutType.PLAIN_JOYSTICK -> when (code) {
                    0x0000 -> AxisTarget.LEFT_X
                    0x0001 -> AxisTarget.LEFT_Y
                    0x0005 -> AxisTarget.RIGHT_X
                    0x0002 -> AxisTarget.RIGHT_Y
                    0x0010 -> AxisTarget.HAT_X
                    0x0011 -> AxisTarget.HAT_Y
                    else -> AxisTarget.NONE
                }
                ControllerLayoutType.GENERIC_USB -> when (code) {
                    0x0000 -> AxisTarget.LEFT_X
                    0x0001 -> AxisTarget.LEFT_Y
                    0x0003 -> AxisTarget.RIGHT_X
                    0x0004 -> AxisTarget.RIGHT_Y
                    0x0002, 0x000a -> AxisTarget.TRIGGER_L2
                    0x0005, 0x0009 -> AxisTarget.TRIGGER_R2
                    0x0010 -> AxisTarget.HAT_X
                    0x0011 -> AxisTarget.HAT_Y
                    else -> AxisTarget.NONE
                }
            }

        private val shizukuNewProcessMethod by lazy {
            try {
                val m = Shizuku::class.java.getDeclaredMethod(
                    "newProcess",
                    Array<String>::class.java,
                    Array<String>::class.java,
                    String::class.java
                )
                m.isAccessible = true
                m
            } catch (e: Exception) {
                null
            }
        }

        internal const val EXCLUSIVE_READER_CLASS = "com.kinou.gameassist.engine.ExclusiveInputReader"

        /**
         * How a controller node is read: `cat`, or the grabbing [ExclusiveInputReader] run from
         * [exclusiveApkPath]. CLASSPATH is set inside `sh -c` so app_process keeps the shell's
         * environment (an env array would replace it).
         */
        internal fun nodeReadCommand(nodePath: String, exclusiveApkPath: String?): Array<String> =
            // A quote would break the single-quoted sh arguments: read normally instead
            if (exclusiveApkPath == null || '\'' in exclusiveApkPath || '\'' in nodePath) arrayOf("cat", nodePath)
            else arrayOf("sh", "-c", "CLASSPATH='$exclusiveApkPath' exec /system/bin/app_process /system/bin $EXCLUSIVE_READER_CLASS '$nodePath'")

        /**
         * The grabbing reader ended while this reader is still current (it crashed, the ROM
         * blocked it, the class is missing...): its process death released the grab, so read the
         * node with `cat` instead. The worst case is today's behaviour, not a dead controller.
         */
        internal fun shouldFallBackToCat(exclusive: Boolean, stillCurrent: Boolean): Boolean =
            exclusive && stillCurrent

        /**
         * PS5 controller mode leaves this node alone: a PlayStation pad by its vendor id or, when
         * `getevent -pi` gave none, by its name (the same test that picks the PlayStation layout).
         */
        internal fun passesThrough(node: GamepadNodeInfo, passThroughSonyPads: Boolean): Boolean =
            passThroughSonyPads && when (node.vendorId) {
                null -> node.layoutType == ControllerLayoutType.PLAYSTATION || node.layoutType == ControllerLayoutType.PLAYSTATION_HID_DRIVER
                else -> DualSenseMapping.passesThrough(node.vendorId, true)
            }

        /**
         * No controller node to read: may the reader fall back to `getevent -q`? It reads every
         * device, so not when nodes were found (all passed through), nor in PS5 controller mode
         * while Android lists a PlayStation pad that node discovery missed.
         */
        internal fun mayReadEveryDevice(nodesFound: Boolean, passThroughSonyPads: Boolean, sonyPadListed: Boolean): Boolean =
            !nodesFound && !(passThroughSonyPads && sonyPadListed)

        /** The grabbing reader's stderr line for a refused EVIOCGRAB (see [ExclusiveInputReader]). */
        internal fun isGrabFailure(line: String): Boolean = line.startsWith("EVIOCGRAB failed")

        /**
         * Starts a command as the shell user. Shizuku in the app; the end-to-end tests start it
         * with UiAutomation instead, so a virtual gamepad goes through the real reader.
         */
        @Volatile
        internal var processSpawner: (Array<String>) -> Process? = { cmd ->
            shizukuNewProcessMethod?.invoke(null, cmd, null, null) as? Process
        }

        private fun spawnShizukuProcess(cmd: Array<String>): Process? {
            return try {
                processSpawner(cmd)
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }

        private fun closeProcessQuietly(proc: Process?, inStream: InputStream? = null) {
            try { inStream?.close() } catch (_: Exception) {}
            try { proc?.inputStream?.close() } catch (_: Exception) {}
            try { proc?.outputStream?.close() } catch (_: Exception) {}
            try { proc?.errorStream?.close() } catch (_: Exception) {}
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    proc?.destroyForcibly()
                    proc?.waitFor(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                } else {
                    proc?.destroy()
                }
            } catch (_: Exception) {}
        }

        /** Upper bound for reading a one-shot Shizuku command's output, so a stuck child can't hang us. */
        private const val PROCESS_READ_TIMEOUT_MS = 2000L

        /**
         * Reads a process' whole stdout with a timeout. On timeout the process is destroyed (which
         * unblocks the reader) and null is returned, so the caller can fall back instead of hanging.
         */
        private fun readProcessWithTimeout(proc: Process, timeoutMs: Long = PROCESS_READ_TIMEOUT_MS): String? {
            val out = StringBuilder()
            val reader = Thread({
                try {
                    proc.inputStream.bufferedReader().use { out.append(it.readText()) }
                } catch (_: Exception) {
                }
            }, "InputNodeRead")
            reader.isDaemon = true
            reader.start()
            reader.join(timeoutMs)
            if (reader.isAlive) {
                closeProcessQuietly(proc)
                return null
            }
            return out.toString()
        }

        /**
         * Enumerates the controller event nodes exactly as [LinuxInputReader] reads them at start:
         * `getevent -p` (primary), `/proc/bus/input/devices` (fallback) or a direct read. Used by the
         * bug report, which calls it off the main thread.
         */
        internal fun inspectNodes(): List<GamepadNodeInfo> = findGamepadEventNodes()

        private fun findGamepadEventNodes(): List<GamepadNodeInfo> {
            val nodes = mutableListOf<GamepadNodeInfo>()
            val seenPaths = mutableSetOf<String>()
            try {
                var content: String? = null

                // 1. Primary: Use `getevent -p` (UID 2000 ADB via Shizuku) which works reliably on all Android versions.
                // `-i` adds bus, vendor and location: PS5 controller mode needs the vendor (a real
                // PlayStation pad is left alone) and the location (its own virtual DualSense is skipped).
                try {
                    val proc = spawnShizukuProcess(arrayOf("getevent", "-pi"))
                    if (proc != null) {
                        try {
                            content = readProcessWithTimeout(proc)
                        } finally {
                            closeProcessQuietly(proc)
                        }
                    }
                } catch (_: Exception) {}

                // 2. Secondary fallback: `/proc/bus/input/devices` via Shizuku
                if (content.isNullOrBlank()) {
                    try {
                        val proc = spawnShizukuProcess(arrayOf("cat", "/proc/bus/input/devices"))
                        if (proc != null) {
                            try {
                                content = readProcessWithTimeout(proc)
                            } finally {
                                closeProcessQuietly(proc)
                            }
                        }
                    } catch (_: Exception) {}
                }

                // 3. Tertiary fallback: Direct file reading (for root environments)
                if (content.isNullOrBlank()) {
                    val f = File("/proc/bus/input/devices")
                    if (f.exists() && f.canRead()) {
                        content = f.readText()
                    }
                }

                if (!content.isNullOrBlank()) {
                    val blocks = if (content.contains("add device ")) {
                        content.split(Regex("""(?=add device \d+:)"""))
                    } else {
                        content.split("\n\n")
                    }

                    val kernelWordBits = if (isKernel64Bit()) 64 else 32
                    for (block in blocks) {
                        val info = parseGamepadNodeInfo(block, kernelWordBits)?.let { if (it.plainJoystick) withDeviceKeyLayout(it) else it }
                        if (info != null && seenPaths.add(info.nodePath)) {
                            nodes.add(info)
                        }
                    }
                }
            } catch (e: Exception) {
                // Silently fallback
            }
            return nodes
        }

        /**
         * The device info lines `getevent -pi` adds to `getevent -p` (bus, vendor, product, version,
         * location, id). Dropped before the name heuristics below, which were tuned on `-p`: every
         * `uinput` device has "uinput" in its location, which would hide the test pads and any
         * remapper's virtual pad.
         */
        private val GETEVENT_INFO_LINE = Regex("""^\s*(bus:|vendor\s|product\s|version[\s:]|location:|id:).*$""")

        internal fun parseGamepadNodeInfo(fullBlock: String, kernelWordBits: Int = 64): GamepadNodeInfo? {
            // OpenMapper's own virtual DualSense (PS5 controller mode): never read it back
            if (DualSenseMapping.PORT in fullBlock) return null
            val vendorId = VENDOR_REGEX.find(fullBlock)?.groupValues?.get(1)?.toIntOrNull(16)
            val block = fullBlock.lines().filterNot { GETEVENT_INFO_LINE.matches(it) }.joinToString("\n")

            val isVirtualOrInternal = block.contains("uinput", ignoreCase = true) ||
                                      block.contains("xiaomi", ignoreCase = true) ||
                                      block.contains("touchscreen", ignoreCase = true) ||
                                      block.contains("touch_dev", ignoreCase = true) ||
                                      block.contains("sensor", ignoreCase = true) ||
                                      block.contains("goodix", ignoreCase = true) ||
                                      block.contains("fts_ts", ignoreCase = true) ||
                                      block.contains("gpio-keys", ignoreCase = true) ||
                                      block.contains("gpio-keypad", ignoreCase = true) ||
                                      block.contains("keypad", ignoreCase = true) ||
                                      block.contains("kpd", ignoreCase = true) ||
                                      block.contains("pmic", ignoreCase = true) ||
                                      block.contains("snd-card", ignoreCase = true) ||
                                      block.contains("jack", ignoreCase = true) ||
                                      block.contains("headset", ignoreCase = true) ||
                                      // A DualShock 4's touchpad is its own node ("Wireless Controller Touchpad"),
                                      // whose ABS_X / ABS_Y would otherwise be read as the left stick
                                      block.contains("touchpad", ignoreCase = true) ||
                                      block.contains("INPUT_PROP_BUTTONPAD")

            if (isVirtualOrInternal) return null

            // Cheap no-brand USB pads are plain HID joysticks: buttons from BTN_TRIGGER (0x120) instead of
            // BTN_SOUTH (0x130), and the right stick on ABS_RZ (X) / ABS_Z (Y), see PLAIN_JOYSTICK (issue #54)
            val keyCodes = parseKeyCodes(block, kernelWordBits)
            val isPlainJoystick = keyCodes.any { it in 0x120..0x12f } && keyCodes.none { it in 0x130..0x13e }

            val isGamepad = isPlainJoystick ||
                            block.contains("gamepad", ignoreCase = true) ||
                            block.contains("controller", ignoreCase = true) ||
                            block.contains("joystick", ignoreCase = true) ||
                            block.contains("joypad", ignoreCase = true) ||
                            block.contains("dualsense", ignoreCase = true) ||
                            block.contains("dualshock", ignoreCase = true) ||
                            block.contains("xbox", ignoreCase = true) ||
                            block.contains("x-box", ignoreCase = true) ||
                            block.contains("pro controller", ignoreCase = true) ||
                            block.contains("switch", ignoreCase = true) ||
                            block.contains("8bitdo", ignoreCase = true) ||
                            block.contains("gamesir", ignoreCase = true) ||
                            block.contains("ipega", ignoreCase = true) ||
                            block.contains("scrcpy", ignoreCase = true) ||
                            Regex("""\bpad\b""", RegexOption.IGNORE_CASE).containsMatchIn(block) ||
                            block.contains("0130") || block.contains("BTN_GAMEPAD") || block.contains("BTN_SOUTH") ||
                            block.contains("EV=1b") || block.contains("EV=13")

            if (!isGamepad) return null

            val eventNode = Regex("""add device \d+:\s*(/dev/input/event\d+)""").find(block)?.groupValues?.get(1)
                ?: Regex("""Handlers=.*?(event\d+)""").find(block)?.let { "/dev/input/${it.groupValues[1]}" }
                ?: Regex("""(/dev/input/event\d+)""").find(block)?.groupValues?.get(1)
                ?: return null

            val nameMatch = Regex("""name:\s*"([^"]+)"""", RegexOption.IGNORE_CASE).find(block)
                ?: Regex("""N:\s*Name="([^"]+)"""", RegexOption.IGNORE_CASE).find(block)
            val devName = nameMatch?.groupValues?.get(1)?.trim() ?: "Gamepad"

            val absCodes = parseAbsCodes(block)
            val hasAbsGasOrBrake = ABS_GAS in absCodes || ABS_BRAKE in absCodes ||
                                   block.contains("ABS_GAS", ignoreCase = true) ||
                                   block.contains("ABS_BRAKE", ignoreCase = true)
            // Standard HID gamepads (e.g. "D3") put the right stick on ABS_Z / ABS_RZ and the triggers on
            // ABS_GAS / ABS_BRAKE, with no ABS_RX / ABS_RY at all. `getevent -p` does not print the bus, so
            // such a pad cannot be told apart from a wired Xbox-style pad (triggers on ABS_Z / ABS_RZ) by
            // its connection; the axes it actually has are what decides it.
            val hasRightStickOnZRz = hasAbsGasOrBrake &&
                                     ABS_Z in absCodes && ABS_RZ in absCodes &&
                                     ABS_RX !in absCodes && ABS_RY !in absCodes

            val isBluetooth = block.contains("Bus=0005", ignoreCase = true) ||
                              devName.contains("wireless", ignoreCase = true) ||
                              devName.contains("bluetooth", ignoreCase = true) ||
                              devName.contains("bt", ignoreCase = true)

            val vendorMatch = Regex("""Vendor=([0-9a-fA-F]+)""").find(block)
            val vendorHex = vendorMatch?.groupValues?.get(1)?.lowercase() ?: ""

            val isPlayStation = vendorHex == "054c" ||
                                devName.contains("sony", ignoreCase = true) ||
                                devName.contains("dualsense", ignoreCase = true) ||
                                devName.contains("dualshock", ignoreCase = true) ||
                                devName.contains("playstation", ignoreCase = true) ||
                                (devName.contains("wireless controller", ignoreCase = true) && !devName.contains("xbox", ignoreCase = true))

            val isSwitch = vendorHex == "057e" ||
                           devName.contains("nintendo", ignoreCase = true) ||
                           devName.contains("joy-con", ignoreCase = true) ||
                           devName.contains("switch", ignoreCase = true)

            val isXbox = vendorHex == "045e" ||
                         devName.contains("xbox", ignoreCase = true) ||
                         devName.contains("microsoft", ignoreCase = true) ||
                         devName.contains("x-box", ignoreCase = true)

            // Inspecter les métadonnées min/max du pilote noyau (disponible via getevent -p)
            val abs0Match = Regex("""(?:0000|ABS_X)\s*:\s*.*?\bmin\s*(-?\d+)\s*,\s*max\s*(-?\d+)""", RegexOption.IGNORE_CASE).find(block)
            val hardwareStickRange: StickRangeMode? = if (abs0Match != null) {
                val minVal = abs0Match.groupValues[1].toLongOrNull() ?: 0L
                val maxVal = abs0Match.groupValues[2].toLongOrNull() ?: 65535L
                when {
                    minVal < 0L -> StickRangeMode.SIGNED_16BIT
                    maxVal <= 255L -> StickRangeMode.UNSIGNED_8BIT
                    else -> StickRangeMode.UNSIGNED_16BIT
                }
            } else null

            // The kernel's hid-sony (>= 4.10) and hid-playstation drivers report the right stick on
            // ABS_RX / ABS_RY and the triggers on ABS_Z / ABS_RZ, unlike a DualShock read as a plain HID
            // device (right stick on ABS_Z / ABS_RZ). DualShock 4 clones take the same driver.
            //
            // KNOWN LIMITATION: `getevent -p` prints neither the bus nor the driver, and BOTH layouts
            // expose ABS_RX / ABS_RY, so this cannot actually tell a hid-sony pad from a plain-HID one.
            // It deliberately assumes hid-sony >= 4.10 (the common, current case); a DS4 on a pre-4.10
            // kernel (right stick on ABS_Z / ABS_RZ, triggers on ABS_RX / ABS_RY) would be misrouted.
            // Accepted tradeoff, pinned by testParseGamepadNodeInfo_DualShock4OnHidSonyDriver.
            val hasRightStickOnRxRy = ABS_RX in absCodes && ABS_RY in absCodes

            val layoutType: ControllerLayoutType = when {
                isPlayStation && hasRightStickOnRxRy -> ControllerLayoutType.PLAYSTATION_HID_DRIVER
                isPlayStation -> ControllerLayoutType.PLAYSTATION
                isSwitch -> ControllerLayoutType.NINTENDO_SWITCH
                isXbox && isBluetooth -> ControllerLayoutType.XBOX_BLUETOOTH
                isXbox && !isBluetooth -> ControllerLayoutType.XBOX_WIRED_USB
                isPlainJoystick -> ControllerLayoutType.PLAIN_JOYSTICK
                isBluetooth -> ControllerLayoutType.GENERIC_BLUETOOTH
                // GENERIC_BLUETOOTH already maps ABS_Z / ABS_RZ to the right stick and GAS / BRAKE to the triggers
                hasRightStickOnZRz -> ControllerLayoutType.GENERIC_BLUETOOTH
                hasAbsGasOrBrake -> ControllerLayoutType.GENERIC_USB
                else -> ControllerLayoutType.XBOX_WIRED_USB
            }

            val stickRange: StickRangeMode = hardwareStickRange ?: when (layoutType) {
                ControllerLayoutType.PLAYSTATION -> if (isBluetooth) StickRangeMode.UNSIGNED_8BIT else StickRangeMode.UNSIGNED_16BIT
                ControllerLayoutType.PLAYSTATION_HID_DRIVER -> StickRangeMode.UNSIGNED_8BIT
                ControllerLayoutType.NINTENDO_SWITCH -> StickRangeMode.SIGNED_16BIT
                ControllerLayoutType.XBOX_BLUETOOTH -> StickRangeMode.UNSIGNED_16BIT
                ControllerLayoutType.XBOX_WIRED_USB -> StickRangeMode.UNSIGNED_16BIT
                ControllerLayoutType.GENERIC_BLUETOOTH -> StickRangeMode.UNSIGNED_16BIT
                ControllerLayoutType.GENERIC_USB, ControllerLayoutType.PLAIN_JOYSTICK -> StickRangeMode.AUTO
            }

            return GamepadNodeInfo(
                nodePath = eventNode,
                name = devName,
                layoutType = layoutType,
                stickRange = stickRange,
                isBluetooth = isBluetooth,
                absAxes = parseAbsAxisLines(block),
                absRanges = parseAbsRanges(block),
                keyCodes = keyCodes,
                plainJoystick = isPlainJoystick,
                vendorId = vendorId
            )
        }
    }

    private val activeProcesses = mutableListOf<Process>()
    private val activeStreams = mutableListOf<InputStream>()
    private val childJobs = mutableListOf<Job>()
    private val processLock = Any()
    private val isStartingOrRunning = AtomicBoolean(false)
    @Volatile
    private var isRunning = false
    private var readerJob: Job? = null

    // Trigger states
    private val ltActive = AtomicBoolean(false)
    private val rtActive = AtomicBoolean(false)

    // DPad Hat states
    private val hatUp = AtomicBoolean(false)
    private val hatDown = AtomicBoolean(false)
    private val hatLeft = AtomicBoolean(false)
    private val hatRight = AtomicBoolean(false)

    /**
     * NOTE — suppression du nettoyage par `pkill -f 'cat /dev/input/event'` / `getevent -q`.
     *
     * L'ancien code exécutait `pkill -f` via le shell Shizuku (UID 2000), ce qui tuait
     * N'IMPORTE QUEL processus système dont la ligne de commande contenait cette chaîne
     * (autres apps lisant /dev/input, etc.) — un effet de bord critique.
     *
     * Les processus `cat`/`getevent` orphelins (session crashée sans stop()) se terminent
     * d'eux-mêmes : leur pipe de sortie est fermé à la mort de l'app, donc ils reçoivent
     * SIGPIPE à la prochaine écriture (prochain événement manette). S'ils restent bloqués
     * en lecture (manette au repos), ils n'occupent qu'un fd sur le device, sans bloquer
     * la réouverture par une nouvelle session. Aucun nettoyage agressif n'est donc requis.
     */

    /** Non-null: read the controllers exclusively (hidden from the game) with this APK's reader. */
    @Volatile var exclusiveApkPath: String? = null

    /** PS5 controller mode: PlayStation pads are not read at all (see [DualSenseMapping.passesThrough]). */
    @Volatile var passThroughSonyPads = false

    /** Bumped by [stop]: node readers started before it know they are stale. */
    @Volatile private var generation = 0

    /** Serializes start/stop/restart so a queued restart can't outlive the engine's stop. */
    private val lifecycleLock = Any()

    /**
     * The grabbing reader reports on stderr whether the grab worked; keep that in the app log, and
     * tell the engine when it failed (PS5 controller mode must not replay a pad the game still gets).
     */
    private fun logReaderMessages(proc: Process, node: String) {
        Thread({
            runCatching {
                proc.errorStream.bufferedReader().forEachLine {
                    AppLog.i(TAG, "exclusive $node: $it")
                    if (isGrabFailure(it)) engine.onExclusiveGrabFailed()
                }
            }
        }, "ExclusiveReaderLog").apply { isDaemon = true }.start()
    }

    fun start() {
        synchronized(lifecycleLock) { startLocked() }
    }

    /** True while the node readers are attached (so a stopped engine can be told apart). */
    internal fun isReaderRunning(): Boolean = isRunning

    private fun startLocked() {
        // A hotplug or Shizuku-reconnect restart can be queued while the engine stops: never
        // resurrect the reader behind its back, it would keep grabbing the controller.
        if (!engine.isEngineRunning) return
        if (!isStartingOrRunning.compareAndSet(false, true)) return
        // Captured now, not when the node readers get to run: a stop() in between makes them stale
        val gen = generation
        isRunning = true

        readerJob = scope.launch(Dispatchers.IO) {
            val currentJob = coroutineContext[Job]
            try {
                if (!isRunning) {
                    if (readerJob === currentJob) isStartingOrRunning.set(false)
                    return@launch
                }
                val allNodes = findGamepadEventNodes()
                // PS5 controller mode: a real PlayStation pad is left alone, Android and the game get it directly
                val passThrough = passThroughSonyPads
                val gamepadNodes = allNodes.filterNot { passesThrough(it, passThrough) }
                if (gamepadNodes.isEmpty() &&
                    !mayReadEveryDevice(allNodes.isNotEmpty(), passThrough, passThrough && engine.isSonyPadListed())
                ) {
                    // Only passed-through pads (or a PlayStation pad discovery missed): no fallback to
                    // `getevent -q`, which would read them anyway. Nothing to read; the next hotplug restarts the reader.
                    return@launch
                }
                if (!isRunning) {
                    if (readerJob === currentJob) isStartingOrRunning.set(false)
                    return@launch
                }
                val is64Bit = isKernel64Bit()
                if (!isRunning) {
                    if (readerJob === currentJob) isStartingOrRunning.set(false)
                    return@launch
                }

                if (gamepadNodes.isNotEmpty()) {
                    // Multi-node parallel streaming: captures buttons/sticks with per-device layout adaptation
                    var launchedCount = 0
                    for (nodeInfo in gamepadNodes) {
                        if (!isRunning) break
                        val child = launch(Dispatchers.IO) {
                            val myJob = coroutineContext[Job]
                            var apk = exclusiveApkPath
                            try {
                                while (true) {
                                    // A failed spawn means the Shizuku bridge itself is down: `cat`
                                    // goes through the same bridge, so falling back wouldn't help.
                                    // The next hotplug/reconnect restarts the reader instead.
                                    val proc = spawnShizukuProcess(nodeReadCommand(nodeInfo.nodePath, apk)) ?: return@launch
                                    val inStream = proc.inputStream
                                    synchronized(processLock) {
                                        // A restart may have begun while we were spawning: this reader is stale
                                        if (!isRunning || gen != generation) {
                                            closeProcessQuietly(proc, inStream)
                                            return@launch
                                        }
                                        activeProcesses.add(proc)
                                        activeStreams.add(inStream)
                                    }
                                    if (apk != null) logReaderMessages(proc, nodeInfo.nodePath)
                                    try {
                                        runBinaryStream(inStream, is64Bit, nodeInfo)
                                    } finally {
                                        synchronized(processLock) {
                                            activeProcesses.remove(proc)
                                            activeStreams.remove(inStream)
                                        }
                                        closeProcessQuietly(proc, inStream)
                                    }
                                    if (shouldFallBackToCat(apk != null, isRunning && gen == generation)) {
                                        AppLog.w(TAG, "exclusive reader for ${nodeInfo.nodePath} ended, reading it normally")
                                        apk = null
                                        continue
                                    }
                                    break
                                }
                            } finally {
                                synchronized(processLock) { childJobs.remove(myJob) }
                            }
                        }
                        synchronized(processLock) {
                            if (isRunning) {
                                childJobs.add(child)
                                launchedCount++
                            } else {
                                child.cancel()
                            }
                        }
                    }
                    if (launchedCount == 0 && isRunning) {
                        if (readerJob === currentJob) {
                            isRunning = false
                            isStartingOrRunning.set(false)
                        }
                    } else {
                        val jobsToWait = synchronized(processLock) { childJobs.toList() }
                        jobsToWait.joinAll()
                    }
                } else {
                    // Fallback to system getevent in quiet hex mode
                    val proc = spawnShizukuProcess(arrayOf("getevent", "-q"))
                    if (proc == null) {
                        if (readerJob === currentJob) {
                            isRunning = false
                            isStartingOrRunning.set(false)
                        }
                        return@launch
                    }
                    val inStream = proc.inputStream
                    val fallbackNode = GamepadNodeInfo(
                        nodePath = "getevent_fallback",
                        name = "Generic Fallback",
                        layoutType = ControllerLayoutType.GENERIC_BLUETOOTH,
                        stickRange = StickRangeMode.AUTO,
                        isBluetooth = true
                    )
                    synchronized(processLock) {
                        if (!isRunning) {
                            closeProcessQuietly(proc, inStream)
                            if (readerJob === currentJob) isStartingOrRunning.set(false)
                            return@launch
                        }
                        activeProcesses.add(proc)
                        activeStreams.add(inStream)
                    }
                    try {
                        runAsciiHexStream(inStream, fallbackNode)
                    } finally {
                        synchronized(processLock) {
                            activeProcesses.remove(proc)
                            activeStreams.remove(inStream)
                        }
                        closeProcessQuietly(proc, inStream)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (readerJob === currentJob) {
                    isStartingOrRunning.set(false)
                    isRunning = false
                }
                e.printStackTrace()
            } finally {
                if (readerJob === currentJob) {
                    isStartingOrRunning.set(false)
                    isRunning = false
                    engine.resetAllInputs()
                }
            }
        }
    }

    fun stop() {
        synchronized(lifecycleLock) { stopLocked() }
    }

    private fun stopLocked() {
        generation++
        isRunning = false
        readerJob?.cancel()
        synchronized(processLock) {
            for (job in childJobs) {
                job.cancel()
            }
            childJobs.clear()

            for (stream in activeStreams) {
                try {
                    stream.close()
                } catch (_: Exception) {}
            }
            activeStreams.clear()

            for (proc in activeProcesses) {
                closeProcessQuietly(proc)
            }
            activeProcesses.clear()
        }
        ltActive.set(false)
        rtActive.set(false)
        hatUp.set(false)
        hatDown.set(false)
        hatLeft.set(false)
        hatRight.set(false)
        isStartingOrRunning.set(false)
        engine.resetAllInputs()
    }

    /**
     * Redémarre proprement la lecture après une reconnexion Shizuku (les sous-processus
     * `cat` meurent avec le binder Shizuku). Appelé depuis OverlayService quand le statut
     * redevient RUNNING_AUTHORIZED alors que le moteur est toujours actif.
     */
    fun restart() {
        synchronized(lifecycleLock) {
            stopLocked()
            startLocked()
        }
    }

    /**
     * Reads direct binary `struct input_event` without any allocations.
     */
    private fun runBinaryStream(inStream: InputStream, is64Bit: Boolean, nodeInfo: GamepadNodeInfo) {
        val structSize = if (is64Bit) BinaryInputParser.STRUCT_SIZE_64 else BinaryInputParser.STRUCT_SIZE_32
        val buf = ByteArray(structSize)
        val rawEvent = BinaryInputParser.RawInputEvent()

        try {
            while (isRunning) {
                var bytesRead = 0
                while (bytesRead < structSize && isRunning) {
                    val count = inStream.read(buf, bytesRead, structSize - bytesRead)
                    if (count == -1) return
                    bytesRead += count
                }
                if (bytesRead == structSize && isRunning) {
                    val ok = if (is64Bit) {
                        BinaryInputParser.parseBinaryEvent64(buf, 0, rawEvent)
                    } else {
                        BinaryInputParser.parseBinaryEvent32(buf, 0, rawEvent)
                    }
                    if (ok) {
                        dispatchRawEvent(rawEvent, nodeInfo)
                    }
                }
            }
        } catch (_: java.io.IOException) {
            // Normal termination when stream is closed by stop()
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            try { inStream.close() } catch (_: Exception) {}
        }
    }

    /**
     * Reads `getevent -q` ASCII hex stream with ZERO String or Regex allocations.
     */
    private fun runAsciiHexStream(inStream: InputStream, nodeInfo: GamepadNodeInfo) {
        val readBuffer = ByteArray(4096)
        val lineBuffer = ByteArray(256)
        var linePos = 0
        val rawEvent = BinaryInputParser.RawInputEvent()

        try {
            while (isRunning) {
                val count = inStream.read(readBuffer)
                if (count == -1) break

                for (i in 0 until count) {
                    val b = readBuffer[i]
                    if (b == '\n'.code.toByte()) {
                        if (linePos > 0) {
                            if (BinaryInputParser.parseAsciiHexLine(lineBuffer, 0, linePos, rawEvent)) {
                                dispatchRawEvent(rawEvent, nodeInfo)
                            }
                            linePos = 0
                        }
                    } else {
                        if (linePos < lineBuffer.size) {
                            lineBuffer[linePos++] = b
                        } else {
                            // Reset if line is anomalously long
                            linePos = 0
                        }
                    }
                }
            }
        } catch (_: java.io.IOException) {
            // Normal termination when stream is closed by stop()
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            try { inStream.close() } catch (_: Exception) {}
        }
    }

    /**
     * Dispatches parsed raw events to GamepadEngine with minimal branching.
     */
    private fun dispatchRawEvent(event: BinaryInputParser.RawInputEvent, nodeInfo: GamepadNodeInfo) {
        when (event.type) {
            // EV_KEY (0x0001): Buttons
            BinaryInputParser.EV_KEY -> {
                val btnName = (if (nodeInfo.keyNames != null) nodeInfo.keyNames[event.code]
                               else BinaryInputParser.evKeyToButtonName(event.code, nodeInfo.layoutType)) ?: return
                if (event.value == 1L) {
                    engine.onRawButtonDown(btnName)
                } else if (event.value == 0L) {
                    engine.onRawButtonUp(btnName)
                }
            }

            // EV_ABS (0x0003): Sticks, Triggers, D-Pad
            BinaryInputParser.EV_ABS -> {
                handleAbsoluteAxis(nodeInfo, event.code, event.value)
            }
        }
    }

    private fun handleAbsoluteAxis(nodeInfo: GamepadNodeInfo, code: Int, rawValue: Long) {
        if (nodeInfo.stickRange == StickRangeMode.AUTO) {
            if (rawValue > 32767L) {
                nodeInfo.stickRange = StickRangeMode.UNSIGNED_16BIT
            } else if (rawValue < 0L) {
                nodeInfo.stickRange = StickRangeMode.SIGNED_16BIT
            }
        }

        nodeInfo.hatAxes[code]?.let { hat ->
            // An axis its key layout calls HAT_X / HAT_Y (e.g. a D-pad on ABS_X / ABS_Y)
            val direction = LinuxInputReader.hatDirection(rawValue, nodeInfo.absRanges[code], nodeInfo.stickRange, hat.inverted)
            if (hat.name == "HAT_X") handleHatX(direction) else handleHatY(direction)
            return
        }

        when (LinuxInputReader.axisTarget(nodeInfo.layoutType, code)) {
            AxisTarget.LEFT_X -> engine.lx = BinaryInputParser.normalizeStick(rawValue, nodeInfo.stickRange)
            AxisTarget.LEFT_Y -> engine.ly = BinaryInputParser.normalizeStick(rawValue, nodeInfo.stickRange)
            AxisTarget.RIGHT_X -> engine.rx = BinaryInputParser.normalizeStick(rawValue, nodeInfo.stickRange)
            AxisTarget.RIGHT_Y -> engine.ry = BinaryInputParser.normalizeStick(rawValue, nodeInfo.stickRange)
            AxisTarget.TRIGGER_L2 -> handleTriggerL2(isTriggerDown(rawValue, nodeInfo.layoutType, nodeInfo.absRanges[code]))
            AxisTarget.TRIGGER_R2 -> handleTriggerR2(isTriggerDown(rawValue, nodeInfo.layoutType, nodeInfo.absRanges[code]))
            AxisTarget.HAT_X -> handleHatX(rawValue)
            AxisTarget.HAT_Y -> handleHatY(rawValue)
            AxisTarget.NONE -> {}
        }
    }

    private fun handleTriggerL2(isDown: Boolean) {
        val prev = ltActive.getAndSet(isDown)
        if (isDown != prev) {
            if (isDown) engine.onRawButtonDown("BUTTON_L2")
            else engine.onRawButtonUp("BUTTON_L2")
        }
    }

    private fun handleTriggerR2(isDown: Boolean) {
        val prev = rtActive.getAndSet(isDown)
        if (isDown != prev) {
            if (isDown) engine.onRawButtonDown("BUTTON_R2")
            else engine.onRawButtonUp("BUTTON_R2")
        }
    }

    private fun handleHatX(rawValue: Long) {
        val leftNow = rawValue < 0
        val rightNow = rawValue > 0

        val prevLeft = hatLeft.getAndSet(leftNow)
        if (leftNow != prevLeft) {
            if (leftNow) engine.onRawButtonDown("DPAD_LEFT")
            else engine.onRawButtonUp("DPAD_LEFT")
        }
        val prevRight = hatRight.getAndSet(rightNow)
        if (rightNow != prevRight) {
            if (rightNow) engine.onRawButtonDown("DPAD_RIGHT")
            else engine.onRawButtonUp("DPAD_RIGHT")
        }
    }

    private fun handleHatY(rawValue: Long) {
        val upNow = rawValue < 0
        val downNow = rawValue > 0

        val prevUp = hatUp.getAndSet(upNow)
        if (upNow != prevUp) {
            if (upNow) engine.onRawButtonDown("DPAD_UP")
            else engine.onRawButtonUp("DPAD_UP")
        }
        val prevDown = hatDown.getAndSet(downNow)
        if (downNow != prevDown) {
            if (downNow) engine.onRawButtonDown("DPAD_DOWN")
            else engine.onRawButtonUp("DPAD_DOWN")
        }
    }
}

/** The logical destination of one raw `ABS_*` code under a given [ControllerLayoutType]. */
internal enum class AxisTarget {
    LEFT_X, LEFT_Y, RIGHT_X, RIGHT_Y, TRIGGER_L2, TRIGGER_R2, HAT_X, HAT_Y, NONE
}

internal data class GamepadNodeInfo(
    val nodePath: String,
    val name: String,
    val layoutType: ControllerLayoutType,
    var stickRange: StickRangeMode,
    val isBluetooth: Boolean,
    /** Raw `ABS (0003)` lines of the node's `getevent -p` block, for the bug report. */
    val absAxes: List<String> = emptyList(),
    /** Min..max of each `ABS_*` code, when `getevent -p` gave them. */
    val absRanges: Map<Int, LongRange> = emptyMap(),
    /** `KEY (0001)` codes of the node, for the bug report. */
    val keyCodes: Set<Int> = emptySet(),
    /** Buttons from BTN_TRIGGER (cheap no-brand USB pad), see [LinuxInputReader.parseGamepadNodeInfo]. */
    val plainJoystick: Boolean = false,
    /** Button name of each scan code, from the pad's own Android key layout file; null without one. */
    val keyNames: Map<Int, String>? = null,
    /** Axes that key layout turns into the D-pad. */
    val hatAxes: Map<Int, LinuxInputReader.Companion.LayoutAxis> = emptyMap(),
    /** USB vendor id (`vendor    054c` in `getevent -p`, `Vendor=054c` in /proc), when given. */
    val vendorId: Int? = null
)
