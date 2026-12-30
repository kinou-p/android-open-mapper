package com.kinou.gameassist.engine

import android.content.Context
import android.hardware.input.InputManager
import android.os.Build
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.kinou.gameassist.data.model.CameraConfig
import com.kinou.gameassist.data.model.CursorShortcut
import com.kinou.gameassist.data.model.GamepadDetector
import com.kinou.gameassist.data.model.GyroActivation
import com.kinou.gameassist.data.model.GameProfile
import com.kinou.gameassist.data.model.MovementMode
import com.kinou.gameassist.injector.ShizukuTouchInjector
import com.kinou.gameassist.util.InputDeviceCallbacks
import kotlinx.coroutines.*

enum class TacticalKind { ANTI_RECOIL, JIGGLE_STRAFE }

data class TacticalEvent(val kind: TacticalKind, val enabled: Boolean, val speed: Float = 0f)

/** Does the right stick count as aiming? Not while the camera is switched off: it drives nothing then. */
internal fun rightStickAims(rx: Float, ry: Float, camera: CameraConfig): Boolean =
    camera.enabled && kotlin.math.hypot(rx.toDouble(), ry.toDouble()) > camera.deadzone

class GamepadEngine(
    private val context: Context,
    private val injector: ShizukuTouchInjector,
    private val scope: CoroutineScope,
    val hapticManager: HapticManager? = null
) {
    private val inputManager = context.applicationContext.getSystemService(Context.INPUT_SERVICE) as? InputManager
    @Volatile var hasConnectedGamepad = true

    fun checkConnectedGamepads(): Boolean {
        val connected = GamepadDetector.getConnectedGamepads(context).isNotEmpty()
        hasConnectedGamepad = connected
        return connected
    }

    /**
     * Complete failsafe reset: zeroes all sticks, triggers, DPad, releases all touch pointers,
     * stops all running rapid-fire jobs, and silences all vibrations.
     * Prevents ghost firing, stuck strafing, and continuous rumble on Bluetooth disconnect.
     */
    fun resetAllInputs() {
        lx = 0.0f
        ly = 0.0f
        rx = 0.0f
        ry = 0.0f
        ltPressed = false
        rtPressed = false
        hatUp = false
        hatDown = false
        hatLeft = false
        hatRight = false
        isSelectHeld = false
        selectUsedInCombo = false
        pressedRawButtons.clear()
        // Un combo maintenu pendant une déconnexion/RESET laisserait sinon une entrée périmée qui
        // détournerait le prochain relâchement de ce déclencheur (touche fantôme).
        comboRouter.clear()
        if (isCursorMode) setCursorMode(false)

        cameraProcessor.release()
        buttonProcessor.releaseAll()
        virtualPad?.releaseAll()
        hapticManager?.stopAllVibrations()
        injector.resetAllPointers()
        // After the reset, not before: the engine thread may put the joystick finger back down in
        // between (drag mode always holds one), and the reset would cancel it while the processor
        // still thinks it is down. Released here, it goes down again on the next frame.
        movementProcessor.release()
    }

    private val deviceHotplugListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            hasConnectedGamepad = true
            // Re-attach the gyro to whichever controller is connected now
            gyroSource.stop()
            if (isRunning) {
                hapticManager?.refreshGamepadVibrators()
                linuxReader.restart()
                applyPs5Mode() // a non-PlayStation pad may now need the virtual DualSense
            }
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            gyroSource.stop()
            if (isRunning) {
                val wasConnected = hasConnectedGamepad
                val nowConnected = checkConnectedGamepads()
                if (wasConnected && !nowConnected) {
                    resetAllInputs()
                }
                hapticManager?.refreshGamepadVibrators()
                linuxReader.restart()
                applyPs5Mode()
            }
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            if (isRunning) {
                checkConnectedGamepads()
                hapticManager?.refreshGamepadVibrators()
            }
        }
    }

    val movementProcessor = MovementProcessor(injector)
    val cameraProcessor = CameraProcessor(injector)
    internal val gyroSource = GyroSource()
    private val gyroDelta = FloatArray(2)
    private var gyroSmoothX = 0f
    private var gyroSmoothY = 0f
    val buttonProcessor = ButtonProcessor(injector, scope, hapticManager)
    val linuxReader = LinuxInputReader(this, scope)

    private var currentProfile: GameProfile? = null
    @Volatile
    private var isRunning = false

    /** Lets the reader refuse a queued restart once [stop] has begun. */
    internal val isEngineRunning: Boolean get() = isRunning

    // Stick states (accessed concurrently by LinuxInputReader IO threads & engine loop)
    @Volatile var lx = 0.0f
    @Volatile var ly = 0.0f
    @Volatile var rx = 0.0f
    @Volatile var ry = 0.0f

    // Trigger states
    @Volatile private var ltPressed = false
    @Volatile private var rtPressed = false

    // DPad Hat states
    @Volatile private var hatUp = false
    @Volatile private var hatDown = false
    @Volatile private var hatLeft = false
    @Volatile private var hatRight = false

    companion object {
        /** The controller is hidden from the game only while mapping, never while the HUD editor learns keys. */
        fun exclusiveWanted(setting: Boolean, suspended: Boolean): Boolean = setting && !suspended

        /**
         * [ps5PadPlugged]: PS5 controller mode replays the controller on its virtual DualSense, so
         * the game must not also get the real one. Not before the virtual pad is plugged in.
         */
        fun exclusiveWanted(setting: Boolean, ps5PadPlugged: Boolean, suspended: Boolean): Boolean =
            exclusiveWanted(setting || ps5PadPlugged, suspended)

        const val TRIGGER_THRESHOLD = 0.30f

        // Mode curseur : le pointeur du joystick est libéré en entrant, on le réutilise pour cliquer
        private const val CURSOR_POINTER = MovementProcessor.POINTER_JOYSTICK
        private const val CURSOR_BASE_PX_PER_SEC = 1400f
        private const val CURSOR_DEADZONE = 0.15f
    }

    private val pressedRawButtons = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    // Combos actifs : déclencheur -> clé combo ("BUTTON_R1+BUTTON_X"), oubliés à chaque reset
    private val comboRouter = ComboRouter()
    // Rend atomiques l'appui et le relâchement d'un combo entre threads de lecture
    private val comboLock = Any()

    // Éditeur HUD ouvert : aucune injection tactile, sinon les taps du moteur atterrissent sur
    // l'éditeur (désélection, apprentissage de touche annulé) au lieu du jeu.
    @Volatile var isInjectionSuspended = false
        private set
    private var suspendPrepared = false // thread moteur uniquement
    @Volatile private var engineThread: Thread? = null
    private val lifecycleLock = Any()
    var onHotSwitchProfile: ((forward: Boolean) -> Unit)? = null
    var onTacticalToggle: ((event: TacticalEvent) -> Unit)? = null
    @Volatile private var isSelectHeld = false

    // Mode curseur (L3+R3) : le stick déplace un curseur, A tape à sa position, B quitte,
    // D-pad haut/droite et bas/gauche règlent la vitesse. Raccourci, A et B : réglages du profil.
    @Volatile var isCursorMode = false
        private set
    @Volatile private var cursorShortcut = CursorShortcut.buttons(CursorShortcut.DEFAULT)
    @Volatile private var cursorClickButton = "BUTTON_A"
    @Volatile private var cursorExitButton = "BUTTON_B"
    @Volatile var cursorX = 0f
        private set
    @Volatile var cursorY = 0f
        private set
    @Volatile var isCursorTouching = false
        private set
    @Volatile var cursorSpeed = 1.0f
        private set
    private val cursorLock = Any()
    private var cursorPrepared = false // thread moteur uniquement
    private var lastCursorNanos = 0L   // thread moteur uniquement
    // Le pointeur joystick (réutilisé par le curseur) est-il libre ? Publié par le thread moteur.
    @Volatile private var cursorPointerFree = false
    // Cycle down/up du curseur ; un touchDown peut être différé d'une frame (voir processCursorFrame).
    private var cursorDownSent = false // protégé par cursorLock
    var onCursorModeChanged: ((Boolean) -> Unit)? = null
    var onCursorMoved: (() -> Unit)? = null
    var onCursorSpeedChanged: ((Float) -> Unit)? = null
    @Volatile private var selectUsedInCombo = false

    init {
        buttonProcessor.onToggleRecoil = {
            val cam = currentProfile?.camera
            if (cam != null) {
                cam.antiRecoilEnabled = !cam.antiRecoilEnabled
                cameraProcessor.config = cam.copy()
                onTacticalToggle?.invoke(TacticalEvent(TacticalKind.ANTI_RECOIL, cam.antiRecoilEnabled, cam.antiRecoilSpeed))
            }
        }
        buttonProcessor.onToggleStrafe = {
            val joy = currentProfile?.joystick
            if (joy != null) {
                joy.jiggleStrafe = !joy.jiggleStrafe
                movementProcessor.config = joy.copy()
                onTacticalToggle?.invoke(TacticalEvent(TacticalKind.JIGGLE_STRAFE, joy.jiggleStrafe))
            }
        }
        buttonProcessor.onSwitchProfile = {
            onHotSwitchProfile?.invoke(true)
        }
    }

    fun onRawButtonDown(btnName: String) {
        val normalizedName = btnName.trim().uppercase()
        if (!pressedRawButtons.add(normalizedName)) {
            // Already down - ignore duplicate dispatch
            return
        }
        if (isInjectionSuspended) return
        virtualPad?.let {
            it.button(normalizedName, true, pressedRawButtons)
            return
        }

        val shortcut = cursorShortcut
        if (normalizedName in shortcut && pressedRawButtons.containsAll(shortcut)) {
            // Cursor shortcut (L3+R3 by default): let go of what its other buttons already pressed.
            // Its Select is not a modifier any more: its release may come in cursor mode, which skips it.
            (shortcut - normalizedName).forEach { buttonProcessor.onButtonUp(it) }
            isSelectHeld = false
            setCursorMode(!isCursorMode)
            return
        }
        if (isCursorMode) {
            onCursorButtonDown(normalizedName)
            return
        }

        val isModifier = (normalizedName == "BUTTON_SELECT" || normalizedName == "BUTTON_BACK" || normalizedName == "BUTTON_START")
        if (isModifier) {
            isSelectHeld = true
            selectUsedInCombo = false
        }

        // Combo (ex. R1 maintenu + X) : remplace l'action simple du bouton déclencheur.
        // Le modificateur garde sa propre action, déclenchée normalement à son appui.
        // Vérifié avant le raccourci SELECT+D-pad/L1/R1 : un combo assigné par l'utilisateur prime.
        synchronized(comboLock) {
            val combo = buttonProcessor.findCombo(normalizedName, pressedRawButtons)
            if (combo != null) {
                comboRouter.onComboFired(normalizedName, combo)
                buttonProcessor.onButtonDown(combo)
                return
            }
        }

        if (isSelectHeld && !isModifier) {
            when (normalizedName) {
                "DPAD_UP", "DPAD_RIGHT", "BUTTON_R1" -> {
                    selectUsedInCombo = true
                    // Cancel/release the modifier button in the button processor so the in-game action (e.g. Map) doesn't remain active
                    buttonProcessor.onButtonUp("BUTTON_SELECT")
                    buttonProcessor.onButtonUp("BUTTON_BACK")
                    buttonProcessor.onButtonUp("BUTTON_START")
                    onHotSwitchProfile?.invoke(true)
                    return
                }
                "DPAD_DOWN", "DPAD_LEFT", "BUTTON_L1" -> {
                    selectUsedInCombo = true
                    // Cancel/release the modifier button in the button processor so the in-game action (e.g. Map) doesn't remain active
                    buttonProcessor.onButtonUp("BUTTON_SELECT")
                    buttonProcessor.onButtonUp("BUTTON_BACK")
                    buttonProcessor.onButtonUp("BUTTON_START")
                    onHotSwitchProfile?.invoke(false)
                    return
                }
            }
        }

        buttonProcessor.onButtonDown(normalizedName)
    }

    fun onRawButtonUp(btnName: String) {
        val normalizedName = btnName.trim().uppercase()
        pressedRawButtons.remove(normalizedName)
        if (isInjectionSuspended) return
        virtualPad?.let {
            it.button(normalizedName, false, pressedRawButtons)
            return
        }

        synchronized(comboLock) {
            // Relâchement du déclencheur d'un combo. Null = appui simple : il suit son cours,
            // sinon le bouton du profil resterait enfoncé (voir ComboRouter).
            comboRouter.onTriggerReleased(normalizedName)?.let {
                buttonProcessor.onButtonUp(it)
                return
            }
            // Relâchement du modificateur : termine les combos qu'il a ouverts
            if (comboRouter.hasActiveCombos()) {
                comboRouter.releaseCombosOf(normalizedName) { buttonProcessor.onButtonUp(it) }
            }
        }

        if (isCursorMode) {
            if (normalizedName == cursorClickButton) cursorTouchUp()
            return
        }

        val isModifier = (normalizedName == "BUTTON_SELECT" || normalizedName == "BUTTON_BACK" || normalizedName == "BUTTON_START")
        if (isModifier) {
            isSelectHeld = false
            if (selectUsedInCombo) {
                selectUsedInCombo = false
                return
            }
        }
        buttonProcessor.onButtonUp(normalizedName)
    }

    /** Suspend toute injection tactile (éditeur HUD ouvert) ; le joystick est relâché par le thread moteur. */
    fun setInjectionSuspended(suspended: Boolean) {
        synchronized(comboLock) {
            if (isInjectionSuspended == suspended) return
            if (suspended) {
                comboRouter.clear()
                buttonProcessor.releaseAll()
                virtualPad?.releaseAll()
            }
            isInjectionSuspended = suspended
        }
        applyExclusiveInput()
    }

    @Volatile private var exclusiveSetting = false

    private val exclusiveLock = Any()

    /**
     * Grabs or releases the controllers to match the profile setting and the HUD editor state.
     * Off the caller's thread (setProfile runs on the main thread and a restart waits for the old
     * processes), one change at a time, always from the latest state: overlapping profile and
     * editor changes can't leave the controller hidden in the editor.
     */
    private fun applyExclusiveInput() {
        scope.launch(Dispatchers.IO) {
            synchronized(exclusiveLock) {
                // PS5 mode grabs only once its virtual pad is really plugged in: otherwise the
                // engine maps to touches as usual and the game may need the real pad
                val apk = if (exclusiveWanted(exclusiveSetting, virtualPad != null, isInjectionSuspended)) context.applicationInfo.sourceDir else null
                val passThrough = ps5Setting
                if (linuxReader.exclusiveApkPath == apk && linuxReader.passThroughSonyPads == passThrough) return@synchronized
                linuxReader.exclusiveApkPath = apk
                linuxReader.passThroughSonyPads = passThrough
                if (isRunning) linuxReader.restart()
            }
        }
    }

    private fun dpadAxis(negative: String, positive: String): Float =
        (if (positive in pressedRawButtons) 1f else 0f) - (if (negative in pressedRawButtons) 1f else 0f)

    @Volatile private var ps5Setting = false

    /** The virtual pad failed or died: no retry until the setting is switched on again or the engine restarts. */
    @Volatile private var ps5GaveUp = false

    /** PS5 controller mode could not plug its virtual DualSense in, or lost it: the engine is back to touches. */
    var onPs5ModeFailed: (() -> Unit)? = null

    /** PS5 controller mode (test): while set, raw inputs go to this virtual DualSense, not to touches. */
    @Volatile var virtualPad: VirtualDualSense? = null
        private set

    /** One open/close at a time; held across the blocking open, so never taken by [stop]. */
    private val ps5Lock = Any()
    /** Guards only the swap of [virtualPad]. */
    private val padLock = Any()

    /** Plugs the virtual DualSense in while running with the setting on, unplugs it otherwise. Off the caller's thread. */
    private fun applyPs5Mode() {
        scope.launch(Dispatchers.IO) {
            synchronized(ps5Lock) {
                // A real PlayStation pad alone needs no virtual one: it passes through untouched
                val want = isRunning && ps5Setting && !ps5GaveUp && DualSenseMapping.needsVirtualPad(connectedGamepadVendors())
                if (want == (virtualPad != null)) return@synchronized
                if (!want) {
                    closeVirtualPad()
                    return@synchronized
                }
                val pad = VirtualDualSense.open(appeared = newDualSenseWatcher(), onDead = ::onVirtualPadDead)
                if (pad == null) {
                    ps5GaveUp = true
                    onPs5ModeFailed?.invoke()
                    return@synchronized
                }
                synchronized(padLock) { virtualPad = pad }
                // stop() ran during the open: it may have missed the pad
                if (!isRunning) {
                    closeVirtualPad()
                    return@synchronized
                }
                // Presses during the open were mapped to touches: their releases now go to the pad
                synchronized(comboLock) {
                    comboRouter.clear()
                    buttonProcessor.releaseAll()
                }
            }
            applyExclusiveInput()
        }
    }

    /** Vendor ids of the gamepads Android lists (our own virtual DualSense counts as a Sony pad). */
    private fun connectedGamepadVendors(): List<Int> = (inputManager?.inputDeviceIds ?: IntArray(0)).toList().mapNotNull { id ->
        inputManager?.getInputDevice(id)?.takeIf {
            !it.isVirtual && (it.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
                it.sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK)
        }?.vendorId
    }

    /** True once Android lists a DualSense with our ids that wasn't there when this was called. */
    private fun newDualSenseWatcher(): () -> Boolean {
        fun dualSenses(): Set<Int> = inputManager?.inputDeviceIds?.filter { id ->
            inputManager.getInputDevice(id)?.let {
                it.vendorId == DualSenseMapping.VENDOR_ID && it.productId == DualSenseMapping.PRODUCT_ID
            } == true
        }?.toSet().orEmpty()
        val before = dualSenses()
        return { (dualSenses() - before).isNotEmpty() }
    }

    /** Writer thread: uinput died or stalled. Back to touches and the normal (or user-chosen) grab, once. */
    private fun onVirtualPadDead(pad: VirtualDualSense) {
        scope.launch(Dispatchers.IO) {
            if (virtualPad !== pad) return@launch
            ps5GaveUp = true
            closeVirtualPad()
            onPs5ModeFailed?.invoke()
            applyExclusiveInput()
        }
    }

    private fun closeVirtualPad() {
        val pad = synchronized(padLock) { virtualPad.also { virtualPad = null } } ?: return
        pad.releaseAll()
        pad.close()
    }

    /** Quitte le mode curseur (ex. surcouche impossible à afficher). */
    fun exitCursorMode() = setCursorMode(false)

    private fun setCursorMode(on: Boolean) {
        synchronized(cursorLock) {
            if (on == isCursorMode) return
            if (on) {
                // Comme pour la suspension de l'éditeur : les combos en cours sont oubliés, en
                // mode curseur les relâchements ne repassent pas par le chemin combo.
                comboRouter.clear()
                buttonProcessor.releaseAll()
                if (cursorX <= 0f && cursorY <= 0f) {
                    cursorX = injector.screenWidth / 2f
                    cursorY = injector.screenHeight / 2f
                }
                // Le pointeur joystick appartient encore à MovementProcessor : le curseur ne peut
                // pas s'en servir tant que le thread moteur ne l'a pas relâché.
                cursorPointerFree = false
                // Joystick et caméra sont relâchés par le thread moteur (processCursorFrame)
                isCursorMode = true
            } else {
                isCursorMode = false
                cursorTouchUp()
            }
        }
        onCursorModeChanged?.invoke(on)
    }

    private fun onCursorButtonDown(name: String) {
        var moved = false
        when (name) {
            cursorClickButton -> synchronized(cursorLock) {
                if (!isCursorTouching) {
                    isCursorTouching = true
                    moved = true
                    if (cursorPointerFree) {
                        injector.touchDown(CURSOR_POINTER, cursorX, cursorY)
                        cursorDownSent = true
                    }
                    // Sinon le pointeur joystick n'est pas encore relâché par le thread moteur :
                    // processCursorFrame() enverra le touchDown dès qu'il l'est, plutôt que de
                    // faire un down aussitôt suivi d'un up (clic perdu).
                }
            }
            cursorExitButton -> setCursorMode(false)
            "DPAD_UP", "DPAD_RIGHT" -> { changeCursorSpeed(CursorSpeed.STEP); moved = true }
            "DPAD_DOWN", "DPAD_LEFT" -> { changeCursorSpeed(-CursorSpeed.STEP); moved = true }
        }
        if (moved) onCursorMoved?.invoke()
    }

    private fun cursorTouchUp() {
        val changed = synchronized(cursorLock) {
            if (isCursorTouching) {
                isCursorTouching = false
                if (cursorDownSent) {
                    cursorDownSent = false
                    injector.touchUp(CURSOR_POINTER, cursorX, cursorY)
                }
                true
            } else false
        }
        if (changed) onCursorMoved?.invoke()
    }

    private fun changeCursorSpeed(delta: Float) {
        val steps = kotlin.math.round((cursorSpeed + delta) / CursorSpeed.STEP)
        val newSpeed = CursorSpeed.coerce(steps * CursorSpeed.STEP)
        cursorSpeed = newSpeed
        onCursorSpeedChanged?.invoke(newSpeed)
    }

    /** Thread moteur : déplace le curseur selon le stick le plus incliné. */
    /** The camera is not driven this frame: forget gyro motion so it can't jump in later (#22). */
    private fun dropGyro() {
        gyroSource.discard()
        gyroSmoothX = 0f
        gyroSmoothY = 0f
    }

    private fun processCursorFrame() {
        val now = System.nanoTime()
        if (!cursorPrepared) {
            movementProcessor.release()
            cameraProcessor.release()
            cursorPrepared = true
            cursorPointerFree = true
            lastCursorNanos = now
            // Un A pressé entre l'entrée en mode curseur et cette frame n'a pas pu être injecté
            // (pointeur joystick encore occupé) : il vient d'être libéré, on rattrape le clic ici.
            synchronized(cursorLock) {
                if (isCursorMode && isCursorTouching && !cursorDownSent) {
                    injector.touchDown(CURSOR_POINTER, cursorX, cursorY)
                    cursorDownSent = true
                }
            }
            return
        }
        val dt = ((now - lastCursorNanos) / 1_000_000_000f).coerceAtMost(0.05f)
        lastCursorNanos = now

        val leftMag = kotlin.math.hypot(lx, ly)
        val rightMag = kotlin.math.hypot(rx, ry)
        val useLeft = leftMag >= rightMag
        val sx = if (useLeft) lx else rx
        val sy = if (useLeft) ly else ry
        val mag = if (useLeft) leftMag else rightMag
        if (mag < CURSOR_DEADZONE) return

        // Courbe quadratique : précis près du centre, rapide stick à fond
        val norm = ((mag - CURSOR_DEADZONE) / (1f - CURSOR_DEADZONE)).coerceIn(0f, 1f)
        val step = CURSOR_BASE_PX_PER_SEC * cursorSpeed * norm * norm * dt
        synchronized(cursorLock) {
            if (!isCursorMode) return
            cursorX = (cursorX + sx / mag * step).coerceIn(0f, injector.screenWidth - 1f)
            cursorY = (cursorY + sy / mag * step).coerceIn(0f, injector.screenHeight - 1f)
            if (cursorDownSent) injector.touchMove(CURSOR_POINTER, cursorX, cursorY)
        }
        onCursorMoved?.invoke()
    }

    fun setProfile(profile: GameProfile) {
        currentProfile = profile
        exclusiveSetting = profile.settings.exclusiveController
        val ps5 = profile.settings.ps5ControllerMode
        if (ps5 && !ps5Setting) ps5GaveUp = false // switched on again: try again
        ps5Setting = ps5
        applyExclusiveInput()
        applyPs5Mode()
        cursorSpeed = CursorSpeed.coerce(profile.settings.cursorSpeed)
        cursorShortcut = CursorShortcut.buttons(profile.settings.cursorShortcut)
        cursorClickButton = profile.settings.cursorClickButton
        cursorExitButton = profile.settings.cursorExitButton
        // Snapshots immuables et isolés du modèle : la boucle engine lit ces copies
        // @Volatile, jamais mutées in-place, donc aucune data race avec l'UI/l'éditeur.
        movementProcessor.config = profile.joystick.copy()
        cameraProcessor.config = profile.camera.copy()
        buttonProcessor.updateButtons(profile.buttons)
        buttonProcessor.updateSettings(profile.settings)
    }

    fun start() {
        synchronized(lifecycleLock) {
            if (isRunning) return

            // Ensure previous thread is completely dead before launching a new one
            val oldThread = engineThread
            if (oldThread != null && oldThread.isAlive) {
                try {
                    oldThread.interrupt()
                    oldThread.join(300)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }

            if (isRunning) return
            isRunning = true
            checkConnectedGamepads()

            try {
                inputManager?.registerInputDeviceListener(deviceHotplugListener, InputDeviceCallbacks.handler)
            } catch (_: Exception) {}

            hapticManager?.registerListener()
            injector.connect()
            linuxReader.start()
            ps5GaveUp = false
            applyPs5Mode()

            val hz = currentProfile?.settings?.pollingRateHz ?: 120
            val targetHz = hz.coerceIn(30, 240)
            val intervalNanos = 1_000_000_000L / targetHz

            val thread = Thread({
                // Priorité Android temps-réel affichage : évite la préemption Linux par les jeux à 120 FPS
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
                } catch (e: Exception) {
                    android.util.Log.w("GamepadEngine", "Could not set URGENT_DISPLAY priority", e)
                }

                var nextFrameTimeNanos = System.nanoTime()
                var lastRecoilNanos = 0L
                val recoilIntervalNanos = 110_000_000L // 110ms (~545 RPM tactile recoil cadence)

                while (isRunning) {
                    try {
                        val cursorActive = isCursorMode
                        val isFiring = !cursorActive && (rtPressed || buttonProcessor.isFireActive())
                        val pad = virtualPad
                        if (isInjectionSuspended || pad != null) {
                            // PS5 controller mode: no touches, the sticks go to the virtual DualSense
                            if (!isInjectionSuspended) pad?.sticks(lx, ly, rx, ry)
                            dropGyro()
                            if (!suspendPrepared) {
                                movementProcessor.release()
                                cameraProcessor.release()
                                suspendPrepared = true
                            }
                        } else if (cursorActive) {
                            dropGyro()
                            processCursorFrame()
                        } else {
                            suspendPrepared = false
                            cursorPrepared = false
                            val isAds = ltPressed || buttonProcessor.isAdsActive()
                            // Drag mode (#64): the D-pad drags the finger too, like an arcade stick
                            val drag = movementProcessor.config.mode == MovementMode.DRAG
                            val moveX = if (drag) (lx + dpadAxis("DPAD_LEFT", "DPAD_RIGHT")).coerceIn(-1f, 1f) else lx
                            val moveY = if (drag) (ly + dpadAxis("DPAD_UP", "DPAD_DOWN")).coerceIn(-1f, 1f) else ly
                            if (buttonProcessor.hasAimButtons()) {
                                // MOBA profile: the right stick only drives the aim joystick of the game
                                // (the camera would press the fire zone). The left stick still walks.
                                cameraProcessor.release()
                                dropGyro()
                                movementProcessor.process(moveX, moveY, false, isFiring = isFiring)
                                buttonProcessor.processAimJoystick(rx, ry)
                            } else {
                                val camCfg = cameraProcessor.config
                                val isAimingOrCamera = isAds || isFiring || rightStickAims(rx, ry, camCfg)
                                movementProcessor.process(moveX, moveY, isAimingOrCamera, isFiring = isFiring)
                                var gyroDx = 0f
                                var gyroDy = 0f
                                if (camCfg.gyroApplies) {
                                    gyroSource.ensureStarted()
                                    gyroSource.consumeDelta(gyroDelta)
                                    val yaw = gyroDelta[0]
                                    val pitch = gyroDelta[1]
                                    val held = camCfg.gyroActivation == GyroActivation.ALWAYS || ltPressed || "BUTTON_L2" in pressedRawButtons
                                    if (held) {
                                        val sign = { invert: Boolean -> if (invert) -1f else 1f }
                                        val rawDx = -GyroSource.radiansToPixels(yaw, injector.screenWidth.toFloat(), camCfg.gyroSensitivity) * sign(camCfg.invertX)
                                        val rawDy = -GyroSource.radiansToPixels(pitch, injector.screenWidth.toFloat(), camCfg.gyroSensitivity) * sign(camCfg.invertY)
                                        gyroSmoothX = GyroSource.smooth(gyroSmoothX, rawDx, camCfg.gyroSmoothing)
                                        gyroSmoothY = GyroSource.smooth(gyroSmoothY, rawDy, camCfg.gyroSmoothing)
                                        gyroDx = gyroSmoothX
                                        gyroDy = gyroSmoothY
                                    } else {
                                        gyroSmoothX = 0f
                                        gyroSmoothY = 0f
                                    }
                                } else {
                                    if (gyroSource.running) gyroSource.stop()
                                    dropGyro()
                                }
                                cameraProcessor.process(rx, ry, isAiming = isAds, isFiring = isFiring, gyroDx = gyroDx, gyroDy = gyroDy)
                            }
                        }

                        val nowNanos = System.nanoTime()
                        buttonProcessor.processPendingTaps(nowNanos)

                        // Continuous firing gamepad rumble recoil
                        if (isFiring && !buttonProcessor.isRumbleMuted(nowNanos)) {
                            val hapticCfg = currentProfile?.settings
                            if (hapticCfg?.hapticFeedback == true && hapticCfg.hapticFire) {
                                if (nowNanos - lastRecoilNanos >= recoilIntervalNanos) {
                                    lastRecoilNanos = nowNanos
                                    hapticManager?.playFireHaptic(hapticCfg.hapticIntensity)
                                }
                            }
                        } else {
                            lastRecoilNanos = 0L
                        }

                        nextFrameTimeNanos += intervalNanos
                        val sleepNanos = nextFrameTimeNanos - nowNanos

                        if (sleepNanos > 100_000L) {
                            highPrecisionSleep(sleepNanos)
                        } else if (sleepNanos < -intervalNanos * 2) {
                            // Reset clock if severely lagging behind
                            nextFrameTimeNanos = nowNanos
                        } else {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                Thread.onSpinWait()
                            }
                        }
                    } catch (e: Exception) {
                        // Ne jamais laisser une frame défectueuse faire planter le process en pleine partie
                        android.util.Log.e("GamepadEngine", "Frame processing error", e)
                    }
                }
            }, "GamepadEngineLoop")

            engineThread = thread
            thread.start()
        }
    }

    /**
     * Sommeil haute précision à 2 phases pour 120 Hz / 240 Hz sur thread dédié :
     * 1. Micro-park nanoseconde sans consommation CPU (LockSupport.parkNanos) au niveau OS (Linux clock_nanosleep).
     * 2. Micro-spinlock final (< 50µs) avec Thread.onSpinWait() pour la précision sub-microseconde sans surchauffe.
     */
    private fun highPrecisionSleep(targetNanos: Long) {
        val start = System.nanoTime()
        // Phase 1: Micro-park haute résolution au niveau OS (Linux clock_nanosleep)
        val parkNanos = targetNanos - 50_000L
        if (parkNanos > 80_000L) {
            java.util.concurrent.locks.LockSupport.parkNanos(parkNanos)
        }
        // Phase 2: Spinlock final ultra court (< 50µs)
        while (System.nanoTime() - start < targetNanos) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Thread.onSpinWait()
            }
        }
    }

    fun stop() {
        val threadToJoin: Thread?
        synchronized(lifecycleLock) {
            if (!isRunning && engineThread == null) return
            isRunning = false
            try {
                inputManager?.unregisterInputDeviceListener(deviceHotplugListener)
            } catch (_: Exception) {}
            linuxReader.stop()
            gyroSource.stop()
            closeVirtualPad()
            resetAllInputs()
            hapticManager?.release()

            threadToJoin = engineThread
            engineThread = null
            threadToJoin?.interrupt()
        }

        try {
            threadToJoin?.join(300)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        // Libération immédiate et inconditionnelle des pointeurs physiques
        injector.resetAllPointers()
    }

    /**
     * Appelé par OverlayService quand Shizuku redevient RUNNING_AUTHORIZED alors que le
     * moteur est actif : rebranche l'injecteur ET relance le lecteur /dev/input (ses
     * sous-processus `cat` meurent avec le binder Shizuku).
     */
    fun onShizukuReconnected() {
        if (!isRunning) return
        injector.connect()
        linuxReader.restart()
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isRunning) return false
        val action = event.action
        val btnName = GamepadKeys.buttonName(event) ?: return false

        when (action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    onRawButtonDown(btnName)
                }
                return true
            }
            KeyEvent.ACTION_UP -> {
                onRawButtonUp(btnName)
                return true
            }
        }
        return false
    }

    fun handleMotionEvent(event: MotionEvent): Boolean {
        if (!isRunning) return false
        if ((event.source and InputDevice.SOURCE_JOYSTICK) == 0 &&
            (event.source and InputDevice.SOURCE_GAMEPAD) == 0) {
            return false
        }

        // 1. Left Stick (Movement)
        lx = event.getAxisValue(MotionEvent.AXIS_X)
        ly = event.getAxisValue(MotionEvent.AXIS_Y)

        // 2. Right Stick (Camera)
        var newRx = event.getAxisValue(MotionEvent.AXIS_Z)
        var newRy = event.getAxisValue(MotionEvent.AXIS_RZ)
        if (newRx == 0.0f && newRy == 0.0f) {
            // Some controllers use RX / RY
            newRx = event.getAxisValue(MotionEvent.AXIS_RX)
            newRy = event.getAxisValue(MotionEvent.AXIS_RY)
        }
        rx = newRx
        ry = newRy

        // 3. Triggers (LT / RT)
        val ltVal = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
        val rtVal = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))

        val ltNow = ltVal > TRIGGER_THRESHOLD
        if (ltNow != ltPressed) {
            ltPressed = ltNow
            if (ltPressed) onRawButtonDown("BUTTON_L2")
            else onRawButtonUp("BUTTON_L2")
        }

        val rtNow = rtVal > TRIGGER_THRESHOLD
        if (rtNow != rtPressed) {
            rtPressed = rtNow
            if (rtPressed) onRawButtonDown("BUTTON_R2")
            else onRawButtonUp("BUTTON_R2")
        }

        // 4. Hat D-Pad (AXIS_HAT_X, AXIS_HAT_Y)
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)

        val upNow = hatY <= -0.4f
        if (upNow != hatUp) {
            hatUp = upNow
            if (hatUp) onRawButtonDown("DPAD_UP") else onRawButtonUp("DPAD_UP")
        }

        val downNow = hatY >= 0.4f
        if (downNow != hatDown) {
            hatDown = downNow
            if (hatDown) onRawButtonDown("DPAD_DOWN") else onRawButtonUp("DPAD_DOWN")
        }

        val leftNow = hatX <= -0.4f
        if (leftNow != hatLeft) {
            hatLeft = leftNow
            if (hatLeft) onRawButtonDown("DPAD_LEFT") else onRawButtonUp("DPAD_LEFT")
        }

        val rightNow = hatX >= 0.4f
        if (rightNow != hatRight) {
            hatRight = rightNow
            if (hatRight) onRawButtonDown("DPAD_RIGHT") else onRawButtonUp("DPAD_RIGHT")
        }

        return true
    }
}
