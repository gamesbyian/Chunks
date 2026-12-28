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
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** F12.08 from Details: offered only for a complete remote transfer, prefilled for review, never sent. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class MediaManagerDetailsHandoffTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "ab".repeat(20)

    private fun render(environment: EnvironmentId, progressPpm: Int) {
        val key = UnifiedTransferKey.of(environment, hash)
        val detail = UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(environment,
            EnvironmentAvailability.LIVE, true, 100L, listOf(UnifiedTransferObservation(key, "Show S01", "Show S01",
                100L, progressPpm, false, 0L, 0L, null, reportedSaveFolder = "/downloads/complete")))), null, 110L)
        rule.setContent { ChunksTheme { Surface { UnifiedTransferDetailPanel(detail, "Test client", onBack = {}) } } }
        DetailsActions.section(rule, DetailsSection.STORAGE)
    }

    @Test fun aCompleteRemoteTransferOffersBothManagersWithTheReviewNote() {
        render(EnvironmentId("media-handoff-remote"), 1_000_000)
        rule.onNodeWithText("Import to Sonarr").performScrollTo().assertExists()
        rule.onNodeWithText("Import to Radarr").performScrollTo().assertExists()
        val pair = listOf("Import to Sonarr", "Import to Radarr").map { rule.onNodeWithText(it).fetchSemanticsNode().boundsInRoot }
        assertEquals("side by side", pair[0].top, pair[1].top)
        // Offering the action sends nothing. The dialog owns the one request, and says where its folder comes from.
        assertEquals(0, rule.onAllNodesWithText("Send one import request").fetchSemanticsNodes().size)
        rule.onNodeWithText("Import to Sonarr").performClick()
        rule.onNodeWithText("Suggested from the folder the client reports", substring = true).assertExists()
        rule.onNodeWithText("/downloads/complete/Show S01").assertExists()
    }

    @Test fun aLocalTransferOffersNoHandoff() {
        render(EnvironmentSnapshots.LOCAL, 1_000_000)
        assertEquals(0, rule.onAllNodesWithText("Import to Sonarr").fetchSemanticsNodes().size)
    }

    @Test fun anIncompleteRemoteTransferOffersNoHandoff() {
        render(EnvironmentId("media-handoff-partial"), 999_999)
        assertEquals(0, rule.onAllNodesWithText("Import to Sonarr").fetchSemanticsNodes().size)
    }
}
