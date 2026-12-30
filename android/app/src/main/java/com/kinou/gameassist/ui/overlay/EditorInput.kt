package com.kinou.gameassist.ui.overlay

import android.view.KeyEvent

/** Small input rules of the HUD editor, kept apart so they can be unit tested. */
internal object EditorInput {

    /** The swipe zone stays inside the screen, between these two edges. */
    const val ZONE_MIN = 0.01f
    const val ZONE_MAX = 0.99f

    /**
     * Where a zone of [size] may start. A zone that already fills the screen has only one
     * place to go: keep it there instead of crashing on an empty range (#70).
     */
    fun clampZoneStart(start: Float, size: Float): Float =
        start.coerceIn(ZONE_MIN, maxOf(ZONE_MIN, ZONE_MAX - size))

    /** A zone is never bigger than the screen, so a moved zone always ends on screen. */
    fun clampZoneSize(size: Float): Float = size.coerceAtMost(ZONE_MAX - ZONE_MIN)

    /**
     * True for the arrow keys Android makes up by itself from a stick move that no view
     * used. They are not real D-pad presses, so the editor ignores them (#70).
     */
    fun isMadeUpFromStick(flags: Int): Boolean = (flags and KeyEvent.FLAG_FALLBACK) != 0
}
