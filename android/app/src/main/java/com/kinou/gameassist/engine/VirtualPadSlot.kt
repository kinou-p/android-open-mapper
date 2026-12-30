package com.kinou.gameassist.engine

/**
 * PS5 controller mode (test version): when the virtual DualSense is plugged in or out, and what
 * happens when it dies or the real pad can't be grabbed. Blocking (an open waits up to 3 s for the
 * device to appear): the engine calls it off its own threads.
 *
 * Every change goes through [lock], held across the open, so a profile change, a hotplug and a
 * dead-pad report never act on a pad another one has already replaced. [close] takes only the
 * short swap lock: the engine's stop() must not wait for an open.
 */
internal class VirtualPadSlot(
    private val isRunning: () -> Boolean,
    private val gamepadVendors: () -> List<Int>,
    private val open: () -> VirtualDualSense?
) {
    enum class Change { NONE, PLUGGED, UNPLUGGED, FAILED }

    /** The profile setting. */
    @Volatile var setting = false
        private set

    /** The virtual pad failed or died: no retry until the setting is switched on again or the engine restarts. */
    @Volatile var gaveUp = false
        private set

    @Volatile var pad: VirtualDualSense? = null
        private set

    private val lock = Any()
    private val swapLock = Any()

    fun setSetting(on: Boolean) {
        if (on && !setting) gaveUp = false // switched on again: try again
        setting = on
    }

    /** Engine (re)started: a pad that failed before gets another try. */
    fun retry() {
        gaveUp = false
    }

    // A real PlayStation pad alone needs no virtual one: it passes through untouched
    private fun wanted(): Boolean =
        isRunning() && setting && !gaveUp && DualSenseMapping.needsVirtualPad(gamepadVendors())

    /** Plugs the pad in or out to match the setting, the engine state and the connected pads. */
    fun sync(): Change = synchronized(lock) {
        if (wanted() == (pad != null)) return Change.NONE
        if (pad != null) {
            close()
            return Change.UNPLUGGED
        }
        val opened = open() ?: run {
            gaveUp = true
            return Change.FAILED
        }
        // The setting, the pads or the engine may have changed during the open (up to 3 s)
        if (!wanted()) {
            unplug(opened)
            return Change.NONE
        }
        synchronized(swapLock) { pad = opened }
        // stop() ran between the check and the swap: it may have missed the pad
        if (!isRunning()) {
            close()
            return Change.NONE
        }
        Change.PLUGGED
    }

    /** [dead] stopped working. True when it was the current pad: it is closed and the mode gives up. */
    fun onDead(dead: VirtualDualSense): Boolean = giveUpIf { pad === dead }

    /** The real pad could not be grabbed: the game would get it twice. True when a pad was plugged in and is now closed. */
    fun onGrabFailed(): Boolean = giveUpIf { pad != null }

    private inline fun giveUpIf(condition: () -> Boolean): Boolean = synchronized(lock) {
        if (!condition()) return false
        gaveUp = true
        close()
        true
    }

    /** Unplugs the current pad, if any. */
    fun close() {
        val old = synchronized(swapLock) { pad.also { pad = null } } ?: return
        unplug(old)
    }

    private fun unplug(p: VirtualDualSense) {
        p.releaseAll()
        p.close()
    }
}
