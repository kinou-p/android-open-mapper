package com.kinou.gameassist.engine

import com.kinou.gameassist.data.model.ButtonConfig
import com.kinou.gameassist.data.model.ButtonMode
import com.kinou.gameassist.data.model.ButtonRole
import com.kinou.gameassist.data.model.GameSettings
import com.kinou.gameassist.injector.ShizukuTouchInjector
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class ButtonProcessor(
    private val injector: ShizukuTouchInjector,
    private val scope: CoroutineScope,
    var hapticManager: HapticManager? = null
) {
    companion object {
        const val POINTER_BUTTON_START = 3
        const val MAX_POINTERS = 10

        /** Swipe roles: length (fraction of the screen height) and duration of one swipe. */
        const val SWIPE_DISTANCE = 0.2f
        const val SWIPE_MS = 120L

        private val FIRE_KEYWORDS = arrayOf("fire", "tir", "shoot", "shot", "dispar", "tiro", "schuss", "fuego", "attak", "attack")
        private val RELOAD_KEYWORDS = arrayOf("reload", "recharg", "recarg", "recarreg", "nachlad", "ricarica", "charger")
        private val ADS_KEYWORDS = arrayOf("ads", "visee", "visée", "aim", "scope", "mira", "apuntar")

        fun isFireButtonStatic(btn: ButtonConfig): Boolean {
            val role = (btn.role as ButtonRole?) ?: ButtonRole.NORMAL
            if (role == ButtonRole.FIRE) return true
            if (role != ButtonRole.NORMAL) return false
            val matchId = FIRE_KEYWORDS.any { btn.id.contains(it, ignoreCase = true) }
            val matchLabel = FIRE_KEYWORDS.any { btn.label.contains(it, ignoreCase = true) }
            val matchGamepad = btn.gamepadButton.equals("BUTTON_R2", ignoreCase = true) ||
                               btn.gamepadButton.equals("TRIGGER_R2", ignoreCase = true) ||
                               btn.gamepadButton.equals("AXIS_GAS", ignoreCase = true) ||
                               btn.gamepadButton.equals("AXIS_RTRIGGER", ignoreCase = true)
            return matchId || matchLabel || matchGamepad
        }

        fun isReloadButtonStatic(btn: ButtonConfig): Boolean {
            val role = (btn.role as ButtonRole?) ?: ButtonRole.NORMAL
            if (role == ButtonRole.RELOAD) return true
            if (role != ButtonRole.NORMAL) return false
            val matchId = RELOAD_KEYWORDS.any { btn.id.contains(it, ignoreCase = true) }
            val matchLabel = RELOAD_KEYWORDS.any { btn.label.contains(it, ignoreCase = true) }
            val matchGamepad = btn.gamepadButton.equals("BUTTON_X", ignoreCase = true) && (matchId || matchLabel)
            return matchId || matchLabel || matchGamepad
        }

        fun isAdsButtonStatic(btn: ButtonConfig): Boolean {
            val role = (btn.role as ButtonRole?) ?: ButtonRole.NORMAL
            if (role == ButtonRole.ADS) return true
            if (role != ButtonRole.NORMAL) return false
            val matchId = ADS_KEYWORDS.any { btn.id.contains(it, ignoreCase = true) }
            val matchLabel = ADS_KEYWORDS.any { btn.label.contains(it, ignoreCase = true) }
            val matchGamepad = btn.gamepadButton.equals("BUTTON_L2", ignoreCase = true) ||
                               btn.gamepadButton.equals("TRIGGER_L2", ignoreCase = true) ||
                               btn.gamepadButton.equals("AXIS_BRAKE", ignoreCase = true) ||
                               btn.gamepadButton.equals("AXIS_LTRIGGER", ignoreCase = true)
            return matchId || matchLabel || matchGamepad
        }

        /**
         * Normalise une clé de bouton : " button_r1 + button_x " -> "BUTTON_R1+BUTTON_X".
         * Une clé malformée perd ses parties vides ("BUTTON_R1+" -> "BUTTON_R1") et redevient donc
         * un appui simple, au lieu de créer un combo mort jamais déclenchable.
         */
        internal fun canonicalGamepadKey(raw: String): String =
            raw.split('+')
                .map { it.trim().uppercase() }
                .filter { it.isNotEmpty() }
                .joinToString("+")

        /**
         * Décompose une clé combo ("BUTTON_R1+BUTTON_X").
         *
         * @return (modificateur, déclencheur), ou null si la clé n'est pas un combo bien formé :
         *         il faut exactement deux parties distinctes et non vides. Une clé à trois parties
         *         ou un auto-combo ("BUTTON_X+BUTTON_X") est ignorée.
         */
        internal fun parseCombo(key: String): Pair<String, String>? {
            val parts = key.split('+')
            if (parts.size != 2) return null
            val modifier = parts[0].trim().uppercase()
            val trigger = parts[1].trim().uppercase()
            if (modifier.isEmpty() || trigger.isEmpty() || modifier == trigger) return null
            return modifier to trigger
        }
    }

    private class PendingTapSlot {
        @Volatile var active: Boolean = false
        var pointerId: Int = 0
        var btnId: String = ""
        var startX: Float = 0f
        var startY: Float = 0f
        var endX: Float = 0f
        var endY: Float = 0f
        var moveTimeNanos: Long = 0L
        var releaseTimeNanos: Long = 0L
        var moved: Boolean = false
        // Swipe: the finger slides from start to end between startTimeNanos and releaseTimeNanos
        var swipe: Boolean = false
        var startTimeNanos: Long = 0L
        // Where the finger is now: a forced release lifts it there
        var lastX: Float = 0f
        var lastY: Float = 0f
    }

    @Volatile private var buttons: List<ButtonConfig> = emptyList()
    @Volatile private var buttonsByGamepadKey: Map<String, List<ButtonConfig>> = emptyMap()

    // Index des combos "MODIFICATEUR+DÉCLENCHEUR" par déclencheur, précalculé dans updateButtons()
    // pour que findCombo() ne fasse aucune allocation sur le thread d'input.
    private class ComboIndex(val modifiers: Array<String>, val comboKeys: Array<String>)
    private class ComboSpec(val trigger: String, val modifier: String, val comboKey: String)
    @Volatile private var combosByTrigger: Map<String, ComboIndex> = emptyMap()
    @Volatile private var settings: GameSettings = GameSettings()
    private val activePointers = ConcurrentHashMap<String, Int>()
    private val freePointers = (POINTER_BUTTON_START until MAX_POINTERS).toMutableSet()
    private val pendingTapSlots = Array(16) { PendingTapSlot() }
    private val activeTapCount = AtomicInteger(0)
    private val lock = Any()

    // Pre-calculated sets for O(1) role lookup
    @Volatile private var fireButtonIds: Set<String> = emptySet()
    @Volatile private var adsButtonIds: Set<String> = emptySet()
    @Volatile private var reloadButtonIds: Set<String> = emptySet()
    @Volatile private var aimButtonIds: Set<String> = emptySet()

    // Held MOBA buttons in press order: the last one follows the right stick.
    // Mutated under lock only; aimActive is read lock-free by the engine loop.
    private class AimEntry(val btnId: String, val pointerId: Int, val cx: Float, val cy: Float) {
        var x = cx
        var y = cy
    }
    private val aimStack = ArrayList<AimEntry>()
    @Volatile private var aimActive = false

    // Lock-free atomic counters for ultra-fast 240Hz engine queries
    private val activeFireCount = AtomicInteger(0)
    private val activeAdsCount = AtomicInteger(0)

    fun updateButtons(list: List<ButtonConfig>) {
        synchronized(lock) {
            // Copie défensive : on fige un snapshot immuable pour que les threads du lecteur
            // /dev/input (lecture sans lock) et l'éditeur HUD (mutation en place de la liste
            // passée par le profil) ne puissent pas s'interférer. Les champs sont @Volatile
            // pour garantir la publication sûre de la nouvelle référence.
            val oldButtonsById = buttons.associateBy { it.id }
            val snapshot = list.map { it.copy() }
            val newIds = snapshot.map { it.id }.toSet()

            // Held aim fingers whose button was removed, or is no longer an aim button, are
            // cancelled first at their last aimed position (not at the button center). A cancel,
            // not a release, so dropping the button never fires a shot.
            val newAimIds = snapshot.filter { it.role == ButtonRole.AIM_JOYSTICK }.map { it.id }.toSet()
            for (entry in aimStack.filter { it.btnId !in newAimIds }) {
                aimStack.remove(entry)
                if (activePointers.remove(entry.btnId) != null) freePointers.add(entry.pointerId)
                injector.cancelTouch(entry.pointerId, entry.x, entry.y)
            }
            aimActive = aimStack.isNotEmpty()

            // Réconciliation : libération et touchUp des pointeurs orphelins après un hot-switch
            val orphaned = activePointers.keys.filter { it !in newIds }
            for (id in orphaned) {
                val pid = activePointers.remove(id)
                if (pid != null) {
                    freePointers.add(pid)
                    val oldBtn = oldButtonsById[id]
                    val tx = (oldBtn?.x ?: 0.5f) * injector.screenWidth
                    val ty = (oldBtn?.y ?: 0.5f) * injector.screenHeight
                    injector.touchUp(pid, tx, ty)
                }
            }

            // Nettoie également les taps asynchrones et rapid fire en cours pour les boutons supprimés
            for (slot in pendingTapSlots) {
                if (slot.active && slot.btnId !in newIds) {
                    slot.active = false
                    activeTapCount.decrementAndGet()
                }
            }
            val removedRapidJobs = activeRapidFireJobs.keys.filter { it !in newIds }
            for (id in removedRapidJobs) {
                activeRapidFireJobs.remove(id)?.cancel()
            }

            // Published before the button map so a press never sees the new map with the old flag
            // (that would run the camera for a frame on a profile switch).
            aimButtonIds = newAimIds
            buttons = snapshot
            buttonsByGamepadKey = snapshot.groupBy { canonicalGamepadKey(it.gamepadButton) }
            // Combos : seules les clés bien formées ("MODIFICATEUR+DÉCLENCHEUR") sont indexées, dans
            // l'ordre des boutons du profil (celui de la liste `buttons`). Voir findCombo().
            combosByTrigger = buttonsByGamepadKey.keys
                .mapNotNull { key ->
                    parseCombo(key)?.let { (modifier, trigger) -> ComboSpec(trigger, modifier, key) }
                }
                .groupBy { it.trigger }
                .mapValues { (_, specs) ->
                    ComboIndex(specs.map { it.modifier }.toTypedArray(), specs.map { it.comboKey }.toTypedArray())
                }
            fireButtonIds = snapshot.filter { isFireButtonStatic(it) }.map { it.id }.toSet()
            adsButtonIds = snapshot.filter { isAdsButtonStatic(it) }.map { it.id }.toSet()
            reloadButtonIds = snapshot.filter { isReloadButtonStatic(it) }.map { it.id }.toSet()

            // Recompute active counts in case buttons changed
            var fireCount = 0
            var adsCount = 0
            for (btnId in activePointers.keys) {
                if (fireButtonIds.contains(btnId)) fireCount++
                if (adsButtonIds.contains(btnId)) adsCount++
            }
            activeFireCount.set(fireCount)
            activeAdsCount.set(adsCount)
        }
    }

    // Tactical shortcuts callbacks
    var onToggleRecoil: (() -> Unit)? = null
    var onToggleStrafe: (() -> Unit)? = null
    var onSwitchProfile: (() -> Unit)? = null

    private val activeRapidFireJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /**
     * Returns the combo key (e.g. "BUTTON_R1+BUTTON_X") bound to [trigger] whose modifier is in
     * [heldButtons], or null. Allocation-free.
     *
     * Règle de precedence : si plusieurs modificateurs configurés visent le même déclencheur et
     * sont maintenus en même temps, c'est le premier dans l'ordre des boutons du profil qui
     * tranche — de façon déterministe. L'éditeur HUD refuse d'assigner deux combos au même
     * déclencheur, donc ce cas ne devrait apparaître que sur un profil importé.
     */
    fun findCombo(trigger: String, heldButtons: Set<String>): String? {
        val index = combosByTrigger[trigger] ?: return null
        for (i in index.modifiers.indices) {
            if (index.modifiers[i] in heldButtons) return index.comboKeys[i]
        }
        return null
    }

    fun updateSettings(newSettings: GameSettings) {
        synchronized(lock) {
            settings = newSettings.copy()
        }
    }

    fun onButtonDown(buttonName: String) {
        val matchedButtons = buttonsByGamepadKey[buttonName.trim().uppercase()] ?: return
        if (matchedButtons.isEmpty()) return

        for (btn in matchedButtons) {
            // Handle Tactical Shortcut Roles (No touch injection)
            when (btn.role) {
                ButtonRole.TOGGLE_RECOIL -> {
                    onToggleRecoil?.invoke()
                    if (settings.hapticFeedback) {
                        hapticManager?.playProfileSwitchHaptic()
                    }
                    continue
                }
                ButtonRole.TOGGLE_STRAFE -> {
                    onToggleStrafe?.invoke()
                    if (settings.hapticFeedback) {
                        hapticManager?.playProfileSwitchHaptic()
                    }
                    continue
                }
                ButtonRole.SWITCH_PROFILE -> {
                    onSwitchProfile?.invoke()
                    if (settings.hapticFeedback) {
                        hapticManager?.playProfileSwitchHaptic()
                    }
                    continue
                }
                else -> {}
            }

            if (btn.role == ButtonRole.AIM_JOYSTICK) {
                aimDown(btn)
                continue
            }

            // Trigger haptic feedback for Fire and Reload actions
            if (settings.hapticFeedback) {
                val isFire = fireButtonIds.contains(btn.id)
                val isReload = reloadButtonIds.contains(btn.id)

                if (isFire && settings.hapticFire) {
                    hapticManager?.playFireHaptic(intensity = settings.hapticIntensity)
                } else if (isReload && settings.hapticReload) {
                    hapticManager?.playReloadHaptic(intensity = settings.hapticIntensity)
                }
            }

            // An imported profile may pair a role with a mode it does not allow (a swipe on HOLD)
            val mode = ButtonConfig.coerceModeForRole(btn.role, (btn.mode as ButtonMode?) ?: ButtonMode.HOLD)

            // Mode 1: RAPID FIRE (Turbo semi-auto loop)
            if (mode == ButtonMode.RAPID_FIRE) {
                activeRapidFireJobs.remove(btn.id)?.cancel()

                var pid: Int? = null
                synchronized(lock) {
                    if (!activePointers.containsKey(btn.id)) {
                        val allocated = freePointers.minOrNull()
                        if (allocated != null) {
                            freePointers.remove(allocated)
                            activePointers[btn.id] = allocated
                            pid = allocated
                            if (fireButtonIds.contains(btn.id)) activeFireCount.incrementAndGet()
                            if (adsButtonIds.contains(btn.id)) activeAdsCount.incrementAndGet()
                        }
                    } else {
                        pid = activePointers[btn.id]
                    }
                }

                val assignedPid = pid ?: continue

                val job = scope.launch(kotlinx.coroutines.Dispatchers.Default) {
                    val rateHz = btn.rapidFireRateHz.coerceIn(4, 30)
                    val cycleNanos = 1_000_000_000L / rateHz
                    val downNanos = (cycleNanos * 0.45f).toLong()
                    val screenW = injector.screenWidth
                    val screenH = injector.screenHeight

                    try {
                        while (isActive) {
                            val (driftX, driftY) = if (btn.rapidFireJitter > 0f) {
                                ButtonConfig.jitterOffset(
                                    btn.radius * screenH, btn.rapidFireJitter,
                                    Random.nextFloat(), Random.nextFloat()
                                )
                            } else {
                                Pair((Random.nextFloat() * 2f - 1f) * 2.5f, (Random.nextFloat() * 2f - 1f) * 2.5f)
                            }
                            val tx = btn.x * screenW + driftX
                            val ty = btn.y * screenH + driftY

                            injector.touchDown(assignedPid, tx, ty)
                            if (settings.hapticFeedback && settings.hapticFire && fireButtonIds.contains(btn.id)) {
                                hapticManager?.playFireHaptic(intensity = settings.hapticIntensity)
                            }

                            val actualDownMs = ((downNanos / 1_000_000L) + Random.nextLong(-4, 5)).coerceAtLeast(15L)
                            kotlinx.coroutines.delay(actualDownMs)

                            injector.touchUp(assignedPid, tx, ty)

                            val upNanos = cycleNanos - downNanos
                            val actualUpMs = ((upNanos / 1_000_000L) + Random.nextLong(-4, 5)).coerceAtLeast(15L)
                            kotlinx.coroutines.delay(actualUpMs)
                        }
                    } finally {
                        withContext(NonCancellable) {
                            var shouldTouchUp = false
                            val tx = btn.x * screenW
                            val ty = btn.y * screenH
                            val currentJob = coroutineContext[Job]
                            synchronized(lock) {
                                if (activeRapidFireJobs[btn.id] === currentJob) {
                                    activeRapidFireJobs.remove(btn.id)
                                    if (activePointers[btn.id] == assignedPid) {
                                        activePointers.remove(btn.id)
                                        freePointers.add(assignedPid)
                                        if (fireButtonIds.contains(btn.id)) activeFireCount.updateAndGet { c -> maxOf(0, c - 1) }
                                        if (adsButtonIds.contains(btn.id)) activeAdsCount.updateAndGet { c -> maxOf(0, c - 1) }
                                        shouldTouchUp = true
                                    }
                                }
                            }
                            if (shouldTouchUp) {
                                injector.touchUp(assignedPid, tx, ty)
                            }
                        }
                    }
                }
                activeRapidFireJobs[btn.id] = job
                continue
            }

            var isAlreadyActive = false
            var pointerId: Int? = null

            synchronized(lock) {
                // A new press on a swipe button still sliding finishes that swipe first, so quick
                // presses each get their own swipe (the engine already drops repeats of a held button).
                if (btn.role.isSwipe) {
                    pendingTapSlots.firstOrNull { it.active && it.btnId == btn.id }?.let { finishTapLocked(it) }
                }
                if (activePointers.containsKey(btn.id)) {
                    isAlreadyActive = true
                } else {
                    val allocated = freePointers.minOrNull()
                    if (allocated == null) {
                        // Pool saturé (> 7 boutons simultanés) : on rejette proprement cet appui
                        // pour éviter la collision sur un ID déjà utilisé (bug critique pointer ID 3).
                        isAlreadyActive = true
                    } else {
                        freePointers.remove(allocated)
                        activePointers[btn.id] = allocated
                        pointerId = allocated

                        if (fireButtonIds.contains(btn.id)) activeFireCount.incrementAndGet()
                        if (adsButtonIds.contains(btn.id)) activeAdsCount.incrementAndGet()
                    }
                }
            }

            if (isAlreadyActive) {
                continue
            }

            pointerId?.let { pid ->
                val screenW = injector.screenWidth
                val screenH = injector.screenHeight
                val tx = btn.x * screenW
                val ty = btn.y * screenH

                when (mode) {
                    ButtonMode.HOLD -> {
                        injector.touchDown(pid, tx, ty)
                    }
                    ButtonMode.TAP -> {
                        val swipe = btn.role.isSwipe
                        val tapDuration = if (swipe) SWIPE_MS else 42L + (Random.nextFloat() * 36f).toLong() // 42ms to 78ms
                        val swipeDistance = SWIPE_DISTANCE * screenH
                        val driftX = if (swipe) btn.role.swipeX * swipeDistance else (Random.nextFloat() * 2f - 1f) * 2.5f // +/- 2.5px micro-drift
                        val driftY = if (swipe) btn.role.swipeY * swipeDistance else (Random.nextFloat() * 2f - 1f) * 2.5f
                        val nowNanos = System.nanoTime()
                        val moveNanos = nowNanos + (tapDuration / 2) * 1_000_000L
                        val releaseNanos = nowNanos + tapDuration * 1_000_000L

                        // Down and slot booking are one step under the lock: two presses from
                        // different threads never take the same slot, and the engine loop never
                        // sees a slot whose finger is not down yet.
                        synchronized(lock) {
                            injector.touchDown(pid, tx, ty)

                            // Remove existing pending tap slot for this button if any
                            for (slot in pendingTapSlots) {
                                if (slot.active && slot.btnId == btn.id) {
                                    slot.active = false
                                    activeTapCount.decrementAndGet()
                                }
                            }
                            val freeSlot = pendingTapSlots.firstOrNull { !it.active }
                            if (freeSlot != null) {
                                freeSlot.pointerId = pid
                                freeSlot.btnId = btn.id
                                freeSlot.startX = tx
                                freeSlot.startY = ty
                                freeSlot.endX = tx + driftX
                                freeSlot.endY = ty + driftY
                                freeSlot.lastX = tx
                                freeSlot.lastY = ty
                                freeSlot.moveTimeNanos = moveNanos
                                freeSlot.releaseTimeNanos = releaseNanos
                                freeSlot.moved = false
                                freeSlot.swipe = swipe
                                freeSlot.startTimeNanos = nowNanos
                                freeSlot.active = true
                                activeTapCount.incrementAndGet()
                            }
                        }
                    }
                    ButtonMode.RAPID_FIRE -> {}
                }
            }
        }
    }

    fun onButtonUp(buttonName: String) {
        val matchedButtons = buttonsByGamepadKey[buttonName.trim().uppercase()] ?: return
        if (matchedButtons.isEmpty()) return

        for (btn in matchedButtons) {
            if (btn.role == ButtonRole.AIM_JOYSTICK) {
                aimUp(btn)
                continue
            }
            val mode = ButtonConfig.coerceModeForRole(btn.role, (btn.mode as ButtonMode?) ?: ButtonMode.HOLD)
            if (mode == ButtonMode.RAPID_FIRE) {
                activeRapidFireJobs.remove(btn.id)?.cancel()
                val screenW = injector.screenWidth
                val screenH = injector.screenHeight
                val tx = btn.x * screenW
                val ty = btn.y * screenH
                var pointerId: Int?
                synchronized(lock) {
                    pointerId = activePointers.remove(btn.id)
                    pointerId?.let {
                        freePointers.add(it)
                        if (fireButtonIds.contains(btn.id)) activeFireCount.updateAndGet { c -> maxOf(0, c - 1) }
                        if (adsButtonIds.contains(btn.id)) activeAdsCount.updateAndGet { c -> maxOf(0, c - 1) }
                    }
                }
                pointerId?.let { pid ->
                    injector.touchUp(pid, tx, ty)
                }
                continue
            }

            if (mode == ButtonMode.HOLD) {
                val screenW = injector.screenWidth
                val screenH = injector.screenHeight
                val tx = btn.x * screenW
                val ty = btn.y * screenH

                var pointerId: Int?
                synchronized(lock) {
                    pointerId = activePointers.remove(btn.id)
                    pointerId?.let {
                        freePointers.add(it)
                        // updateAndGet avec max(0, ...) pour éviter les valeurs négatives
                        // en cas d'événement UP orphelin (déconnexion manette mid-game).
                        if (fireButtonIds.contains(btn.id)) activeFireCount.updateAndGet { c -> maxOf(0, c - 1) }
                        if (adsButtonIds.contains(btn.id)) activeAdsCount.updateAndGet { c -> maxOf(0, c - 1) }
                    }
                }

                pointerId?.let { pid ->
                    injector.touchUp(pid, tx, ty)
                }
            }
        }
    }

    /**
     * Called in the high-frequency engine loop to process TAP events without coroutines or GC pressure.
     */
    fun processPendingTaps(nowNanos: Long) {
        if (activeTapCount.get() <= 0) return

        for (i in pendingTapSlots.indices) {
            val tap = pendingTapSlots[i]
            if (!tap.active) continue

            // Under the lock: a releaseAll() or a new press can't free this finger between the
            // check and the injection, so a stale move never lands on a reused pointer.
            synchronized(lock) {
                if (!tap.active) return@synchronized
                if (tap.swipe) {
                    if (nowNanos < tap.releaseTimeNanos) {
                        val f = ((nowNanos - tap.startTimeNanos).toFloat() / (tap.releaseTimeNanos - tap.startTimeNanos)).coerceIn(0f, 1f)
                        moveTapLocked(tap, tap.startX + (tap.endX - tap.startX) * f, tap.startY + (tap.endY - tap.startY) * f)
                        return@synchronized
                    }
                } else if (!tap.moved && nowNanos >= tap.moveTimeNanos) {
                    tap.moved = true
                    moveTapLocked(tap, tap.endX, tap.endY)
                }
                if (nowNanos >= tap.releaseTimeNanos) finishTapLocked(tap)
            }
        }
    }

    private fun moveTapLocked(tap: PendingTapSlot, x: Float, y: Float) {
        tap.lastX = x
        tap.lastY = y
        injector.touchMove(tap.pointerId, x, y)
    }

    /** Ends a tap or swipe at its end point and frees its finger. Call under [lock]. */
    private fun finishTapLocked(tap: PendingTapSlot) {
        if (tap.swipe) moveTapLocked(tap, tap.endX, tap.endY)
        injector.touchUp(tap.pointerId, tap.endX, tap.endY)
        tap.active = false
        activeTapCount.decrementAndGet()
        val btnId = tap.btnId
        val pid = tap.pointerId
        if (activePointers[btnId] == pid) {
            activePointers.remove(btnId)
            freePointers.add(pid)
            if (fireButtonIds.contains(btnId)) activeFireCount.updateAndGet { c -> maxOf(0, c - 1) }
            if (adsButtonIds.contains(btnId)) activeAdsCount.updateAndGet { c -> maxOf(0, c - 1) }
        }
    }

    fun releaseAll() {
        synchronized(lock) {
            // A tap or swipe in progress is lifted where its finger is now, not back at the button
            for (slot in pendingTapSlots) {
                if (slot.active && activePointers[slot.btnId] == slot.pointerId) {
                    activePointers.remove(slot.btnId)
                    injector.touchUp(slot.pointerId, slot.lastX, slot.lastY)
                }
                slot.active = false
            }
            activeTapCount.set(0)
            for ((_, job) in activeRapidFireJobs) {
                job.cancel()
            }
            activeRapidFireJobs.clear()

            // Held aim fingers are cancelled at their last aimed position (never lifted): a forced
            // cleanup must not fire a shot. Remove them first so the loop below does not touch them.
            for (entry in aimStack) {
                activePointers.remove(entry.btnId)
                injector.cancelTouch(entry.pointerId, entry.x, entry.y)
            }
            aimStack.clear()
            aimActive = false

            for ((btnId, pid) in activePointers) {
                val btn = buttons.find { it.id == btnId }
                val tx = (btn?.x ?: 0.5f) * injector.screenWidth
                val ty = (btn?.y ?: 0.5f) * injector.screenHeight
                injector.touchUp(pid, tx, ty)
            }
            activePointers.clear()
            freePointers.clear()
            freePointers.addAll(POINTER_BUTTON_START until MAX_POINTERS)
            activeFireCount.set(0)
            activeAdsCount.set(0)
        }
    }

    // The touch is injected while holding the lock: state change and injection are one step, so a
    // move, a pointer reuse or releaseAll can never observe a down that is not injected yet.
    private fun aimDown(btn: ButtonConfig) {
        val cx = btn.x * injector.screenWidth
        val cy = btn.y * injector.screenHeight
        synchronized(lock) {
            if (activePointers.containsKey(btn.id)) return
            val pointerId = freePointers.minOrNull() ?: return
            freePointers.remove(pointerId)
            activePointers[btn.id] = pointerId
            aimStack.add(AimEntry(btn.id, pointerId, cx, cy))
            aimActive = true
            injector.touchDown(pointerId, cx, cy)
        }
    }

    /** Releasing the button lifts the finger at the last aimed position: that is what fires the shot. */
    private fun aimUp(btn: ButtonConfig) {
        synchronized(lock) {
            val i = aimStack.indexOfFirst { it.btnId == btn.id }
            if (i < 0) return
            val entry = aimStack.removeAt(i)
            aimActive = aimStack.isNotEmpty()
            activePointers.remove(btn.id)
            freePointers.add(entry.pointerId)
            injector.touchUp(entry.pointerId, entry.x, entry.y)
        }
    }

    fun isButtonActive(predicate: (ButtonConfig) -> Boolean): Boolean {
        synchronized(lock) {
            return buttons.any { btn -> activePointers.containsKey(btn.id) && predicate(btn) }
        }
    }

    fun isFireButton(btn: ButtonConfig): Boolean = isFireButtonStatic(btn)
    fun isReloadButton(btn: ButtonConfig): Boolean = isReloadButtonStatic(btn)
    fun isAdsButton(btn: ButtonConfig): Boolean = isAdsButtonStatic(btn)

    // Ultra fast O(1) Zero-Allocation and Lock-Free queries on the 120-240Hz hot path
    fun isFireActive(): Boolean = activeFireCount.get() > 0
    fun isAdsActive(): Boolean = activeAdsCount.get() > 0
    fun isAimActive(): Boolean = aimActive

    /** True if the profile has at least one MOBA button: the right-stick camera is then disabled. */
    fun hasAimButtons(): Boolean = aimButtonIds.isNotEmpty()

    /**
     * Engine thread: moves the finger of the most recently pressed MOBA button with the right stick.
     * Stick inside the deadzone = back to the center. Allocation-free.
     */
    fun processAimJoystick(rx: Float, ry: Float) {
        if (!aimActive) return
        val cfg = settings
        val deadzone = AimSettings.coerceDeadzone(cfg.aimDeadzone)
        val radius = AimSettings.coerceRadius(cfg.aimRadius)
        synchronized(lock) {
            val entry = aimStack.lastOrNull() ?: return
            var tx = entry.cx
            var ty = entry.cy
            val mag = kotlin.math.hypot(rx, ry)
            if (mag >= deadzone) {
                val norm = ((mag - deadzone) / (1f - deadzone)).coerceIn(0f, 1f)
                val dist = norm * radius * injector.screenHeight
                tx += rx / mag * dist
                ty += ry / mag * dist
            }
            if (tx != entry.x || ty != entry.y) {
                entry.x = tx
                entry.y = ty
                injector.touchMove(entry.pointerId, tx, ty)
            }
        }
    }
}
