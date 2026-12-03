package io.github.gamesbyian.chunks

import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.SlowDownloadDiagnosis
import io.github.gamesbyian.chunks.model.SlowDownloadDiagnosis.Evidence
import io.github.gamesbyian.chunks.model.SlowDownloadDiagnosis.Stage
import io.github.gamesbyian.chunks.model.SwarmHealthFacts
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F08.12: staged, cancellable diagnosis from current reads only; tested, inferred and unknown stay distinct. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class SlowDownloadDiagnosisTest {
    @get:Rule val rule = createComposeRule()

    private val key = UnifiedTransferKey.of(EnvironmentId("diagnosis-test"), "ef".repeat(20))
    private val size = 100L * 1024 * 1024

    private fun detail(
        at: Long, ppm: Int = 250_000, started: Boolean? = true, swarm: SwarmHealthFacts? = null,
        availability: EnvironmentAvailability = EnvironmentAvailability.LIVE, hasError: Boolean = false,
        metadataPending: Boolean? = false, peers: Int? = null
    ) = UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(key.environment, availability, true, at,
        listOf(UnifiedTransferObservation(key, "Film", "Film", size, ppm, started, 0L, 0L, peers, hasError = hasError,
            metadataPending = metadataPending, swarm = swarm)))), null, at + 10)

    private fun facts(connected: Int?, seeds: Int? = null, trackerSeeds: Int? = null, known: Int? = null,
        availability: Int? = null) = SwarmHealthFacts("Local engine", connected, seeds, trackerSeeds, null, known, availability)

    private fun run(vararg details: io.github.gamesbyian.chunks.model.UnifiedTransferDetail) =
        SlowDownloadDiagnosis.diagnose(details.last(), details.mapNotNull { SlowDownloadDiagnosis.sample(it) })

    @Test fun noPeersAndNoSeedsIsAnInferredCauseWithTestedFacts() {
        val findings = run(detail(0, swarm = facts(0, 0, trackerSeeds = 0, known = 0)),
            detail(12_000, swarm = facts(0, 0, trackerSeeds = 0, known = 0)))
        assertEquals(listOf(Stage.READ, Stage.STATE, Stage.PEERS, Stage.AVAILABILITY, Stage.BYTES), findings.map { it.stage })
        val peers = findings.single { it.stage == Stage.PEERS }
        assertEquals(Evidence.INFERRED, peers.evidence)
        assertTrue(peers.text.contains("tracker reports no seeds"))
        assertEquals(Evidence.UNKNOWN, findings.single { it.stage == Stage.AVAILABILITY }.evidence)
        val bytes = findings.single { it.stage == Stage.BYTES }
        assertEquals(Evidence.TESTED, bytes.evidence)
        assertEquals("Completed bytes did not grow in 12s.", bytes.text)
    }

    @Test fun knownButUnconnectedPeersPointAtTheNetworkNotTheSwarm() {
        val peers = run(detail(0, swarm = facts(0, 0, known = 40)), detail(12_000, swarm = facts(0, 0, known = 40)))
            .single { it.stage == Stage.PEERS }
        assertEquals(Evidence.INFERRED, peers.evidence)
        assertTrue(peers.text.contains("40 peer addresses are known"))
        assertEquals("Check that this client's network allows peer connections.", peers.nextAction)
    }

    @Test fun growthAndAvailabilityAreTestedWhenReported() {
        val findings = run(detail(0, ppm = 100_000, swarm = facts(5, 0, availability = 800)),
            detail(15_000, ppm = 200_000, swarm = facts(5, 0, availability = 800)))
        assertEquals("Connected to 5 peers, 0 of them seeds.", findings.single { it.stage == Stage.PEERS }.text)
        assertEquals(Evidence.INFERRED, findings.single { it.stage == Stage.AVAILABILITY }.evidence)
        assertEquals("Completed bytes grew by 10.0 MiB in 15s.", findings.single { it.stage == Stage.BYTES }.text)
    }

    @Test fun unreportedFactsAreUnknownNeverZero() {
        val findings = run(detail(0, started = null, metadataPending = true), detail(12_000, started = null, metadataPending = true))
        assertEquals(Evidence.TESTED, findings.single { it.stage == Stage.STATE }.evidence)
        assertTrue(findings.single { it.stage == Stage.STATE }.text.startsWith("Waiting for metadata"))
        assertEquals(Evidence.UNKNOWN, findings.single { it.stage == Stage.PEERS }.evidence)
        assertEquals("metadata pending means size x progress is not completed bytes",
            Evidence.UNKNOWN, findings.single { it.stage == Stage.BYTES }.evidence)
        assertNull(SlowDownloadDiagnosis.completedBytes(detail(0, metadataPending = true).observation!!))
    }

    @Test fun aStateThatExplainsItEndsTheCheckThere() {
        val stopped = run(detail(0, started = false))
        assertEquals(listOf(Stage.READ, Stage.STATE), stopped.map { it.stage })
        assertEquals("Start it if you want it to download.", stopped.last().nextAction)
        assertTrue(SlowDownloadDiagnosis.conclusiveNow(detail(0, ppm = 1_000_000).observation!!))
        assertTrue(SlowDownloadDiagnosis.conclusiveNow(detail(0, hasError = true).observation!!))
        assertFalse(SlowDownloadDiagnosis.conclusiveNow(detail(0).observation!!))
    }

    @Test fun onlyNewerCurrentReadsAreWatched() {
        val first = SlowDownloadDiagnosis.sample(detail(1_000))!!
        var samples = SlowDownloadDiagnosis.watch(emptyList(), first)
        samples = SlowDownloadDiagnosis.watch(samples, SlowDownloadDiagnosis.sample(detail(1_000)))
        assertEquals("a repeated read is not a second sample", 1, samples.size)
        assertNull("a stale read is not watched", SlowDownloadDiagnosis.sample(detail(5_000, availability = EnvironmentAvailability.STALE)))
        samples = SlowDownloadDiagnosis.watch(samples, SlowDownloadDiagnosis.sample(detail(6_000)))
        assertFalse("two reads 5s apart are not enough", SlowDownloadDiagnosis.enoughWatched(samples))
        samples = SlowDownloadDiagnosis.watch(samples, SlowDownloadDiagnosis.sample(detail(11_000)))
        assertTrue(SlowDownloadDiagnosis.enoughWatched(samples))
        val noRead = SlowDownloadDiagnosis.diagnose(detail(12_000, availability = EnvironmentAvailability.STALE), samples)
        assertEquals("without a current read nothing is diagnosed", listOf(Stage.READ), noRead.map { it.stage })
        assertEquals(Evidence.UNKNOWN, noRead.single().evidence)
    }

    @Test fun detailsRunsTheCheckFromCurrentReadsAndCanCancelIt() {
        val current = mutableStateOf(detail(1_000, swarm = facts(0, 0, trackerSeeds = 0, known = 0)))
        rule.setContent { ChunksTheme { Surface { UnifiedTransferDetailPanel(current.value, "Test client", onBack = {}) } } }
        rule.onNodeWithText("Diagnose").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Watching current reads: 1 so far, 0s watched.").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Cancel check").performScrollTo().performClick()
        rule.onNodeWithText("Check cancelled. Nothing was changed.").assertExists()
        current.value = detail(20_000, swarm = facts(0, 0, trackerSeeds = 0, known = 0))
        rule.waitForIdle()
        rule.onNodeWithText("Check cancelled. Nothing was changed.").assertExists()

        rule.onNodeWithText("Diagnose again").performScrollTo().performClick()
        current.value = detail(32_000, swarm = facts(0, 0, trackerSeeds = 0, known = 0))
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Connected peers (inferred): Connected to no peers, and the tracker reports no seeds",
                substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Completed bytes (tested): Completed bytes did not grow in 12s.").assertExists()
        rule.onNodeWithText("Tested: read from the client now. Inferred: a likely cause, not proven. Unknown: not reported.")
            .assertExists()
    }

    @Test fun withoutEnoughCurrentReadsTheCheckStopsAndSaysSo() {
        rule.mainClock.autoAdvance = false
        rule.setContent { ChunksTheme { Surface { UnifiedTransferDetailPanel(detail(1_000), "Test client", onBack = {}) } } }
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithText("Diagnose").performScrollTo().performClick()
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Watching current reads: 1 so far, 0s watched.").assertExists()
        rule.mainClock.advanceTimeBy(SlowDownloadDiagnosis.TIMEOUT_MILLIS + 1_000)
        rule.onNodeWithText("Stopped after 2 min: only 1 current reads arrived, so the check could not finish. " +
            "Nothing was changed.").assertExists()
        rule.onNodeWithText("Diagnose again").assertExists()
    }

    @Test fun aStaleReadCannotStartTheCheck() {
        rule.setContent { ChunksTheme { Surface {
            UnifiedTransferDetailPanel(detail(1_000, availability = EnvironmentAvailability.STALE), "Test client", onBack = {})
        } } }
        rule.onNodeWithText("Diagnose").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Needs a current read:", substring = true).assertExists()
    }
}
