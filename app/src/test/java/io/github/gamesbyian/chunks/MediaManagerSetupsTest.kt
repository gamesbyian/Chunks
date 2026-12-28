package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.media.MediaManagerCheckResult
import io.github.gamesbyian.chunks.media.MediaManagerKind
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.security.Security
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A person's own Sonarr and Radarr: what is kept, and the category that Add offers. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class MediaManagerSetupsTest {
    @get:Rule val rule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val key = "0123456789abcdef".repeat(2)
    private val sonarr = MediaManagerKind.SONARR
    private val store by lazy { MediaManagerSetups(context) }
    private fun prefs() = context.getSharedPreferences("chunks_media_managers_v1", 0)

    @Before fun fresh() { Security.addProvider(SoftKeystore()); prefs().edit().clear().commit() }
    @After fun stop() { Security.removeProvider("AndroidKeyStore") }

    @Test fun theKeyIsSealedForOneManagerAtOneAddress() {
        val home = MediaManagerSetups.Setup("https://sonarr.example", "tv-sonarr")
        assertTrue(store.save(sonarr, home, key))
        assertEquals(mapOf(sonarr to home), store.all())
        assertEquals(key, store.key(sonarr, "https://sonarr.example"))
        assertNull(store.key(sonarr, "https://other.example"))
        assertNull(store.key(MediaManagerKind.RADARR, "https://sonarr.example"))
        assertFalse(prefs().all.values.any { "$it".contains(key) })
        assertFalse("a saved key does not follow another address", store.save(sonarr, home.copy(address = "https://other.example"), null))
        assertEquals(home, store.all()[sonarr])
        assertTrue(store.save(sonarr, home.copy(category = "tv"), null))
        assertEquals(key, store.key(sonarr, "https://sonarr.example"))
        assertTrue("without an address the key goes too", store.save(sonarr, MediaManagerSetups.Setup(null, "tv"), null))
        assertNull(store.key(sonarr, "https://sonarr.example"))
        assertTrue(store.forget(sonarr))
        assertTrue(store.all().isEmpty()); assertTrue(prefs().all.isEmpty())
    }

    @Test fun nothingIsKeptWhenTheKeyCannotBeSealed() {
        Security.removeProvider("AndroidKeyStore")
        assertFalse(store.save(sonarr, MediaManagerSetups.Setup("https://sonarr.example", "tv"), key))
        assertTrue(store.all().isEmpty())
    }

    @Test fun addOffersTheCategoryOnlyWhereTheManagerWatchesOne() {
        store.save(sonarr, MediaManagerSetups.Setup(null, "tv-sonarr"), null)
        store.save(MediaManagerKind.RADARR, MediaManagerSetups.Setup(null, "radarr"), null)
        var text by mutableStateOf("")
        var kind by mutableStateOf(TorrentClientKind.QBITTORRENT)
        rule.setContent { ChunksTheme { Surface { Column { ManagerCategoryChoices(kind, text, true) { text = it } } } } }
        val chip = "$MANAGER_CATEGORY_TAG.SONARR"
        fun chips() = rule.onAllNodesWithTag(chip).fetchSemanticsNodes().size
        rule.waitUntil(5_000) { chips() == 1 }
        assertEquals("nothing is chosen by itself", "", text)
        rule.onNodeWithTag(chip).performClick()
        rule.waitForIdle(); assertEquals("tv-sonarr", text)
        rule.onNodeWithText("Sonarr can import this by itself if", substring = true).assertExists()
        rule.onRoot().captureRoboImage("build/chunks-visual/manager-add-category.png")
        rule.onNodeWithTag(chip).performClick()
        rule.waitForIdle(); assertEquals("", text)
        for (other in TorrentClientKind.entries) {
            rule.runOnIdle { kind = other }
            repeat(3) { Thread.sleep(40); rule.waitForIdle() }
            val expected = other in setOf(TorrentClientKind.QBITTORRENT, TorrentClientKind.DELUGE, TorrentClientKind.RTORRENT)
            assertEquals(other.name, if (expected) 1 else 0, chips())
        }
    }

    @Test fun withoutASetupAddShowsNothingExtra() {
        rule.setContent { ChunksTheme { ManagerCategoryChoices(TorrentClientKind.QBITTORRENT, "", true) {} } }
        repeat(3) { Thread.sleep(40); rule.waitForIdle() }
        assertEquals(0, rule.onAllNodesWithText("Sonarr", substring = true).fetchSemanticsNodes().size)
    }

    @Test fun setupChecksTheKeyFirstAndACategoryAloneNeedsNoServer() {
        val checks = ArrayList<String>()
        var answer: MediaManagerCheckResult = MediaManagerCheckResult.Refused.AUTHORIZATION
        var open by mutableStateOf(true)
        rule.setContent { ChunksTheme { Surface { if (open) MediaManagerSetupDialog(sonarr, store.all()[sonarr],
            check = { address, _ -> checks += address; answer }) { open = false } } } }
        rule.onNodeWithText("Save").assertIsNotEnabled()
        rule.onNodeWithTag("$MANAGER_SETUP_TAG.category").performTextInput("tv-sonarr")
        rule.onNode(isDialog()).captureRoboImage("build/chunks-visual/manager-setup.png")
        rule.onNodeWithText("Save").assertIsEnabled().performClick()
        rule.waitUntil(5_000) { !open }
        assertTrue(checks.isEmpty())
        assertEquals(MediaManagerSetups.Setup(null, "tv-sonarr"), store.all()[sonarr])

        rule.runOnIdle { open = true }
        rule.onNodeWithTag("$MANAGER_SETUP_TAG.address").performScrollTo().performTextInput("https://sonarr.example/")
        rule.onNodeWithText("Check and save").assertIsNotEnabled()
        rule.onNodeWithText("Sonarr API key").performScrollTo().performTextInput(key)
        rule.onNodeWithText("Check and save").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Nothing was saved.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertNull("a refused key is not kept", store.all()[sonarr]?.address)

        answer = MediaManagerCheckResult.Checked("4.0.0.1", 0, 0, 0)
        rule.onNodeWithText("Sonarr API key").performScrollTo().performTextInput(key)
        rule.onNodeWithText("Check and save").performClick()
        rule.waitUntil(5_000) { !open }
        assertEquals(key, store.key(sonarr, "https://sonarr.example"))

        // Only the category changes: no new check, and the key stays.
        val before = checks.size
        rule.runOnIdle { open = true }
        rule.onNodeWithText("A key is saved. Leave this empty to keep it.").assertExists()
        rule.onNodeWithTag("$MANAGER_SETUP_TAG.category").performScrollTo().performTextReplacement("tv")
        rule.onNodeWithText("Save").performClick()
        rule.waitUntil(5_000) { !open }
        assertEquals(before, checks.size)
        assertEquals(MediaManagerSetups.Setup("https://sonarr.example", "tv"), store.all()[sonarr])
        assertEquals(key, store.key(sonarr, "https://sonarr.example"))
    }

    @Test fun connectionsSaysWhatIsSetUpAndKeepsTheOneTimeImport() {
        store.save(sonarr, MediaManagerSetups.Setup("https://sonarr.example", "tv-sonarr"), key)
        rule.setContent { ChunksTheme { Surface { MediaManagerConnectionPanel() } } }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Change Sonarr").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Sonarr · category “tv-sonarr” · import by hand").assertExists()
        listOf("Set up Radarr", "Check Sonarr", "Check Radarr", "Import to Sonarr", "Import to Radarr").forEach { rule.onNodeWithText(it).assertExists() }
        rule.onRoot().captureRoboImage("build/chunks-visual/manager-connections.png")
    }

    @Test fun aNewRuleOffersToLeaveOutTheCategoryTheManagerWatches() {
        listOf(RememberedRemoteLogin.PREFS, RememberedRemoteProfileRoster.PREFS, "chunks_completion_handoff_v1")
            .forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
        store.save(sonarr, MediaManagerSetups.Setup(null, "tv-sonarr"), null)
        val roster = RememberedRemoteProfileRoster(context)
        assertTrue(RemoteCredentialLock.saveVerifiedPairIfCurrent(RememberedRemoteLogin(context), roster,
            io.github.gamesbyian.chunks.rpc.RemoteCredentials("https://wood.example/RPC2", "alice", "pw"), RemoteCredentialLock.beginConnection(), "Wood"))
        val id = roster.list().single().id
        rule.setContent { ChunksTheme { Surface { MediaCompletionHandoffSection(client = id) } } }
        fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size
        rule.waitUntil(10_000) { shown("Set up an automatic rule…") == 1 }
        rule.onNodeWithText("Set up an automatic rule…").performClick()
        val choice = "Leave out transfers in the category “tv-sonarr”"
        rule.waitUntil(5_000) { shown(choice) == 1 }
        rule.onNodeWithText(choice).performScrollTo()
        rule.onNode(isDialog()).captureRoboImage("build/chunks-visual/manager-rule.png")
        rule.onNodeWithText("Category, tag or label (optional)").performScrollTo().performTextInput("TV-Sonarr")
        rule.waitForIdle()
        assertEquals("a rule for that very category keeps it", 0, shown(choice))
        rule.onNodeWithText("Radarr").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("Radarr has no category set up", 0, shown("Leave out transfers"))
    }
}
