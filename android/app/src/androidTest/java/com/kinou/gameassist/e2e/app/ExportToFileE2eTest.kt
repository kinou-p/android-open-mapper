package com.kinou.gameassist.e2e.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.Intents.intending
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kinou.gameassist.MainActivity
import com.kinou.gameassist.R
import com.kinou.gameassist.data.repository.ProfileFileReader
import com.kinou.gameassist.data.repository.ProfileFileWriter
import com.kinou.gameassist.data.repository.ProfileRepository
import com.kinou.gameassist.e2e.Profiles
import com.kinou.gameassist.e2e.waitFor
import java.io.File
import java.util.zip.ZipFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Export and share a profile as a .json file: the system screens are replaced by canned answers. */
@RunWith(AndroidJUnit4::class)
class ExportToFileE2eTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val repository = ProfileRepository.getInstance(context)
    private val target = File(context.cacheDir, "e2e_export.json")
    private fun text(id: Int) = context.getString(id)

    // Big enough to be cut off when it is sent as text (a profile keeps at most 50 buttons)
    private val profile = Profiles.profile("e2e_export", List(50) { Profiles.button("e2e_${it}_" + "x".repeat(4_000), "BUTTON_A", 0.5f, 0.5f) })
        .copy(name = "E2E Export")

    private lateinit var userProfiles: Set<String>

    @Before
    fun setUp() {
        Intents.init()
        userProfiles = repository.getAllProfiles().map { it.id }.toSet()
        repository.saveProfile(profile)
        assertTrue("the profile is big", expectedJson().length > 150_000)
    }

    @After
    fun cleanUp() {
        Intents.release()
        target.delete()
        repository.getAllProfiles().filter { it.id !in userProfiles }.forEach { repository.deleteProfile(it.id) }
    }

    private fun expectedJson() = repository.exportProfileToJson(repository.getProfile(profile.id)!!)

    /** The user opens the profile's menu and taps [action]. */
    private fun chooseInMenu(action: Int) {
        rule.onAllNodesWithText(text(R.string.nav_profiles)).onFirst().performClick()
        rule.onNode(hasScrollAction()).performScrollToNode(hasText(profile.name))
        rule.onNode(hasContentDescription(text(R.string.profile_actions)) and hasAnySibling(hasText(profile.name))).performClick()
        rule.onNodeWithText(text(action)).performClick()
    }

    @Test
    fun exportWritesTheWholeProfileToTheChosenFile() {
        // An older, longer file with the same name: nothing of it may be left at the end
        target.writeText("x".repeat(500_000))
        intending(hasAction(Intent.ACTION_CREATE_DOCUMENT)).respondWith(
            Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(target)))
        )

        chooseInMenu(R.string.btn_export)

        waitFor("the profile to be written") { target.readText() == expectedJson() }
        val request = Intents.getIntents().single { it.action == Intent.ACTION_CREATE_DOCUMENT }
        assertEquals("E2E Export.json", request.getStringExtra(Intent.EXTRA_TITLE))
    }

    @Test
    fun exportAllWritesAZipWithEveryProfile() {
        intending(hasAction(Intent.ACTION_CREATE_DOCUMENT)).respondWith(
            Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(target)))
        )

        rule.onAllNodesWithText(text(R.string.nav_profiles)).onFirst().performClick()
        rule.onNode(hasContentDescription(text(R.string.btn_export_all))).performClick()

        waitFor("the zip to be written") { runCatching { ZipFile(target).close() }.isSuccess }
        ZipFile(target).use { zip ->
            assertEquals("one file per profile", repository.getAllProfiles().size, zip.size())
            val json = zip.getInputStream(zip.getEntry("E2E Export.json")).use { ProfileFileReader.readText(it) }
            assertEquals(expectedJson(), json)
        }
    }

    @Test
    fun theZipCanBeImportedBack() {
        val before = repository.getAllProfiles().size
        val inUse = repository.getAllProfiles().first { it.id in userProfiles }.name
        rule.onNodeWithText(inUse).performScrollTo().assertExists()
        target.writeBytes(ProfileFileWriter.zip(listOf(profile.name to expectedJson(), "E2E Two" to expectedJson())))
        intending(hasAction(Intent.ACTION_OPEN_DOCUMENT)).respondWith(
            Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(target)))
        )

        rule.onAllNodesWithText(text(R.string.nav_profiles)).onFirst().performClick()
        rule.onNode(hasText(text(R.string.btn_import)) or hasContentDescription(text(R.string.btn_import))).performClick()
        rule.onNodeWithText(text(R.string.btn_import_from_file)).performClick()

        waitFor("both profiles to be imported") { repository.getAllProfiles().size == before + 2 }
        // The dialog closes when the import is done
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text(R.string.btn_import_from_file)).fetchSemanticsNodes().isEmpty() }
        rule.onAllNodesWithText(text(R.string.nav_home)).onFirst().performClick()
        rule.onNodeWithText(inUse).performScrollTo().assertExists()
    }

    @Test
    fun theProfilesScreenComesBackWhenAndroidRestartsTheActivity() {
        rule.onAllNodesWithText(text(R.string.nav_profiles)).onFirst().performClick()

        rule.activityRule.scenario.recreate()

        // Otherwise the answer of an open file picker reaches nobody
        rule.onNode(hasContentDescription(text(R.string.btn_export_all))).assertExists()
    }

    @Test
    fun shareSendsTheWholeProfileAsAFileAndNotAsText() {
        intending(hasAction(Intent.ACTION_CHOOSER)).respondWith(Instrumentation.ActivityResult(Activity.RESULT_OK, null))

        chooseInMenu(R.string.btn_share)

        waitFor("the share sheet to open") { Intents.getIntents().any { it.action == Intent.ACTION_CHOOSER } }
        val chooser = Intents.getIntents().single { it.action == Intent.ACTION_CHOOSER }
        @Suppress("DEPRECATION") val sent = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        @Suppress("DEPRECATION") val uri = sent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertNull("not sent as text", sent.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("E2E Export.json", uri.lastPathSegment)
        assertEquals(expectedJson(), context.contentResolver.openInputStream(uri)!!.use { ProfileFileReader.readText(it) })
    }
}
