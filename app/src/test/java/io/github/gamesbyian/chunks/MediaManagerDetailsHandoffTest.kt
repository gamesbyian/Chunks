package io.github.gamesbyian.chunks

import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.media.MediaManagerKind
import com.github.takahirom.roborazzi.captureRoboImage
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onRoot
import java.security.Security
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** F12.08 from Details: offered only for a complete remote transfer and a manager in use, prefilled for review, never sent. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class MediaManagerDetailsHandoffTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "ab".repeat(20)

    private val context: android.content.Context = androidx.test.core.app.ApplicationProvider.getApplicationContext()
    private val key = "0123456789abcdef".repeat(2)

    @Before fun fresh() {
        Security.addProvider(SoftKeystore())
        listOf("chunks_media_managers_v1", "chunks_completion_handoff_v1").forEach {
            context.getSharedPreferences(it, 0).edit().clear().commit() }
    }
    @After fun stop() { Security.removeProvider("AndroidKeyStore") }

    private fun setUp(kind: MediaManagerKind, address: String?, category: String?) = assertTrue(
        MediaManagerSetups(context).save(kind, MediaManagerSetups.Setup(address, category), key.takeIf { address != null }))

    private fun render(environment: EnvironmentId, progressPpm: Int, labels: List<String>? = null) {
        val id = UnifiedTransferKey.of(environment, hash)
        val detail = UnifiedTransferDetails.resolve(id, listOf(EnvironmentTransferSnapshot(environment,
            EnvironmentAvailability.LIVE, true, 100L, listOf(UnifiedTransferObservation(id, "Show S01", "Show S01",
                100L, progressPpm, false, 0L, 0L, null, reportedSaveFolder = "/downloads/complete", clientLabels = labels)))), null, 110L)
        rule.setContent { ChunksTheme { Surface { UnifiedTransferDetailPanel(detail, "Test client", onBack = {}) } } }
        DetailsActions.section(rule, DetailsSection.STORAGE)
        rule.waitUntil(5_000) { shown("Save folder: ") > 0 }
        // The read of what is set up runs off the main thread.
        repeat(5) { Thread.sleep(60); rule.waitForIdle() }
    }

    private fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size
    private fun everything() = rule.onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = true).fetchSemanticsNodes()
        .joinToString("\n") { node -> node.config.joinToString { "${it.key.name}=${it.value}" } }

    @Test fun nothingIsOfferedUntilAManagerIsSetUp() {
        render(EnvironmentId("media-handoff-none"), 1_000_000)
        assertEquals(0, shown("Import to")); assertEquals(0, shown("Media import"))
    }

    @Test fun aCategoryAloneIsForAddAndOffersNoImport() {
        setUp(MediaManagerKind.SONARR, null, "tv-sonarr")
        render(EnvironmentId("media-handoff-category"), 1_000_000)
        assertEquals(0, shown("Import to"))
    }

    @Test fun onlyTheManagerInUseIsOfferedAndItsSavedKeyIsNeverShown() {
        setUp(MediaManagerKind.SONARR, "https://sonarr.example", "tv-sonarr")
        render(EnvironmentId("media-handoff-remote"), 1_000_000, listOf("TV-Sonarr"))
        rule.onNodeWithText("Import to Sonarr").performScrollTo().assertExists()
        assertEquals(0, shown("Import to Radarr"))
        rule.onRoot().captureRoboImage("build/chunks-visual/manager-details-sonarr.png")
        // Offering the action sends nothing. The dialog owns the one request, and says where its folder comes from.
        assertEquals(0, shown("Send one import request"))
        rule.onNodeWithText("Import to Sonarr").performClick()
        rule.waitUntil(5_000) { shown("Uses the Sonarr you set up.") == 1 }
        assertEquals("Sonarr handles its own category", 1, shown("so Sonarr may import it by itself"))
        rule.onNodeWithText("Suggested from the folder the client reports", substring = true).assertExists()
        rule.onNodeWithText("/downloads/complete/Show S01").assertExists()
        rule.onNodeWithText("Send one import request").assertIsEnabled()
        assertEquals(0, shown("Sonarr API key")); assertFalse(everything().contains(key))
        rule.onNode(isDialog()).captureRoboImage("build/chunks-visual/manager-import-dialog.png")
        rule.onNodeWithText("Use another Sonarr").performScrollTo().performClick()
        rule.waitUntil(5_000) { shown("Sonarr API key") > 0 }
        rule.onNodeWithText("Send one import request").assertIsNotEnabled()
        assertFalse(everything().contains(key))
    }

    @Test fun anAutomaticRuleAlsoCountsAsUsingItsManager() {
        assertTrue(CompletionHandoff.Store(context).add(CompletionHandoff.Rule("rule", "client", "binding", MediaManagerKind.RADARR,
            "https://radarr.example", "/downloads", "/data"), key))
        render(EnvironmentId("media-handoff-rule"), 1_000_000)
        rule.onNodeWithText("Import to Radarr").performScrollTo().assertExists()
        assertEquals(0, shown("Import to Sonarr"))
    }

    @Test fun aLocalTransferOffersNoHandoff() {
        setUp(MediaManagerKind.SONARR, "https://sonarr.example", null)
        render(EnvironmentSnapshots.LOCAL, 1_000_000)
        assertEquals(0, shown("Import to"))
    }

    @Test fun anIncompleteRemoteTransferOffersNoHandoff() {
        setUp(MediaManagerKind.SONARR, "https://sonarr.example", null)
        render(EnvironmentId("media-handoff-partial"), 999_999)
        assertEquals(0, shown("Import to"))
    }
}
