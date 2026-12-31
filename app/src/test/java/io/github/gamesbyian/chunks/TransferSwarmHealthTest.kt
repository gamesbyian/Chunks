package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.SwarmHealthFacts
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F08.11: connected, tracker-reported and known-address evidence stay separate; unknown is never zero. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class TransferSwarmHealthTest {
    @get:Rule val rule = createComposeRule()

    @Test fun libtorrentUnknownsStayUnknown() {
        val facts = SwarmHealthFacts.libtorrent(numPeers = 3, numSeeds = 5, numComplete = -1, numIncomplete = -1,
            listPeers = 12, distributedCopies = -1f)
        assertEquals("connected seeds can never exceed connected peers", 3, facts.connectedSeeds)
        assertNull(facts.trackerReportedSeeds)
        assertNull(facts.availabilityThousandths)
        assertEquals(1_250, SwarmHealthFacts.libtorrent(1, 1, 40, 7, 9, 1.25f).availabilityThousandths)
        assertNull(SwarmHealthFacts.libtorrent(1, 1, 0, 0, 1, Float.NaN).availabilityThousandths)
    }

    @Test fun reopeningHealthReportRequiresNewNameConsent() {
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalTransferHealthExportPanel(emptyList(), stale = false)
                }
            }
        }
        val open = rule.onNodeWithText("Save download-health report")
        val names = rule.onNodeWithText("Include original torrent names (may be sensitive)")
        open.performClick()
        names.performScrollTo().assertIsOff().performClick().assertIsOn()
        rule.onNodeWithText("Close download-health report").performScrollTo().performClick()
        open.performClick()
        names.performScrollTo().assertIsOff()
    }

    @Test fun optionalSwarmNumbersRetainTheirExactIntegralRange() {
        for (value in listOf(42.toByte(), 42.toShort(), 42, 42L, java.math.BigInteger.valueOf(42))) {
            assertEquals(42, SwarmHealthFacts.count(value))
        }
        for (value in listOf(-1, 10_000_001L, 4.0, 1f, "42", java.math.BigDecimal("1.0"))) {
            assertNull(SwarmHealthFacts.count(value))
        }
    }

    @Test fun eachKindOfEvidenceHasItsOwnLine() {
        val lines = swarmHealthLines(SwarmHealthFacts("Local engine", 4, 1, 120, 33, 57, 2_340), true, null)
        assertEquals(listOf(
            "Connected now: 4 peers, of which 1 are seeds.",
            "Tracker-reported swarm: 120 seeds, 33 leechers.",
            "Known peer addresses: 57, from trackers, DHT or peer exchange. Not all are reachable or connected.",
            "Availability among connected peers: 2.34 copies.",
            "Source: Local engine, observation time unknown."), lines)
        val unknown = swarmHealthLines(SwarmHealthFacts("Local engine", null, null, null, 0, null, null), false, null)
        assertEquals("Connected now: not reported.", unknown[0])
        assertEquals("a reported zero stays zero; the unreported half is unknown",
            "Tracker-reported swarm: unknown seeds, 0 leechers.", unknown[1])
        assertEquals("Known peer addresses: not reported.", unknown[2])
        assertTrue(unknown[4].startsWith("Last known, source: Local engine"))
    }

    @Test fun detailsShowsSwarmHealthOnlyWhenTheEngineReportsIt() {
        val key = UnifiedTransferKey.of(EnvironmentId("swarm-test"), "cd".repeat(20))
        fun detail(swarm: SwarmHealthFacts?) = UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(
            key.environment, EnvironmentAvailability.LIVE, true, 1_000L, listOf(UnifiedTransferObservation(key, "Film",
                "Film", 100L, 500_000, true, 0L, 0L, 2, swarm = swarm)))), null, 1_010L)
        rule.setContent { ChunksTheme { Surface {
            UnifiedTransferDetailPanel(detail(SwarmHealthFacts("Local engine", 2, 1, null, null, 8, 1_500)), "Test client", onBack = {})
        } } }
        DetailsActions.section(rule, DetailsSection.PEERS)
        rule.onNodeWithText("Swarm health").assertExists()
        rule.onNodeWithText("Connected now: 2 peers, of which 1 are seeds.").assertExists()
        rule.onNodeWithText("Tracker-reported swarm: not reported.").assertExists()
        rule.onNodeWithText("Source: Local engine, observed", substring = true).assertExists()
    }

    @Test fun aSourceWithoutSwarmFactsShowsNoCard() {
        val key = UnifiedTransferKey.of(EnvironmentId("swarm-none"), "ef".repeat(20))
        val detail = UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(key.environment,
            EnvironmentAvailability.LIVE, true, 1_000L, listOf(UnifiedTransferObservation(key, "Film", "Film", 100L,
                500_000, true, 0L, 0L, null)))), null, 1_010L)
        rule.setContent { ChunksTheme { Surface { UnifiedTransferDetailPanel(detail, "Test client", onBack = {}) } } }
        DetailsActions.section(rule, DetailsSection.PEERS)
        // Said after a moment, because a client may still be reading.
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Test client has nothing to show here for this transfer now.")
            .fetchSemanticsNodes().isNotEmpty() }
        assertTrue(rule.onAllNodesWithText("Swarm health").fetchSemanticsNodes().isEmpty())
    }
}
