package com.kinou.gameassist.engine

import com.kinou.gameassist.data.model.ButtonConfig
import com.kinou.gameassist.data.model.ButtonHaptic
import com.kinou.gameassist.data.model.ButtonMode
import com.kinou.gameassist.data.model.ButtonRole
import com.kinou.gameassist.data.model.GameSettings
import com.kinou.gameassist.injector.ShizukuTouchInjector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ButtonProcessorTest {

    private lateinit var injector: ShizukuTouchInjector
    private lateinit var processor: ButtonProcessor

    @Before
    fun setUp() {
        injector = ShizukuTouchInjector()
        processor = ButtonProcessor(
            injector = injector,
            scope = CoroutineScope(Dispatchers.Unconfined),
            hapticManager = null
        )
    }

    @Test
    fun testFindComboRequiresHeldModifier() {
        processor.updateButtons(listOf(
            ButtonConfig(id = "btn_x", label = "X", gamepadButton = "BUTTON_X", x = 0.5f, y = 0.5f),
            ButtonConfig(id = "btn_r1_x", label = "R1+X", gamepadButton = "BUTTON_R1+BUTTON_X", x = 0.6f, y = 0.5f),
            ButtonConfig(id = "btn_l1_x", label = "L1+X", gamepadButton = "BUTTON_L1+BUTTON_X", x = 0.7f, y = 0.5f)
        ))

        assertEquals("BUTTON_R1+BUTTON_X", processor.findCombo("BUTTON_X", setOf("BUTTON_R1", "BUTTON_X")))
        assertEquals("BUTTON_L1+BUTTON_X", processor.findCombo("BUTTON_X", setOf("BUTTON_L1", "BUTTON_X")))
        assertNull(processor.findCombo("BUTTON_X", setOf("BUTTON_X")))
        assertNull(processor.findCombo("BUTTON_Y", setOf("BUTTON_R1", "BUTTON_Y")))
        // The modifier alone is not a trigger
        assertNull(processor.findCombo("BUTTON_R1", setOf("BUTTON_R1", "BUTTON_X")))
    }

    @Test
    fun testComboButtonIsIndependentOfPlainButton() {
        processor.updateButtons(listOf(
            ButtonConfig(id = "btn_x", label = "Aim", gamepadButton = "BUTTON_X", x = 0.5f, y = 0.5f,
                mode = ButtonMode.HOLD, role = ButtonRole.ADS),
            ButtonConfig(id = "btn_r1_x", label = "Fire", gamepadButton = "BUTTON_R1+BUTTON_X", x = 0.6f, y = 0.5f,
                mode = ButtonMode.HOLD, role = ButtonRole.FIRE)
        ))

        processor.onButtonDown("BUTTON_R1+BUTTON_X")
        assertTrue(processor.isFireActive())
        assertFalse(processor.isAdsActive())

        processor.onButtonUp("BUTTON_R1+BUTTON_X")
        assertFalse(processor.isFireActive())
    }

    @Test
    fun testCombosRebuiltOnProfileUpdate() {
        processor.updateButtons(listOf(
            ButtonConfig(id = "btn_r1_b", label = "R1+B", gamepadButton = "BUTTON_R1+BUTTON_B", x = 0.5f, y = 0.5f)
        ))
        assertNotNull(processor.findCombo("BUTTON_B", setOf("BUTTON_R1", "BUTTON_B")))

        processor.updateButtons(emptyList())
        assertNull(processor.findCombo("BUTTON_B", setOf("BUTTON_R1", "BUTTON_B")))
    }

    @Test
    fun testButtonDownAndUpLifecycle() {
        val btnFire = ButtonConfig(
            id = "btn_fire_1",
            label = "Fire",
            gamepadButton = "BUTTON_R2",
            x = 0.8f,
            y = 0.5f,
            mode = ButtonMode.HOLD,
            role = ButtonRole.FIRE
        )
        processor.updateButtons(listOf(btnFire))

        assertFalse(processor.isFireActive())

        processor.onButtonDown("BUTTON_R2")
        assertTrue(processor.isFireActive())

        processor.onButtonUp("BUTTON_R2")
        assertFalse(processor.isFireActive())
    }

    @Test
    fun testHotSwitchOrphanedPointerReconciliation() {
        val btnAdsOld = ButtonConfig(
            id = "btn_ads_old",
            label = "Aim",
            gamepadButton = "BUTTON_L2",
            x = 0.2f,
            y = 0.5f,
            mode = ButtonMode.HOLD,
            role = ButtonRole.ADS
        )
        processor.updateButtons(listOf(btnAdsOld))

        // Press down L2 in the old profile
        processor.onButtonDown("BUTTON_L2")
        assertTrue(processor.isAdsActive())

        // Hot-switch to a new profile with a different button ID or different mappings
        val btnAdsNew = ButtonConfig(
            id = "btn_ads_new",
            label = "Scope",
            gamepadButton = "BUTTON_L2",
            x = 0.25f,
            y = 0.55f,
            mode = ButtonMode.HOLD,
            role = ButtonRole.ADS
        )
        processor.updateButtons(listOf(btnAdsNew))

        // Orphaned pointer from old profile must have been reconciled and cleaned up
        assertFalse(processor.isAdsActive())

        // Physical release of the previous button should not crash or corrupt counters
        processor.onButtonUp("BUTTON_L2")
        assertFalse(processor.isAdsActive())

        // New press should work cleanly
        processor.onButtonDown("BUTTON_L2")
        assertTrue(processor.isAdsActive())
        processor.onButtonUp("BUTTON_L2")
        assertFalse(processor.isAdsActive())
    }

    @Test
    fun testReleaseAllClearsActiveState() {
        val btnA = ButtonConfig(
            id = "btn_jump",
            label = "Jump",
            gamepadButton = "BUTTON_A",
            x = 0.9f,
            y = 0.8f,
            mode = ButtonMode.HOLD,
            role = ButtonRole.NORMAL
        )
        processor.updateButtons(listOf(btnA))
        processor.onButtonDown("BUTTON_A")

        processor.releaseAll()
        assertFalse(processor.isFireActive())
        assertFalse(processor.isAdsActive())
    }

    @Test
    fun testTapModePendingProcessing() {
        val btnReload = ButtonConfig(
            id = "btn_reload",
            label = "Reload",
            gamepadButton = "BUTTON_X",
            x = 0.85f,
            y = 0.65f,
            mode = ButtonMode.TAP,
            role = ButtonRole.RELOAD
        )
        processor.updateButtons(listOf(btnReload))

        processor.onButtonDown("BUTTON_X")
        assertTrue(processor.isButtonActive { it.id == "btn_reload" })

        // Process pending taps after release delay (e.g. +200ms)
        val futureTimeNanos = System.nanoTime() + 200_000_000L
        processor.processPendingTaps(futureTimeNanos)

        assertFalse(processor.isButtonActive { it.id == "btn_reload" })
    }

    @Test
    fun testMultipleButtonsConcurrentPress() {
        val btnJump = ButtonConfig(id = "jump", label = "Jump", gamepadButton = "BUTTON_A", x = 0.9f, y = 0.8f)
        val btnCrouch = ButtonConfig(id = "crouch", label = "Crouch", gamepadButton = "BUTTON_B", x = 0.85f, y = 0.85f)
        val btnProne = ButtonConfig(id = "prone", label = "Prone", gamepadButton = "BUTTON_Y", x = 0.80f, y = 0.90f)

        processor.updateButtons(listOf(btnJump, btnCrouch, btnProne))

        processor.onButtonDown("BUTTON_A")
        processor.onButtonDown("BUTTON_B")
        processor.onButtonDown("BUTTON_Y")

        assertTrue(processor.isButtonActive { it.id == "jump" })
        assertTrue(processor.isButtonActive { it.id == "crouch" })
        assertTrue(processor.isButtonActive { it.id == "prone" })

        processor.onButtonUp("BUTTON_B")
        assertTrue(processor.isButtonActive { it.id == "jump" })
        assertFalse(processor.isButtonActive { it.id == "crouch" })
        assertTrue(processor.isButtonActive { it.id == "prone" })

        processor.onButtonUp("BUTTON_A")
        processor.onButtonUp("BUTTON_Y")
        assertFalse(processor.isButtonActive { it.id == "jump" })
        assertFalse(processor.isButtonActive { it.id == "prone" })
    }

    @Test
    fun testUnmappedButtonIgnored() {
        val btnA = ButtonConfig(id = "jump", label = "Jump", gamepadButton = "BUTTON_A", x = 0.9f, y = 0.8f)
        processor.updateButtons(listOf(btnA))

        // Triggering unmapped buttons should not throw and not activate anything
        processor.onButtonDown("BUTTON_UNKNOWN")
        processor.onButtonDown("DPAD_UP")
        assertFalse(processor.isButtonActive { true })

        processor.onButtonUp("BUTTON_UNKNOWN")
    }

    @Test
    fun testRoleStaticDetection() {
        // Fire button detections
        val fireExplicit = ButtonConfig(id = "1", label = "X", gamepadButton = "BUTTON_A", x = 0.5f, y = 0.5f, role = ButtonRole.FIRE)
        val fireByKeyword = ButtonConfig(id = "tir_principal", label = "Shoot", gamepadButton = "BUTTON_A", x = 0.5f, y = 0.5f)
        val fireByTrigger = ButtonConfig(id = "btn_1", label = "Action", gamepadButton = "BUTTON_R2", x = 0.5f, y = 0.5f)
        assertTrue(ButtonProcessor.isFireButtonStatic(fireExplicit))
        assertTrue(ButtonProcessor.isFireButtonStatic(fireByKeyword))
        assertTrue(ButtonProcessor.isFireButtonStatic(fireByTrigger))

        // ADS button detections
        val adsExplicit = ButtonConfig(id = "2", label = "X", gamepadButton = "BUTTON_A", x = 0.5f, y = 0.5f, role = ButtonRole.ADS)
        val adsByKeyword = ButtonConfig(id = "btn_scope", label = "Visee", gamepadButton = "BUTTON_A", x = 0.5f, y = 0.5f)
        val adsByTrigger = ButtonConfig(id = "btn_2", label = "Action", gamepadButton = "BUTTON_L2", x = 0.5f, y = 0.5f)
        assertTrue(ButtonProcessor.isAdsButtonStatic(adsExplicit))
        assertTrue(ButtonProcessor.isAdsButtonStatic(adsByKeyword))
        assertTrue(ButtonProcessor.isAdsButtonStatic(adsByTrigger))

        // Reload button detections
        val reloadExplicit = ButtonConfig(id = "3", label = "X", gamepadButton = "BUTTON_A", x = 0.5f, y = 0.5f, role = ButtonRole.RELOAD)
        val reloadByKeyword = ButtonConfig(id = "btn_reload", label = "Recharge", gamepadButton = "BUTTON_X", x = 0.5f, y = 0.5f)
        assertTrue(ButtonProcessor.isReloadButtonStatic(reloadExplicit))
        assertTrue(ButtonProcessor.isReloadButtonStatic(reloadByKeyword))
    }

    @Test
    fun testTacticalShortcutCallbacks() {
        var recoilToggled = false
        var strafeToggled = false
        var profileSwitched = false

        processor.onToggleRecoil = { recoilToggled = true }
        processor.onToggleStrafe = { strafeToggled = true }
        processor.onSwitchProfile = { profileSwitched = true }

        val btnRecoil = ButtonConfig(id = "p1", label = "P1 Recoil", gamepadButton = "BUTTON_PADDLE1", x = 0.5f, y = 0.5f, role = ButtonRole.TOGGLE_RECOIL)
        val btnStrafe = ButtonConfig(id = "p2", label = "P2 Strafe", gamepadButton = "BUTTON_PADDLE2", x = 0.5f, y = 0.5f, role = ButtonRole.TOGGLE_STRAFE)
        val btnSwitch = ButtonConfig(id = "p3", label = "P3 Profile", gamepadButton = "BUTTON_PADDLE3", x = 0.5f, y = 0.5f, role = ButtonRole.SWITCH_PROFILE)

        processor.updateButtons(listOf(btnRecoil, btnStrafe, btnSwitch))

        processor.onButtonDown("BUTTON_PADDLE1")
        assertTrue(recoilToggled)

        processor.onButtonDown("BUTTON_PADDLE2")
        assertTrue(strafeToggled)

        processor.onButtonDown("BUTTON_PADDLE3")
        assertTrue(profileSwitched)
    }

    @Test
    fun testPaddleButtonMapping() {
        val btnP4 = ButtonConfig(id = "p4", label = "P4 Slide", gamepadButton = "BUTTON_PADDLE4", x = 0.7f, y = 0.8f, mode = ButtonMode.HOLD)
        processor.updateButtons(listOf(btnP4))

        assertFalse(processor.isButtonActive { it.id == "p4" })
        processor.onButtonDown("BUTTON_PADDLE4")
        assertTrue(processor.isButtonActive { it.id == "p4" })
        processor.onButtonUp("BUTTON_PADDLE4")
        assertFalse(processor.isButtonActive { it.id == "p4" })
    }

    @Test
    fun testReleaseAllCancelsRapidFireAndClearsPointers() {
        val btnFire = ButtonConfig(
            id = "btn_fire_rapid",
            label = "Rapid Fire",
            gamepadButton = "BUTTON_R2",
            x = 0.8f,
            y = 0.5f,
            mode = ButtonMode.RAPID_FIRE,
            role = ButtonRole.FIRE,
            rapidFireRateHz = 10
        )
        processor.updateButtons(listOf(btnFire))

        processor.onButtonDown("BUTTON_R2")
        assertTrue(processor.isFireActive())

        // Simule une déconnexion inattendue sans événement UP
        processor.releaseAll()

        assertFalse(processor.isFireActive())
        assertFalse(processor.isButtonActive { it.id == "btn_fire_rapid" })
    }

    @Test
    fun testRapidFireConsecutivePressDoesNotCorruptPointerPool() {
        val btnFire = ButtonConfig(
            id = "btn_fire_rapid",
            label = "Rapid Fire",
            gamepadButton = "BUTTON_R2",
            x = 0.8f,
            y = 0.5f,
            mode = ButtonMode.RAPID_FIRE,
            role = ButtonRole.FIRE,
            rapidFireRateHz = 10
        )
        processor.updateButtons(listOf(btnFire))

        // Premier appui Down
        processor.onButtonDown("BUTTON_R2")
        assertTrue(processor.isFireActive())
        assertTrue(processor.isButtonActive { it.id == "btn_fire_rapid" })

        // Second appui Down immédiat sans UP (re-trigger / hot reload)
        processor.onButtonDown("BUTTON_R2")
        assertTrue(processor.isFireActive())
        assertTrue(processor.isButtonActive { it.id == "btn_fire_rapid" })

        // Relâchement normal
        processor.onButtonUp("BUTTON_R2")
        assertFalse(processor.isFireActive())
        assertFalse(processor.isButtonActive { it.id == "btn_fire_rapid" })
    }

    @Test
    fun aButtonWithVibrationOffNeverRumbles() {
        // R2 fires on foot but is the gas pedal in a car: its rumble can be turned off alone
        val r2 = ButtonConfig(id = "gas", label = "Gas", gamepadButton = "BUTTON_R2", x = 0.5f, y = 0.5f, haptic = ButtonHaptic.OFF)
        val fire = r2.copy(id = "fire", haptic = ButtonHaptic.ON)
        val reload = ButtonConfig(id = "r", label = "R", gamepadButton = "BUTTON_X", x = 0.5f, y = 0.5f, role = ButtonRole.RELOAD)
        val settings = GameSettings()

        assertEquals(ButtonProcessor.PressRumble.NONE, ButtonProcessor.pressRumble(r2, settings))
        assertEquals(ButtonProcessor.PressRumble.FIRE, ButtonProcessor.pressRumble(fire, settings))
        assertEquals(ButtonProcessor.PressRumble.RELOAD, ButtonProcessor.pressRumble(reload, settings))
        assertEquals(ButtonProcessor.PressRumble.NONE, ButtonProcessor.pressRumble(reload.copy(haptic = ButtonHaptic.OFF), settings))
        assertEquals("the profile switch still rules", ButtonProcessor.PressRumble.NONE,
            ButtonProcessor.pressRumble(fire, GameSettings(hapticFire = false)))
    }

    @Test
    fun holdingAQuietButtonKeepsTheFiringRumbleQuiet() {
        processor.updateButtons(listOf(
            ButtonConfig(id = "gas", label = "Gas", gamepadButton = "BUTTON_R2", x = 0.5f, y = 0.5f, haptic = ButtonHaptic.OFF),
            ButtonConfig(id = "jump", label = "Jump", gamepadButton = "BUTTON_A", x = 0.6f, y = 0.5f)
        ))

        processor.onButtonDown("BUTTON_A")
        assertFalse(processor.isRumbleMuted(System.nanoTime()))

        processor.onButtonDown("BUTTON_R2")
        assertTrue("still counts as firing", processor.isFireActive())
        assertTrue(processor.isRumbleMuted(System.nanoTime()))

        processor.onButtonUp("BUTTON_R2")
        assertFalse(processor.isRumbleMuted(System.nanoTime()))
    }

    @Test
    fun aShortTapsButtonRumblesOnATapButNotOnALongHold() {
        // R2 is fire on foot (quick taps) and the gas pedal in a car (long holds)
        val r2 = ButtonConfig(id = "r2", label = "R2", gamepadButton = "BUTTON_R2", x = 0.5f, y = 0.5f, haptic = ButtonHaptic.TAPS)
        val settings = GameSettings()

        assertEquals(ButtonProcessor.PressRumble.FIRE, ButtonProcessor.pressRumble(r2, settings))
        assertEquals(ButtonProcessor.PressRumble.FIRE, ButtonProcessor.pressRumble(r2, settings, 300_000_000L))
        assertEquals(ButtonProcessor.PressRumble.NONE, ButtonProcessor.pressRumble(r2, settings, 1_000_000_000L))
    }

    @Test
    fun theFiringRumbleStopsWhenAShortTapsButtonIsHeldLong() {
        processor.updateButtons(listOf(
            ButtonConfig(id = "r2", label = "R2", gamepadButton = "BUTTON_R2", x = 0.5f, y = 0.5f, haptic = ButtonHaptic.TAPS)
        ))

        processor.onButtonDown("BUTTON_R2")
        val pressed = System.nanoTime()

        assertFalse("a short tap still rumbles", processor.isRumbleMuted(pressed + 100_000_000L))
        assertTrue("a long hold goes quiet", processor.isRumbleMuted(pressed + 1_000_000_000L))
        processor.onButtonUp("BUTTON_R2")
        assertFalse(processor.isRumbleMuted(pressed + 1_000_000_000L))
    }

    private fun recordRumbles(): MutableList<ButtonProcessor.PressRumble> {
        val played = mutableListOf<ButtonProcessor.PressRumble>()
        processor.playRumble = { if (it != ButtonProcessor.PressRumble.NONE) played += it }
        return played
    }

    @Test
    fun pressingAButtonPlaysOnlyTheRumbleItsVibrateSettingAllows() {
        processor.updateButtons(listOf(
            ButtonConfig(id = "gas", label = "Gas", gamepadButton = "BUTTON_R2", x = 0.5f, y = 0.5f, haptic = ButtonHaptic.OFF),
            ButtonConfig(id = "shoot", label = "Shoot", gamepadButton = "BUTTON_R1", x = 0.6f, y = 0.5f, role = ButtonRole.FIRE),
            ButtonConfig(id = "mag", label = "Mag", gamepadButton = "BUTTON_X", x = 0.7f, y = 0.5f, role = ButtonRole.RELOAD),
            ButtonConfig(id = "mag2", label = "Mag2", gamepadButton = "BUTTON_Y", x = 0.8f, y = 0.5f, role = ButtonRole.RELOAD, haptic = ButtonHaptic.OFF)
        ))
        val played = recordRumbles()

        processor.onButtonDown("BUTTON_R2")
        processor.onButtonDown("BUTTON_Y")
        assertEquals("a quiet button plays nothing", emptyList<ButtonProcessor.PressRumble>(), played)

        processor.onButtonDown("BUTTON_R1")
        processor.onButtonDown("BUTTON_X")
        assertEquals(listOf(ButtonProcessor.PressRumble.FIRE, ButtonProcessor.PressRumble.RELOAD), played)
    }

    @Test
    fun theFiringRumblePlaysEveryRecoilIntervalUnlessMuted() {
        processor.updateButtons(listOf(
            ButtonConfig(id = "gas", label = "Gas", gamepadButton = "BUTTON_R2", x = 0.5f, y = 0.5f, haptic = ButtonHaptic.OFF)
        ))
        val played = recordRumbles()
        val t = System.nanoTime()

        processor.tickFiringRumble(isFiring = true, nowNanos = t)
        processor.tickFiringRumble(isFiring = true, nowNanos = t + 50_000_000L)
        processor.tickFiringRumble(isFiring = true, nowNanos = t + ButtonProcessor.RECOIL_INTERVAL_NANOS)
        assertEquals(listOf(ButtonProcessor.PressRumble.FIRE, ButtonProcessor.PressRumble.FIRE), played)

        played.clear()
        processor.onButtonDown("BUTTON_R2")
        processor.tickFiringRumble(isFiring = true, nowNanos = t + 1_000_000_000L)
        assertEquals("held quiet R2 keeps the firing rumble quiet", emptyList<ButtonProcessor.PressRumble>(), played)

        processor.updateSettings(GameSettings(hapticFire = false))
        processor.onButtonUp("BUTTON_R2")
        processor.tickFiringRumble(isFiring = true, nowNanos = t + 2_000_000_000L)
        assertEquals("the profile switch still rules", emptyList<ButtonProcessor.PressRumble>(), played)
    }

    @Test
    fun aQuietTapR2StaysQuietWhileHeldAfterItsTouchEnds() {
        // TAP mode lifts the touch after ~80 ms, but R2 is still held and still counts as firing
        processor.updateButtons(listOf(
            ButtonConfig(id = "gas", label = "Gas", gamepadButton = "BUTTON_R2", x = 0.5f, y = 0.5f,
                mode = ButtonMode.TAP, haptic = ButtonHaptic.OFF)
        ))
        val played = recordRumbles()

        processor.onButtonDown("BUTTON_R2")
        val later = System.nanoTime() + 1_000_000_000L
        processor.processPendingTaps(later)
        assertFalse("the tap touch has ended", processor.isButtonActive { it.id == "gas" })

        processor.tickFiringRumble(isFiring = true, nowNanos = later)
        assertEquals(emptyList<ButtonProcessor.PressRumble>(), played)

        processor.onButtonUp("BUTTON_R2")
        processor.tickFiringRumble(isFiring = true, nowNanos = later + 1)
        assertEquals("released: the firing rumble is back", listOf(ButtonProcessor.PressRumble.FIRE), played)
    }

    @Test
    fun aQuietButtonDoesNotSilenceAnotherFireButton() {
        processor.updateButtons(listOf(
            ButtonConfig(id = "gas", label = "Gas", gamepadButton = "BUTTON_R2", x = 0.5f, y = 0.5f, haptic = ButtonHaptic.OFF),
            ButtonConfig(id = "jump", label = "Jump", gamepadButton = "BUTTON_A", x = 0.6f, y = 0.5f, haptic = ButtonHaptic.OFF),
            ButtonConfig(id = "shoot", label = "Shoot", gamepadButton = "BUTTON_R1", x = 0.7f, y = 0.5f, role = ButtonRole.FIRE)
        ))
        val played = recordRumbles()
        val t = System.nanoTime()

        processor.onButtonDown("BUTTON_A")
        assertFalse("a quiet button that is not a fire button mutes nothing", processor.isRumbleMuted(t))

        processor.onButtonDown("BUTTON_R2")
        assertTrue(processor.isRumbleMuted(t))

        processor.onButtonDown("BUTTON_R1")
        played.clear()
        assertFalse("the vibrating fire button keeps its rumble", processor.isRumbleMuted(t))
        processor.tickFiringRumble(isFiring = true, nowNanos = t)
        assertEquals(listOf(ButtonProcessor.PressRumble.FIRE), played)
    }
}
