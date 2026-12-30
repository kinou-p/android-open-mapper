package com.kinou.gameassist.data.repository

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.kinou.gameassist.data.model.ButtonConfig
import com.kinou.gameassist.data.model.ButtonMode
import com.kinou.gameassist.data.model.ButtonRole
import com.kinou.gameassist.data.model.CameraConfig
import com.kinou.gameassist.data.model.GameProfile
import com.kinou.gameassist.data.model.JoystickConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProfileRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = true
        prettyPrint = true
    }

    private class TestContext(private val testFilesDir: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = testFilesDir
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences? = null
    }

    @Test
    fun testProfileScreenshotFieldSerialization() {
        val profile = GameProfile(
            id = "test_profile",
            name = "Test Profile",
            customScreenshotPath = "/data/user/0/com.kinou.gameassist/files/screenshots/test.jpg"
        )

        val jsonString = json.encodeToString(profile)
        assertTrue(jsonString.contains("custom_screenshot_path"))

        val deserialized = json.decodeFromString<GameProfile>(jsonString)
        assertEquals("/data/user/0/com.kinou.gameassist/files/screenshots/test.jpg", deserialized.customScreenshotPath)
        assertEquals("test_profile", deserialized.id)
        assertEquals("Test Profile", deserialized.name)
    }

    @Test
    fun testProfileScreenshotFieldNullByDefault() {
        val profile = GameProfile(
            id = "test_default",
            name = "Default Profile"
        )
        assertNull(profile.customScreenshotPath)
    }

    @Test
    fun testButtonRoleSerialization() {
        val button = ButtonConfig(
            id = "btn_fire",
            label = "Fire Action",
            gamepadButton = "BUTTON_R2",
            x = 0.8f,
            y = 0.7f,
            role = ButtonRole.FIRE
        )

        val jsonString = json.encodeToString(button)
        assertTrue(jsonString.contains("\"role\": \"fire\"") || jsonString.contains("\"role\":\"fire\""))

        val deserialized = json.decodeFromString<ButtonConfig>(jsonString)
        assertEquals(ButtonRole.FIRE, deserialized.role)
    }

    @Test
    fun testProfileSanitizationWithNaNAndOutOfBounds() {
        val badProfile = GameProfile(
            id = "bad_profile",
            name = "",
            packageName = "",
            joystick = com.kinou.gameassist.data.model.JoystickConfig(
                centerX = Float.NaN,
                centerY = 50.0f,
                radius = -2.0f,
                deadzone = 0.99f
            ),
            camera = com.kinou.gameassist.data.model.CameraConfig(
                sensitivityX = Float.POSITIVE_INFINITY,
                sensitivityY = -5.0f,
                deadzone = Float.NaN
            ),
            buttons = mutableListOf(
                com.kinou.gameassist.data.model.ButtonConfig(
                    id = "btn_1",
                    label = "A".repeat(200),
                    gamepadButton = "BUTTON_A",
                    x = Float.NaN,
                    y = -10.0f,
                    radius = -1.0f
                )
            )
        )

        val valid = ProfileRepository.validateAndSanitizeProfile(badProfile, "Custom Profile")
        assertTrue(valid)

        // Assert sanitized values
        assertEquals("Custom Profile", badProfile.name)
        assertEquals("com.game.app", badProfile.packageName)
        assertEquals(0.18f, badProfile.joystick.centerX, 0.001f) // NaN fallback
        assertEquals(1.5f, badProfile.joystick.centerY, 0.001f) // Clamped from 50.0
        assertEquals(0.13f, badProfile.joystick.radius, 0.001f) // Negative fallback
        assertEquals(0.50f, badProfile.joystick.deadzone, 0.001f) // Clamped to 0.5

        assertEquals(1.45f, badProfile.camera.sensitivityX, 0.001f) // Infinity fallback
        assertEquals(1.15f, badProfile.camera.sensitivityY, 0.001f) // Negative fallback to default
        assertEquals(0.08f, badProfile.camera.deadzone, 0.001f) // NaN fallback
        assertEquals(55.0f, badProfile.camera.maxStepPixels, 0.001f) // Default fallback

        badProfile.camera.maxStepPixels = 999.0f
        ProfileRepository.validateAndSanitizeProfile(badProfile, "Custom Profile")
        assertEquals(150.0f, badProfile.camera.maxStepPixels, 0.001f) // Clamped to 150.0

        badProfile.camera.maxStepPixels = -5.0f
        ProfileRepository.validateAndSanitizeProfile(badProfile, "Custom Profile")
        assertEquals(55.0f, badProfile.camera.maxStepPixels, 0.001f) // Reset to default for <= 0

        // Right-stick joystick radius (#29): same range as its slider
        badProfile.camera.joystickRadius = Float.NaN
        ProfileRepository.validateAndSanitizeProfile(badProfile, "Custom Profile")
        assertEquals(0.12f, badProfile.camera.joystickRadius, 0.001f) // NaN fallback
        badProfile.camera.joystickRadius = 5f
        ProfileRepository.validateAndSanitizeProfile(badProfile, "Custom Profile")
        assertEquals(0.30f, badProfile.camera.joystickRadius, 0.001f) // Clamped to 0.30
        badProfile.camera.joystickRadius = 0.01f
        ProfileRepository.validateAndSanitizeProfile(badProfile, "Custom Profile")
        assertEquals(0.04f, badProfile.camera.joystickRadius, 0.001f) // Clamped to 0.04

        val btn = badProfile.buttons.first()
        assertEquals(100, btn.label.length)
        assertEquals(0.5f, btn.x, 0.001f) // NaN fallback
        assertEquals(-0.5f, btn.y, 0.001f) // Clamped to -0.5
        assertEquals(0.045f, btn.radius, 0.001f) // Negative fallback
    }

    @Test
    fun testGyroSensitivityIsBoundedOnImport() {
        fun sanitized(value: Float): Float {
            val profile = GameProfile(
                id = "gyro_sensitivity",
                name = "Gyro",
                camera = CameraConfig(gyroSensitivity = value)
            )
            ProfileRepository.validateAndSanitizeProfile(profile, "Custom Profile")
            return profile.camera.gyroSensitivity
        }

        assertEquals("negative falls back to the default", 1.0f, sanitized(-2.0f), 0.001f)
        assertEquals("zero falls back to the default", 1.0f, sanitized(0.0f), 0.001f)
        assertEquals("NaN falls back to the default", 1.0f, sanitized(Float.NaN), 0.001f)
        assertEquals("huge is clamped to the slider max", 5.0f, sanitized(100.0f), 0.001f)
        assertEquals("below the slider min is clamped up", 0.2f, sanitized(0.05f), 0.001f)
    }

    @Test
    fun testDragSpeedIsBoundedOnImport() {
        fun sanitized(value: Float): Float {
            val profile = GameProfile(
                id = "drag_speed",
                name = "Drag",
                joystick = JoystickConfig(dragSpeed = value)
            )
            ProfileRepository.validateAndSanitizeProfile(profile, "Custom Profile")
            return profile.joystick.dragSpeed
        }

        assertEquals("above the editor max is clamped to 4x", 4.0f, sanitized(10.0f), 0.001f)
        assertEquals("below the editor min is clamped to 0.25x", 0.25f, sanitized(0.1f), 0.001f)
        assertEquals("negative is clamped to 0.25x", 0.25f, sanitized(-1.0f), 0.001f)
        assertEquals("NaN falls back to the default", 1.0f, sanitized(Float.NaN), 0.001f)
        assertEquals("a valid speed is kept", 2.5f, sanitized(2.5f), 0.001f)
    }

    @Test
    fun testGyroSmoothingIsBoundedOnImport() {
        fun sanitized(value: Float): Float {
            val profile = GameProfile(
                id = "gyro_smoothing",
                name = "Gyro",
                camera = CameraConfig(gyroSmoothing = value)
            )
            ProfileRepository.validateAndSanitizeProfile(profile, "Custom Profile")
            return profile.camera.gyroSmoothing
        }

        assertEquals("negative is clamped to 0", 0.0f, sanitized(-1.0f), 0.001f)
        assertEquals("above the slider max is clamped to 0.9", 0.9f, sanitized(2.0f), 0.001f)
        assertEquals("NaN falls back to the default", 0.3f, sanitized(Float.NaN), 0.001f)
    }

    @Test
    fun testProfileIdSanitizationAgainstPathTraversal() {
        val dangerousIds = listOf(
            "../../../shared_prefs/openmapper_device_token",
            "..\\..\\windows\\style",
            "/absolute/path/override",
            "profile with spaces",
            "profile;rm -rf /",
            "id_with_special_char$#@",
            "",
            "   "
        )

        for (dangerId in dangerousIds) {
            val profile = GameProfile(
                id = dangerId,
                name = "Test Traversal"
            )
            val result = ProfileRepository.validateAndSanitizeProfile(profile, "Custom Profile")
            assertTrue(result)
            assertNotEquals(dangerId, profile.id)
            assertTrue("ID assaini doit correspondre au pattern sûr: ${profile.id}", profile.id.matches(Regex("^[a-zA-Z0-9_-]{1,64}$")))
        }
    }

    @Test
    fun testValidProfileIdKept() {
        val validIds = listOf(
            "profile_12345678",
            "codm_mp_default",
            "custom-profile-v2",
            "abcDEF123_-"
        )

        for (validId in validIds) {
            val profile = GameProfile(
                id = validId,
                name = "Valid Profile"
            )
            ProfileRepository.validateAndSanitizeProfile(profile, "Custom Profile")
            assertEquals(validId, profile.id)
        }
    }

    @Test
    fun testDefaultCodmProfilesCreation() {
        val baseDir = tempFolder.newFolder("profiles_test")
        val context = TestContext(baseDir)
        val repo = ProfileRepository.getInstance(context)

        val codmMp = repo.createDefaultCodmProfile()
        assertEquals("codm_multiplayer_default", codmMp.id)
        assertEquals("com.activision.callofduty.shooter", codmMp.packageName)
        assertTrue(codmMp.joystick.enabled)
        assertTrue(codmMp.camera.enabled)
        assertTrue(codmMp.buttons.size >= 10)

        // Verify key buttons exist
        assertTrue(codmMp.buttons.any { it.role == ButtonRole.FIRE && it.gamepadButton == "BUTTON_R2" })
        assertTrue(codmMp.buttons.any { it.role == ButtonRole.ADS && it.gamepadButton == "BUTTON_L2" })
        assertTrue(codmMp.buttons.any { it.role == ButtonRole.RELOAD && it.gamepadButton == "BUTTON_X" })

        val codmBr = repo.createDefaultCodmBrProfile()
        assertEquals("codm_br_default", codmBr.id)
        assertTrue(codmBr.buttons.any { it.id == "btn_armor" && it.gamepadButton == "DPAD_LEFT" })
    }

    @Test
    fun testExportAndImportProfileJson() {
        val baseDir = tempFolder.newFolder("profiles_export_import")
        val context = TestContext(baseDir)
        val repo = ProfileRepository.getInstance(context)

        val originalProfile = repo.createDefaultCodmProfile().copy(
            id = "custom_test_export",
            name = "Export Test Name"
        )

        val exportedJson = repo.exportProfileToJson(originalProfile)
        assertTrue(exportedJson.contains("custom_test_export"))
        assertTrue(exportedJson.contains("Export Test Name"))

        val imported = repo.importProfileFromJson(exportedJson)
        assertNotNull(imported)
        assertEquals("Export Test Name", imported!!.name)
        assertEquals(originalProfile.buttons.size, imported.buttons.size)
    }

    @Test
    fun favoriteIsSavedAndOlderProfilesLoadAsNotFavorite() {
        val starred = json.decodeFromString<GameProfile>(json.encodeToString(GameProfile(id = "fav", name = "Fav", favorite = true)))
        assertTrue(starred.favorite)

        val older = json.decodeFromString<GameProfile>("""{"id":"old","name":"Old"}""")
        assertFalse(older.favorite)
    }

    @Test
    fun aDuplicatedFavoriteIsNotAFavorite() {
        val repo = ProfileRepository(TestContext(tempFolder.newFolder("duplicate_favorite")))
        val original = GameProfile(id = "starred", name = "Starred", favorite = true)
        repo.saveProfile(original)

        val copy = repo.duplicateProfile(original)

        assertFalse(copy.favorite)
        assertTrue(original.favorite)
    }

    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows")

    @Test
    fun aStarIsAppliedToTheLatestSavedProfile() {
        assumeFalse("AtomicFile cannot replace a file on Windows", isWindows)
        val dir = tempFolder.newFolder("toggle_favorite")
        val repo = ProfileRepository(TestContext(dir))
        val card = GameProfile(id = "starred", name = "Before")
        repo.saveProfile(card)
        repo.saveProfile(card.copy(name = "Edited after the card was drawn"))

        val updated = repo.toggleFavorite("starred")

        assertTrue(updated!!.favorite)
        val reopened = ProfileRepository(TestContext(dir)).getProfile("starred")!!
        assertTrue(reopened.favorite)
        assertEquals("the newer edit is kept", "Edited after the card was drawn", reopened.name)
    }

    @Test
    fun twoQuickStarTapsCancelEachOther() {
        assumeFalse("AtomicFile cannot replace a file on Windows", isWindows)
        val repo = ProfileRepository(TestContext(tempFolder.newFolder("toggle_twice")))
        repo.saveProfile(GameProfile(id = "starred", name = "Star"))

        repo.toggleFavorite("starred")
        repo.toggleFavorite("starred")

        assertFalse(repo.getProfile("starred")!!.favorite)
    }

    @Test
    fun aStarOnAMissingProfileDoesNothing() {
        val repo = ProfileRepository(TestContext(tempFolder.newFolder("toggle_missing")))

        assertNull(repo.toggleFavorite("gone"))
    }

    @Test
    fun saveProfileReturnsFalseWhenTheWriteFails() {
        val baseDir = tempFolder.newFolder("save_failure")
        // Make <filesDir>/profiles a regular file so the profile file cannot be written.
        File(baseDir, "profiles").writeText("not a directory")
        val repo = ProfileRepository(TestContext(baseDir))

        val saved = repo.saveProfile(GameProfile(id = "unwritable", name = "Save Failure"))

        assertFalse(saved)
    }

    @Test
    fun anImportedProfileNeverTurnsOnPs5ControllerMode() {
        val repo = ProfileRepository(TestContext(tempFolder.newFolder("import_ps5")))
        val shared = GameProfile(id = "shared_ps5", name = "Shared")
        shared.settings.ps5ControllerMode = true
        shared.settings.cursorSpeed = 1.5f

        val imported = repo.importProfileFromJson(repo.exportProfileToJson(shared))!!

        assertFalse("only the user turns it on", imported.settings.ps5ControllerMode)
        assertFalse("saved off too", repo.getProfile(imported.id)!!.settings.ps5ControllerMode)
        assertEquals("other settings kept", 1.5f, imported.settings.cursorSpeed, 0f)
    }

    @Test
    fun importProfileFromJsonReturnsNullWhenTheProfileCannotBeSaved() {
        val baseDir = tempFolder.newFolder("import_save_failure")
        File(baseDir, "profiles").writeText("not a directory")
        val repo = ProfileRepository(TestContext(baseDir))

        val json = repo.exportProfileToJson(GameProfile(id = "unwritable_import", name = "Import Failure"))
        val imported = repo.importProfileFromJson(json)

        assertNull(imported)
    }

    @Test
    fun aNewProfileCanStartEmpty() {
        val dir = tempFolder.newFolder("empty_profile")
        val repo = ProfileRepository(TestContext(dir))

        val created = repo.createCustomProfile("My game", "com.my.game", StarterLayout.EMPTY)

        assertTrue("no buttons", created.buttons.isEmpty())
        assertEquals("My game", created.name)
        assertEquals("com.my.game", created.packageName)
        val reopened = ProfileRepository(TestContext(dir))
        assertTrue("saved to disk", reopened.getProfile(created.id)?.buttons?.isEmpty() == true)
    }

    @Test
    fun aNewProfileStillStartsFromTheCodmLayoutByDefault() {
        val repo = ProfileRepository(TestContext(tempFolder.newFolder("codm_profile")))

        val created = repo.createCustomProfile("My game", "com.my.game")

        assertEquals(repo.createDefaultCodmProfile().buttons.size, created.buttons.size)
    }
}
