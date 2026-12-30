package com.kinou.gameassist

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import com.kinou.gameassist.data.community.CommunityApiClient
import com.kinou.gameassist.data.language.LanguageManager
import com.kinou.gameassist.data.model.GameProfile
import com.kinou.gameassist.data.repository.ProfileRepository
import com.kinou.gameassist.injector.ShizukuManager
import com.kinou.gameassist.service.OverlayService
import com.kinou.gameassist.util.profileAfterDelete
import com.kinou.gameassist.util.shouldPushLiveProfileUpdate
import com.kinou.gameassist.ui.ProfileSelection
import com.kinou.gameassist.ui.screens.BugReportScreen
import com.kinou.gameassist.ui.screens.CommunityScreen
import com.kinou.gameassist.ui.screens.GamepadTestScreen
import com.kinou.gameassist.ui.screens.HomeScreen
import com.kinou.gameassist.ui.screens.ProfileEditScreen
import com.kinou.gameassist.ui.screens.ProfileEditorScreen
import com.kinou.gameassist.ui.screens.VisualHudEditorScreen
import com.kinou.gameassist.ui.theme.*

/** Who handles gamepad events in [MainActivity]: its visualizer, or the in-app HUD editor (#29). */
internal object GamepadHandoff {
    fun editorOwnsGamepad(screen: Screen): Boolean = screen == Screen.VISUAL_HUD_EDITOR

    /** Live pressed/axis state is dropped only when the editor takes over. */
    fun clearsLiveState(wasOwned: Boolean, nowOwned: Boolean): Boolean = nowOwned && !wasOwned
}

enum class Screen {
    HOME,
    PROFILES,
    COMMUNITY,
    GAMEPAD_TEST,
    VISUAL_HUD_EDITOR,
    BUG_REPORT,
    PROFILE_EDIT
}

class MainActivity : AppCompatActivity() {

    companion object {
        private const val INTERVAL_BUFFER_CAPACITY = 50
    }

    private lateinit var repository: ProfileRepository

    // Live Gamepad Tester States
    private val liveLx = mutableFloatStateOf(0f)
    private val liveLy = mutableFloatStateOf(0f)
    private val liveRx = mutableFloatStateOf(0f)
    private val liveRy = mutableFloatStateOf(0f)
    private val pressedButtons = mutableStateListOf<String>()

    // Polling Rate & Latency Tracking States (Zero-allocation circular buffer)
    private val livePollingHz = mutableFloatStateOf(0f)
    private val livePeakHz = mutableFloatStateOf(0f)
    private val liveLatencyMs = mutableFloatStateOf(0f)
    private val liveJitterMs = mutableFloatStateOf(0f)
    private val liveSampleCount = mutableIntStateOf(0)
    private var lastEventNano: Long = 0L
    // True while the in-app HUD editor is on screen: it learns gamepad keys itself, so the
    // activity must not consume those events.
    @Volatile private var editorOwnsGamepad = false
        set(value) {
            // Releases and neutral axes stop reaching this activity while the editor owns the
            // gamepad, so drop the live state instead of leaving buttons stuck "pressed".
            if (GamepadHandoff.clearsLiveState(field, value)) {
                pressedButtons.clear()
                pendingLx = 0f; pendingLy = 0f; pendingRx = 0f; pendingRy = 0f
                flushUiStates()
            }
            field = value
        }
    private val recentIntervalsNs = LongArray(INTERVAL_BUFFER_CAPACITY)
    private var intervalBufferHead = 0
    private var intervalBufferCount = 0

    // High-frequency UI throttle (~30 FPS / 33ms) to prevent Main Thread Compose saturation
    private var lastUiUpdateTimeMs: Long = 0L
    private var pendingLx = 0f
    private var pendingLy = 0f
    private var pendingRx = 0f
    private var pendingRy = 0f
    private val uiHandler = Handler(Looper.getMainLooper())
    private val flushPendingUiRunnable = Runnable { flushUiStates() }

    private fun recordEventTiming() {
        val now = System.nanoTime()
        if (lastEventNano > 0L) {
            val deltaNs = now - lastEventNano
            // Filter realistic active input intervals (0.5ms to 300ms)
            if (deltaNs in 500_000L..300_000_000L) {
                recentIntervalsNs[intervalBufferHead] = deltaNs
                intervalBufferHead = (intervalBufferHead + 1) % INTERVAL_BUFFER_CAPACITY
                if (intervalBufferCount < INTERVAL_BUFFER_CAPACITY) {
                    intervalBufferCount++
                }
            }
        }
        lastEventNano = now
    }

    private fun flushUiStates() {
        liveLx.floatValue = pendingLx
        liveLy.floatValue = pendingLy
        liveRx.floatValue = pendingRx
        liveRy.floatValue = pendingRy

        val count = intervalBufferCount
        if (count > 0) {
            liveSampleCount.intValue += 1
            var sumNs = 0.0
            for (i in 0 until count) {
                sumNs += recentIntervalsNs[i]
            }
            val avgDeltaNs = sumNs / count
            if (avgDeltaNs > 0) {
                val hz = (1_000_000_000.0 / avgDeltaNs).toFloat()
                livePollingHz.floatValue = hz
                if (hz > livePeakHz.floatValue) {
                    livePeakHz.floatValue = hz
                }
                liveLatencyMs.floatValue = (avgDeltaNs / 1_000_000.0).toFloat()

                var varianceSum = 0.0
                for (i in 0 until count) {
                    val diff = (recentIntervalsNs[i] - avgDeltaNs) / 1_000_000.0
                    varianceSum += diff * diff
                }
                liveJitterMs.floatValue = kotlin.math.sqrt(varianceSum / count).toFloat()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LanguageManager.init(this)
        repository = ProfileRepository.getInstance(this)
        ShizukuManager.init()

        // Anonymous telemetry heartbeat on app launch
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                CommunityApiClient(this@MainActivity).sendTelemetryPing(BuildConfig.VERSION_NAME)
            } catch (_: Exception) {}
        }

        setContent {
            GameAssistTheme {
                // Android can restart the activity while a file picker is open on top of the profiles screen: its
                // answer (export, import) is lost unless that screen comes back. The others restart from Home.
                val screenSaver = remember {
                    Saver<Screen, Boolean>(save = { it == Screen.PROFILES }, restore = { if (it) Screen.PROFILES else Screen.HOME })
                }
                var currentScreen by rememberSaveable(stateSaver = screenSaver) { mutableStateOf(Screen.HOME) }
                val profiles by repository.profilesFlow.collectAsState()
                var selectedProfile by remember { mutableStateOf<GameProfile?>(null) }
                var editTargetProfile by remember { mutableStateOf<GameProfile?>(null) }
                var visualEditorOrigin by remember { mutableStateOf(Screen.PROFILES) }
                val isServiceRunning by OverlayService.isServiceRunningFlow.collectAsState()
                val runningProfileId by OverlayService.activeProfileIdFlow.collectAsState()

                LaunchedEffect(currentScreen) { editorOwnsGamepad = GamepadHandoff.editorOwnsGamepad(currentScreen) }
                DisposableEffect(Unit) { onDispose { editorOwnsGamepad = false } }

                // The selected profile is remembered across app restarts (#38), while a running overlay always wins (#51)
                val selectionPrefs = remember { getSharedPreferences(ProfileSelection.PREFS, MODE_PRIVATE) }
                var defaultProfileId by remember { mutableStateOf(selectionPrefs.getString(ProfileSelection.KEY_DEFAULT_PROFILE, null)) }
                val setDefaultProfile: (String?) -> Unit = { id ->
                    defaultProfileId = id
                    selectionPrefs.edit().putString(ProfileSelection.KEY_DEFAULT_PROFILE, id).apply()
                }
                LaunchedEffect(profiles, runningProfileId) {
                    selectedProfile = ProfileSelection.pick(
                        profiles = profiles,
                        currentId = selectedProfile?.id,
                        lastId = selectionPrefs.getString(ProfileSelection.KEY_LAST_PROFILE, null),
                        defaultId = defaultProfileId,
                        overlayRunning = isServiceRunning,
                        runningId = runningProfileId
                    )
                }
                LaunchedEffect(selectedProfile?.id) {
                    selectedProfile?.id?.takeIf { ProfileSelection.remembersAsLast(it, defaultProfileId) }?.let {
                        selectionPrefs.edit().putString(ProfileSelection.KEY_LAST_PROFILE, it).apply()
                    }
                }

                BackHandler(enabled = currentScreen != Screen.HOME) {
                    currentScreen = when (currentScreen) {
                        Screen.VISUAL_HUD_EDITOR -> visualEditorOrigin
                        Screen.PROFILE_EDIT -> Screen.PROFILES
                        else -> Screen.HOME
                    }
                }

                Scaffold(
                    bottomBar = {
                        if (currentScreen != Screen.VISUAL_HUD_EDITOR && currentScreen != Screen.PROFILE_EDIT) {
                            NavigationBar(
                                containerColor = DarkSurface,
                                contentColor = TextPrimary,
                                tonalElevation = 8.dp
                            ) {
                                NavigationBarItem(
                                    selected = currentScreen == Screen.HOME,
                                    onClick = { currentScreen = Screen.HOME },
                                    icon = { Icon(Icons.Default.Home, contentDescription = stringResource(R.string.nav_home)) },
                                    label = { Text(stringResource(R.string.nav_home), fontSize = 10.sp, fontWeight = if (currentScreen == Screen.HOME) FontWeight.Bold else FontWeight.Normal) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = DarkBackground,
                                        selectedTextColor = NeonCyan,
                                        indicatorColor = NeonCyan,
                                        unselectedIconColor = TextSecondary,
                                        unselectedTextColor = TextSecondary
                                    )
                                )

                                NavigationBarItem(
                                    selected = currentScreen == Screen.PROFILES,
                                    onClick = { currentScreen = Screen.PROFILES },
                                    icon = { Icon(Icons.Default.Tune, contentDescription = stringResource(R.string.nav_profiles)) },
                                    label = { Text(stringResource(R.string.nav_profiles), fontSize = 10.sp, fontWeight = if (currentScreen == Screen.PROFILES) FontWeight.Bold else FontWeight.Normal) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = DarkBackground,
                                        selectedTextColor = NeonCyan,
                                        indicatorColor = NeonCyan,
                                        unselectedIconColor = TextSecondary,
                                        unselectedTextColor = TextSecondary
                                    )
                                )

                                NavigationBarItem(
                                    selected = currentScreen == Screen.COMMUNITY,
                                    onClick = { currentScreen = Screen.COMMUNITY },
                                    icon = { Icon(Icons.Default.Public, contentDescription = stringResource(R.string.nav_community)) },
                                    label = { Text(stringResource(R.string.nav_community), fontSize = 10.sp, fontWeight = if (currentScreen == Screen.COMMUNITY) FontWeight.Bold else FontWeight.Normal) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = DarkBackground,
                                        selectedTextColor = NeonCyan,
                                        indicatorColor = NeonCyan,
                                        unselectedIconColor = TextSecondary,
                                        unselectedTextColor = TextSecondary
                                    )
                                )

                                NavigationBarItem(
                                    selected = currentScreen == Screen.GAMEPAD_TEST,
                                    onClick = { currentScreen = Screen.GAMEPAD_TEST },
                                    icon = { Icon(Icons.Default.SportsEsports, contentDescription = stringResource(R.string.nav_diagnostic)) },
                                    label = { Text(stringResource(R.string.nav_diagnostic), fontSize = 10.sp, fontWeight = if (currentScreen == Screen.GAMEPAD_TEST) FontWeight.Bold else FontWeight.Normal) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = DarkBackground,
                                        selectedTextColor = NeonCyan,
                                        indicatorColor = NeonCyan,
                                        unselectedIconColor = TextSecondary,
                                        unselectedTextColor = TextSecondary
                                    )
                                )
                            }
                        }
                    },
                    containerColor = DarkBackground
                ) { paddingValues ->
                    Box(modifier = Modifier.padding(if (currentScreen == Screen.VISUAL_HUD_EDITOR || currentScreen == Screen.PROFILE_EDIT) PaddingValues(0.dp) else paddingValues)) {
                        when (currentScreen) {
                            Screen.HOME -> HomeScreen(
                                profiles = profiles,
                                selectedProfile = selectedProfile,
                                onSelectProfile = {
                                    selectedProfile = it
                                    OverlayService.updateLiveProfile(it)
                                },
                                onStartService = { prof ->
                                    startOverlayService(prof.id)
                                },
                                onStopService = {
                                    stopOverlayService()
                                },
                                isServiceRunning = isServiceRunning,
                                onNavigateToTest = { currentScreen = Screen.GAMEPAD_TEST },
                                onNavigateToProfiles = { currentScreen = Screen.PROFILES },
                                onNavigateToBugReport = { currentScreen = Screen.BUG_REPORT }
                            )

                            Screen.GAMEPAD_TEST -> GamepadTestScreen(
                                onBack = { currentScreen = Screen.HOME },
                                lx = liveLx.floatValue,
                                ly = liveLy.floatValue,
                                rx = liveRx.floatValue,
                                ry = liveRy.floatValue,
                                pressedButtons = pressedButtons.toSet(),
                                pollingHz = livePollingHz.floatValue,
                                peakHz = livePeakHz.floatValue,
                                latencyMs = liveLatencyMs.floatValue,
                                jitterMs = liveJitterMs.floatValue,
                                sampleCount = liveSampleCount.intValue,
                                currentDeadzoneLS = selectedProfile?.joystick?.deadzone ?: 0.08f,
                                currentDeadzoneRS = selectedProfile?.camera?.deadzone ?: 0.08f,
                                currentOuterDeadzoneLS = selectedProfile?.joystick?.outerDeadzone ?: 0.95f,
                                currentOuterDeadzoneRS = selectedProfile?.camera?.outerDeadzone ?: 0.95f,
                                onApplyDeadzones = { deadzoneLS, deadzoneRS ->
                                    selectedProfile?.let { prof ->
                                        prof.joystick.deadzone = deadzoneLS
                                        prof.camera.deadzone = deadzoneRS
                                        lifecycleScope.launch { repository.saveProfileAsync(prof) }
                                        OverlayService.updateLiveProfile(prof)
                                    }
                                },
                                onApplyOuterDeadzones = { outerLS, outerRS ->
                                    selectedProfile?.let { prof ->
                                        prof.joystick.outerDeadzone = outerLS
                                        prof.camera.outerDeadzone = outerRS
                                        lifecycleScope.launch { repository.saveProfileAsync(prof) }
                                        OverlayService.updateLiveProfile(prof)
                                    }
                                }
                            )

                            Screen.PROFILES -> ProfileEditorScreen(
                                profiles = ProfileSelection.ordered(profiles, defaultProfileId),
                                currentProfile = selectedProfile,
                                defaultProfileId = defaultProfileId,
                                onToggleFavorite = { prof ->
                                    lifecycleScope.launch {
                                        val updated = repository.toggleFavoriteAsync(prof.id) ?: return@launch
                                        // The overlay saves its own copy later: it must not bring the old star back
                                        if (shouldPushLiveProfileUpdate(updated.id, selectedProfile?.id)) {
                                            OverlayService.updateLiveProfile(updated)
                                        }
                                    }
                                },
                                onSetDefault = setDefaultProfile,
                                onActivate = {
                                    selectedProfile = it
                                    OverlayService.updateLiveProfile(it)
                                },
                                onEdit = { prof ->
                                    editTargetProfile = prof
                                    currentScreen = Screen.PROFILE_EDIT
                                },
                                onSaveProfile = { prof ->
                                    lifecycleScope.launch { repository.saveProfileAsync(prof) }
                                    OverlayService.updateLiveProfile(prof)
                                },
                                onDeleteProfile = { id ->
                                    lifecycleScope.launch {
                                        if (repository.deleteProfileAsync(id)) {
                                            if (id == defaultProfileId) setDefaultProfile(null)
                                            OverlayService.forgetDeletedProfile(this@MainActivity, id)
                                            profileAfterDelete(repository.getAllProfilesAsync(), id, OverlayService.activeProfileIdFlow.value)
                                                ?.let { OverlayService.updateLiveProfile(it) }
                                        }
                                    }
                                },
                                onDuplicateProfile = { prof ->
                                    lifecycleScope.launch {
                                        val copy = repository.duplicateProfileAsync(prof)
                                        selectedProfile = copy
                                        OverlayService.updateLiveProfile(copy)
                                    }
                                },
                                onCreateProfile = { name, pkg, layout ->
                                    lifecycleScope.launch {
                                        val created = repository.createCustomProfileAsync(name, pkg, layout)
                                        selectedProfile = created
                                        OverlayService.updateLiveProfile(created)
                                    }
                                },
                                onImportProfiles = { jsons, onDone ->
                                    lifecycleScope.launch {
                                        // Finishes even if Android restarts the screen: no half-imported backup
                                        val imported = withContext(NonCancellable) {
                                            jsons.mapNotNull { repository.importProfileFromJsonAsync(it) }
                                        }
                                        // A backup of many profiles must not change the one in use
                                        if (jsons.size == 1) imported.firstOrNull()?.let {
                                            selectedProfile = it
                                            OverlayService.updateLiveProfile(it)
                                        }
                                        onDone(imported.size)
                                    }
                                },
                                onBack = { currentScreen = Screen.HOME }
                            )

                            Screen.VISUAL_HUD_EDITOR -> {
                                (editTargetProfile ?: selectedProfile)?.let { prof ->
                                    VisualHudEditorScreen(
                                        profile = prof,
                                        onSaveProfile = { updated ->
                                            lifecycleScope.launch {
                                                repository.saveProfileAsync(updated)
                                            }
                                            if (shouldPushLiveProfileUpdate(updated.id, selectedProfile?.id)) {
                                                OverlayService.updateLiveProfile(updated)
                                            }
                                        },
                                        onBack = { currentScreen = visualEditorOrigin }
                                    )
                                } ?: run {
                                    currentScreen = Screen.PROFILES
                                }
                            }

                            Screen.PROFILE_EDIT -> {
                                editTargetProfile?.let { prof ->
                                    ProfileEditScreen(
                                        profile = prof,
                                        liveRx = liveRx.floatValue,
                                        liveRy = liveRy.floatValue,
                                        onSaveProfile = { updated ->
                                            lifecycleScope.launch { repository.saveProfileAsync(updated) }
                                            if (shouldPushLiveProfileUpdate(updated.id, selectedProfile?.id)) {
                                                OverlayService.updateLiveProfile(updated)
                                            }
                                        },
                                        onOpenVisualEditor = { target ->
                                            editTargetProfile = target
                                            visualEditorOrigin = Screen.PROFILE_EDIT
                                            currentScreen = Screen.VISUAL_HUD_EDITOR
                                        },
                                        onBack = { currentScreen = Screen.PROFILES }
                                    )
                                } ?: run {
                                    currentScreen = Screen.PROFILES
                                }
                            }

                            Screen.BUG_REPORT -> BugReportScreen(
                                activeProfile = selectedProfile,
                                onBack = { currentScreen = Screen.HOME }
                            )

                            Screen.COMMUNITY -> CommunityScreen(
                                repository = repository,
                                localProfiles = profiles,
                                onProfileImported = { imp ->
                                    selectedProfile = imp
                                    OverlayService.updateLiveProfile(imp)
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ShizukuManager.checkStatus()
    }

    private fun startOverlayService(profileId: String) {
        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_START
            putExtra(OverlayService.EXTRA_PROFILE_ID, profileId)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopOverlayService() {
        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_STOP
        }
        stopService(intent)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (editorOwnsGamepad) return super.dispatchKeyEvent(event)
        val btnName = when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> "BUTTON_A"
            KeyEvent.KEYCODE_BUTTON_B -> "BUTTON_B"
            KeyEvent.KEYCODE_BUTTON_X -> "BUTTON_X"
            KeyEvent.KEYCODE_BUTTON_Y -> "BUTTON_Y"
            KeyEvent.KEYCODE_BUTTON_L1 -> "BUTTON_L1"
            KeyEvent.KEYCODE_BUTTON_R1 -> "BUTTON_R1"
            KeyEvent.KEYCODE_BUTTON_L2 -> "BUTTON_L2"
            KeyEvent.KEYCODE_BUTTON_R2 -> "BUTTON_R2"
            KeyEvent.KEYCODE_BUTTON_THUMBL -> "BUTTON_THUMBL"
            KeyEvent.KEYCODE_BUTTON_THUMBR -> "BUTTON_THUMBR"
            KeyEvent.KEYCODE_BUTTON_START -> "BUTTON_START"
            KeyEvent.KEYCODE_BUTTON_SELECT -> "BUTTON_SELECT"
            KeyEvent.KEYCODE_DPAD_UP -> "DPAD_UP"
            KeyEvent.KEYCODE_DPAD_DOWN -> "DPAD_DOWN"
            KeyEvent.KEYCODE_DPAD_LEFT -> "DPAD_LEFT"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "DPAD_RIGHT"
            KeyEvent.KEYCODE_BUTTON_1, KeyEvent.KEYCODE_BUTTON_5, KeyEvent.KEYCODE_BUTTON_C -> "BUTTON_PADDLE1"
            KeyEvent.KEYCODE_BUTTON_2, KeyEvent.KEYCODE_BUTTON_6, KeyEvent.KEYCODE_BUTTON_Z -> "BUTTON_PADDLE2"
            KeyEvent.KEYCODE_BUTTON_3, KeyEvent.KEYCODE_BUTTON_7 -> "BUTTON_PADDLE3"
            KeyEvent.KEYCODE_BUTTON_4, KeyEvent.KEYCODE_BUTTON_8 -> "BUTTON_PADDLE4"
            else -> null
        }

        if (btnName != null) {
            recordEventTiming()
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (!pressedButtons.contains(btnName)) pressedButtons.add(btnName)
            } else if (event.action == KeyEvent.ACTION_UP) {
                pressedButtons.remove(btnName)
            }
            return true
        }

        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (editorOwnsGamepad) return super.dispatchGenericMotionEvent(event)
        if ((event.source and InputDevice.SOURCE_JOYSTICK) != 0 ||
            (event.source and InputDevice.SOURCE_GAMEPAD) != 0) {

            recordEventTiming()

            pendingLx = event.getAxisValue(MotionEvent.AXIS_X)
            pendingLy = event.getAxisValue(MotionEvent.AXIS_Y)

            var rx = event.getAxisValue(MotionEvent.AXIS_Z)
            var ry = event.getAxisValue(MotionEvent.AXIS_RZ)
            if (rx == 0.0f && ry == 0.0f) {
                rx = event.getAxisValue(MotionEvent.AXIS_RX)
                ry = event.getAxisValue(MotionEvent.AXIS_RY)
            }
            pendingRx = rx
            pendingRy = ry

            val now = SystemClock.uptimeMillis()
            if (now - lastUiUpdateTimeMs >= 33L) {
                lastUiUpdateTimeMs = now
                uiHandler.removeCallbacks(flushPendingUiRunnable)
                flushUiStates()
            } else {
                uiHandler.removeCallbacks(flushPendingUiRunnable)
                uiHandler.postDelayed(flushPendingUiRunnable, 35L)
            }

            val ltVal = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
            val rtVal = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))

            if (ltVal > 0.40f) {
                if (!pressedButtons.contains("BUTTON_L2")) pressedButtons.add("BUTTON_L2")
            } else {
                pressedButtons.remove("BUTTON_L2")
            }

            if (rtVal > 0.40f) {
                if (!pressedButtons.contains("BUTTON_R2")) pressedButtons.add("BUTTON_R2")
            } else {
                pressedButtons.remove("BUTTON_R2")
            }

            // HAT D-Pad
            val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)

            if (hatY <= -0.4f) {
                if (!pressedButtons.contains("DPAD_UP")) pressedButtons.add("DPAD_UP")
            } else {
                pressedButtons.remove("DPAD_UP")
            }

            if (hatY >= 0.4f) {
                if (!pressedButtons.contains("DPAD_DOWN")) pressedButtons.add("DPAD_DOWN")
            } else {
                pressedButtons.remove("DPAD_DOWN")
            }

            if (hatX <= -0.4f) {
                if (!pressedButtons.contains("DPAD_LEFT")) pressedButtons.add("DPAD_LEFT")
            } else {
                pressedButtons.remove("DPAD_LEFT")
            }

            if (hatX >= 0.4f) {
                if (!pressedButtons.contains("DPAD_RIGHT")) pressedButtons.add("DPAD_RIGHT")
            } else {
                pressedButtons.remove("DPAD_RIGHT")
            }

            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacks(flushPendingUiRunnable)
        // Ne pas appeler ShizukuManager.destroy() ici : les listeners Shizuku sont globaux
        // et doivent rester actifs tant qu'OverlayService tourne en arrière-plan pendant le jeu.
        // ShizukuManager est un object singleton dont le cycle de vie doit survivre à MainActivity.
    }
}
