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
import io.github.gamesbyian.chunks.model.TrackerFacts
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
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
        metadataPending: Boolean? = false, peers: Int? = null, trackers: TrackerFacts? = null,
        queued: Boolean = false, completedBytes: Long? = size * ppm / 1_000_000,
        payloadSize: Long? = size, addedAt: Long? = null
    ) = UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(key.environment, availability, true, at,
        listOf(UnifiedTransferObservation(key, "Film", "Film", payloadSize, ppm, started, 0L, 0L, peers, addedAtEpochMillis = addedAt, hasError = hasError,
            metadataPending = metadataPending, swarm = swarm, trackers = trackers,
            waitingToDownload = queued, completedPayloadBytes = completedBytes)))), null, at + 10)

    private fun facts(connected: Int?, seeds: Int? = null, trackerSeeds: Int? = null, known: Int? = null,
        availability: Int? = null) = SwarmHealthFacts("Local engine", connected, seeds, trackerSeeds, null, known, availability)

    private fun run(vararg details: io.github.gamesbyian.chunks.model.UnifiedTransferDetail) =
        SlowDownloadDiagnosis.diagnose(details.last(), details.mapNotNull { SlowDownloadDiagnosis.sample(it) })

    @Test fun contextualDiagnosisWaitsForSettledReadsAndClearsWhenProgressResumes() {
        val first = detail(1_000, peers = 0)
        val transient = detail(2_000, peers = 0)
        val stalled = detail(12_000, peers = 0)
        val samples = SlowDownloadDiagnosis.watchContext(emptyList(), first)
        val two = SlowDownloadDiagnosis.watchContext(samples, transient)
        assertEquals(null, SlowDownloadDiagnosis.contextualReason(transient, two))
        val settled = SlowDownloadDiagnosis.watchContext(two, stalled)
        assertTrue(SlowDownloadDiagnosis.contextualReason(stalled, settled).orEmpty().contains("connected"))
        val recovering = detail(13_000, peers = 1, ppm = 260_000)
        val recovered = SlowDownloadDiagnosis.watchContext(settled, recovering)
        assertEquals(null, SlowDownloadDiagnosis.contextualReason(recovering, recovered))
        val stale = detail(13_000, peers = 0, availability = EnvironmentAvailability.STALE)
        assertEquals(null, SlowDownloadDiagnosis.contextualReason(stale, settled))
        assertEquals(emptyList<SlowDownloadDiagnosis.Sample>(), SlowDownloadDiagnosis.watchContext(settled, stale))
    }

    @Test fun contextualDiagnosisSeparatesExplicitQueueFromIntentionalStop() {
        val queued = detail(1_000, started = false, queued = true)
        val paused = detail(1_000, started = false)
        assertTrue(SlowDownloadDiagnosis.contextualReason(queued, emptyList()).orEmpty().contains("slot"))
        assertEquals(null, SlowDownloadDiagnosis.contextualReason(paused, emptyList()))
    }

    @Test fun receivedPayloadCanGrowBeforeCompletionButCannotCrossRegistrationsOrResets() {
        val local = UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, key.infoHash)
        fun read(at: Long, token: String, down: Long?) = UnifiedTransferDetails.resolve(local, listOf(
            EnvironmentTransferSnapshot(local.environment, EnvironmentAvailability.LIVE, true, at, listOf(
                requireNotNull(detail(at).observation).copy(key = local, localRegistration = token,
                    localPayloadTraffic = down?.let { io.github.gamesbyian.chunks.model.LocalPayloadTraffic(token, it, 0) })
            ))), null, at + 10)
        val first = requireNotNull(SlowDownloadDiagnosis.sample(read(1000, "one", 100)))
        fun result(down: Long?) = read(12000, "one", down).let { last ->
            SlowDownloadDiagnosis.diagnose(last, listOf(first, requireNotNull(SlowDownloadDiagnosis.sample(last))),
                SlowDownloadDiagnosis.FreeSpace.NotReported).single { it.stage == Stage.RECEIVED }
        }
        assertTrue(result(123).text.contains("23 payload bytes"))
        assertEquals(Evidence.UNKNOWN, result(12).evidence)
        assertEquals(Evidence.UNKNOWN, result(null).evidence)
        val replacement = requireNotNull(SlowDownloadDiagnosis.sample(read(12000, "new", 200)))
        assertEquals(listOf(replacement), SlowDownloadDiagnosis.watch(listOf(first), replacement))
    }

    @Test fun noPeersAndNoSeedsIsAnInferredCauseWithTestedFacts() {
        val findings = run(detail(0, swarm = facts(0, 0, trackerSeeds = 0, known = 0)),
            detail(12_000, swarm = facts(0, 0, trackerSeeds = 0, known = 0)))
        assertEquals(listOf(Stage.READ, Stage.STATE, Stage.PEERS, Stage.TRACKERS, Stage.AVAILABILITY, Stage.BYTES),
            findings.map { it.stage })
        assertEquals("an unreported tracker state is unknown, never failing", Evidence.UNKNOWN,
            findings.single { it.stage == Stage.TRACKERS }.evidence)
        val peers = findings.single { it.stage == Stage.PEERS }
        assertEquals(Evidence.INFERRED, peers.evidence)
        assertTrue(peers.text.contains("tracker reports no seeds"))
        assertEquals(Evidence.UNKNOWN, findings.single { it.stage == Stage.AVAILABILITY }.evidence)
        val bytes = findings.single { it.stage == Stage.BYTES }
        assertEquals(Evidence.TESTED, bytes.evidence)
        assertEquals("Completed bytes did not grow in 12s.", bytes.text)
    }

    /** F08.12 tracker stage: from announce outcomes the engine already reports; no announce is sent. */
    @Test fun trackerStageSeparatesNoTrackersAllFailingAnsweringAndNotYetAnswered() {
        fun trackers(t: TrackerFacts, connected: Int = 0) =
            run(detail(0, swarm = facts(connected), trackers = t), detail(12_000, swarm = facts(connected), trackers = t))
                .single { it.stage == Stage.TRACKERS }
        val none = trackers(TrackerFacts(0, 0, 0, 0))
        assertEquals(Evidence.TESTED, none.evidence)
        assertEquals("This transfer has no trackers, so peers can come only from DHT, peer exchange or local discovery.", none.text)
        assertEquals("If the original .torrent lists trackers, add them back from it.", none.nextAction)
        assertEquals("with peers, no repair is suggested", null, trackers(TrackerFacts(0, 0, 0, 0), connected = 3).nextAction)
        val failing = trackers(TrackerFacts(2, 0, 0, 2))
        assertEquals("All 2 trackers failed their latest announce, so no new peers are coming from trackers.", failing.text)
        assertTrue(failing.nextAction!!.contains("Do not re-add the transfer."))
        assertEquals("1 of 3 trackers answered their latest announce.", trackers(TrackerFacts(3, 1, 1, 1)).text)
        assertEquals("No tracker has answered yet: 1 announcing, 1 failed, 1 not contacted yet.",
            trackers(TrackerFacts(3, 0, 1, 1)).text)
        assertEquals("an inconsistent report is unknown, not guessed", null, TrackerFacts.of(1, 1, 1, 0))
        assertEquals(TrackerFacts(2, 1, 0, 1), TrackerFacts.of(2, 1, 0, 1))
    }

    @Test fun knownButUnconnectedPeersPointAtTheNetworkNotTheSwarm() {
        val peers = run(detail(0, swarm = facts(0, 0, known = 40)), detail(12_000, swarm = facts(0, 0, known = 40)))
            .single { it.stage == Stage.PEERS }
        assertEquals(Evidence.INFERRED, peers.evidence)
        assertTrue(peers.text.contains("40 peer addresses are known"))
        assertEquals("Check that this client's network allows peer connections.", peers.nextAction)
    }

    @Test fun aReportedZeroAvailabilityDoesNotBecomeAFullCopyWhenThereAreNoPeers() {
        val report = run(detail(0, swarm = facts(0, availability = 0)),
            detail(12_000, swarm = facts(0, availability = 0))).single { it.stage == Stage.AVAILABILITY }
        assertEquals(Evidence.TESTED, report.evidence)
        assertEquals("The client reports piece availability below one full copy.", report.text)
    }

    @Test fun growthAndAvailabilityAreTestedWhenReported() {
        val findings = run(detail(0, ppm = 100_000, swarm = facts(5, 0, availability = 800)),
            detail(15_000, ppm = 200_000, swarm = facts(5, 0, availability = 800)))
        assertEquals("Connected to 5 peers, 0 of them seeds.", findings.single { it.stage == Stage.PEERS }.text)
        assertEquals(Evidence.INFERRED, findings.single { it.stage == Stage.AVAILABILITY }.evidence)
        assertEquals("Completed bytes grew by 10.0 MiB in 15s.", findings.single { it.stage == Stage.BYTES }.text)
    }

    @Test fun roundedProgressCannotProveGrowthOrAStallAndMissingCountersBreakComparison() {
        val first = detail(0, completedBytes = null)
        val flat = detail(12_000, completedBytes = null)
        val larger = detail(12_000, ppm = 300_000, completedBytes = null)
        assertEquals(Evidence.UNKNOWN, run(first, flat).single { it.stage == Stage.BYTES }.evidence)
        assertEquals(Evidence.INFERRED, run(first, larger).single { it.stage == Stage.BYTES }.evidence)
        assertEquals(Evidence.UNKNOWN, run(detail(0), larger).single { it.stage == Stage.BYTES }.evidence)
        assertEquals(Evidence.UNKNOWN, run(first, detail(12_000)).single { it.stage == Stage.BYTES }.evidence)
        val samples = listOfNotNull(SlowDownloadDiagnosis.sample(first), SlowDownloadDiagnosis.sample(flat))
        val free = SlowDownloadDiagnosis.FreeSpace.Bytes(1024)
        assertEquals(Evidence.INFERRED, SlowDownloadDiagnosis.diagnose(flat, samples, free)
            .single { it.stage == Stage.STORAGE }.evidence)
        assertNull(SlowDownloadDiagnosis.sample(detail(0, completedBytes = size + 1))?.completedBytes)
    }

    @Test fun sizeOrRegistrationChangesStartAFreshWindow() {
        val watched = listOfNotNull(SlowDownloadDiagnosis.sample(detail(1000, addedAt = 100)))
        for (next in listOf(detail(13000, addedAt = 200), detail(13000, payloadSize = size * 2, addedAt = 100))) {
            val result = SlowDownloadDiagnosis.watchDetail(watched, next)
            assertEquals(listOf(13000L), result.map { it.atEpochMillis })
            assertFalse(SlowDownloadDiagnosis.enoughWatched(result))
        }
    }

    @Test fun whatTheClientIsAskedFillsOnlyWhatItsListLeavesOut() {
        val reads = listOf(detail(0, metadataPending = null, payloadSize = null, ppm = 0, completedBytes = null),
            detail(12_000, metadataPending = null, payloadSize = null, ppm = 0, completedBytes = null))
        val asked = SlowDownloadDiagnosis.diagnose(reads.last(), reads.mapNotNull { SlowDownloadDiagnosis.sample(it) },
            reported = SlowDownloadDiagnosis.Reported(TrackerFacts.of(2, 0, 0, 2), connectedPeers = 0, asked = true))
        assertEquals(Evidence.INFERRED, asked.single { it.stage == Stage.STATE }.evidence)
        assertTrue("no size yet" in asked.single { it.stage == Stage.STATE }.text)
        assertTrue(asked.single { it.stage == Stage.TRACKERS }.text.startsWith("All 2 trackers failed"))
        assertTrue(asked.single { it.stage == Stage.PEERS }.text.startsWith("Connected to no peers"))
        assertTrue("also asked" in asked.first().text)
        val checking = SlowDownloadDiagnosis.diagnose(detail(0), listOfNotNull(SlowDownloadDiagnosis.sample(detail(0))),
            reported = SlowDownloadDiagnosis.Reported(checking = true, asked = true))
        assertTrue("checking data" in checking.single { it.stage == Stage.STATE }.text)
        // The transfer list's own answer wins over the extra read.
        val listed = detail(0, trackers = TrackerFacts.of(1, 1, 0, 0), peers = 4)
        val own = SlowDownloadDiagnosis.diagnose(listed, listOfNotNull(SlowDownloadDiagnosis.sample(listed)),
            reported = SlowDownloadDiagnosis.Reported(TrackerFacts.of(2, 0, 0, 2), connectedPeers = 0, asked = true))
        assertTrue(own.single { it.stage == Stage.TRACKERS }.text.startsWith("1 of 1"))
        assertTrue(own.single { it.stage == Stage.PEERS }.text.startsWith("Connected to 4"))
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
        val afterGap = SlowDownloadDiagnosis.watch(samples, SlowDownloadDiagnosis.sample(detail(60_000)))
        assertEquals(listOf(60_000L), afterGap.map { it.atEpochMillis })
        assertFalse(SlowDownloadDiagnosis.enoughWatched(afterGap))
    }

    @Test fun queueExplainsTheWaitAndADecreasedCounterCannotProveNoProgress() {
        val queued = run(detail(0, queued = true))
        assertEquals(listOf(Stage.READ, Stage.STATE), queued.map { it.stage })
        assertTrue(queued.last().text.contains("waiting in its download queue"))
        val bytes = run(detail(0, completedBytes = 10), detail(6_000, completedBytes = 20),
            detail(12_000, completedBytes = 10)).single { it.stage == Stage.BYTES }
        assertEquals(Evidence.UNKNOWN, bytes.evidence)
        assertTrue(bytes.text.contains("went down"))
        val growth = run(detail(0, completedBytes = 100), detail(12_000, completedBytes = 101))
        assertTrue(growth.single { it.stage == Stage.BYTES }.text.startsWith("Completed bytes grew"))
    }

    @Test fun detailsRequiresTheChosenWindowOfCurrentReadsAfterALostRead() {
        val current = mutableStateOf(detail(1_000))
        rule.setContent { ChunksTheme { Surface { UnifiedTransferDetailPanel(current.value, "Test client", onBack = {}) } } }
        DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
        fun waitFor(text: String) = rule.waitUntil(5_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("30 seconds").performScrollTo().performClick()
        rule.onNodeWithText("Diagnose").performScrollTo().performClick()
        waitFor("1 so far, 0s watched")
        current.value = detail(13_000)
        waitFor("2 so far, 12s watched")
        current.value = detail(16_000, availability = EnvironmentAvailability.STALE)
        waitFor("Waiting for a current read.")
        current.value = detail(25_000)
        waitFor("1 so far, 0s watched")
        current.value = detail(40_000)
        waitFor("2 so far, 15s watched")
        current.value = detail(55_000)
        waitFor("Completed bytes did not grow in 30s.")
    }

    @Test fun detailsRunsTheCheckFromCurrentReadsAndCanCancelIt() {
        val current = mutableStateOf(detail(1_000, swarm = facts(0, 0, trackerSeeds = 0, known = 0)))
        rule.setContent { ChunksTheme { Surface { UnifiedTransferDetailPanel(current.value, "Test client", onBack = {}) } } }
        DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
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
        rule.onNodeWithText("Tested: read from the client during this check. Inferred: a likely cause. Unknown: unavailable evidence.")
            .assertExists()
        current.value = detail(35_000, availability = EnvironmentAvailability.STALE)
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Results from the last check.", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun cancellingTheCheckRetiresBothOptionalReads() {
        val started = AtomicInteger()
        val retired = AtomicInteger()
        suspend fun hold(): Nothing {
            started.incrementAndGet()
            try {
                awaitCancellation()
            } finally {
                retired.incrementAndGet()
            }
        }
        rule.setContent {
            ChunksTheme {
                Surface {
                    SlowDownloadDiagnosisSection(detail(1_000), readReported = { hold() }, readFreeSpace = { hold() })
                }
            }
        }

        rule.onNodeWithText("Diagnose").performClick()
        rule.waitUntil(5_000) { started.get() == 2 }
        rule.onNodeWithText("Cancel check").performClick()
        rule.waitUntil(5_000) { retired.get() == 2 }
        rule.onNodeWithText("Check cancelled. Nothing was changed.").assertExists()
    }

    @Test fun withoutEnoughCurrentReadsTheCheckStopsAndSaysSo() {
        rule.setContent { ChunksTheme { Surface { UnifiedTransferDetailPanel(detail(1_000), "Test client", onBack = {}) } } }
        DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
        rule.onNodeWithText("Diagnose").performScrollTo().performClick()
        rule.mainClock.autoAdvance = false
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Watching current reads: 1 so far, 0s watched.").assertExists()
        rule.mainClock.advanceTimeBy(SlowDownloadDiagnosis.TIMEOUT_MILLIS + 1_000)
        rule.onNodeWithText("Stopped after 2 min: only 1 current reads arrived, so the check could not finish. " +
            "Nothing was changed.").assertExists()
        rule.onNodeWithText("Diagnose again").assertExists()
    }

    @Test fun storageStageComparesFreeSpaceWithWhatIsLeftAndNeverGuesses() {
        val samples = listOf(detail(0), detail(15_000)).mapNotNull { SlowDownloadDiagnosis.sample(it) }
        fun storage(free: SlowDownloadDiagnosis.FreeSpace?, latest: io.github.gamesbyian.chunks.model.UnifiedTransferDetail = detail(15_000)) =
            SlowDownloadDiagnosis.diagnose(latest, samples, free).singleOrNull { it.stage == Stage.STORAGE }
        assertNull("no reading supplied, no stage", storage(null))
        // 25% of 100 MiB done: 75 MiB left.
        val short = storage(SlowDownloadDiagnosis.FreeSpace.Bytes(10L * 1024 * 1024))!!
        assertEquals("the client may have reserved the rest", Evidence.INFERRED, short.evidence)
        assertTrue(short.text, short.text.startsWith("The client reports 10.0 MiB free where this transfer saves, but 75.0 MiB is still to download."))
        assertEquals("Free up space on the client's disk, or move this transfer to a folder with more room.", short.nextAction)
        assertEquals("a full disk is certain", Evidence.TESTED, storage(SlowDownloadDiagnosis.FreeSpace.Bytes(0))!!.evidence)
        assertTrue(SlowDownloadDiagnosis.diagnose(detail(15_000), samples, SlowDownloadDiagnosis.FreeSpace.Bytes(0)).first().text
            .endsWith("The only extra request asked the client for its free space."))
        val exact = storage(SlowDownloadDiagnosis.FreeSpace.Bytes(75L * 1024 * 1024))!!
        assertEquals("exactly enough is enough", "75.0 MiB is free where this transfer saves; 75.0 MiB is still to download.", exact.text)
        assertNull(exact.nextAction)
        assertEquals("1.0 GiB is free where this transfer saves.",
            storage(SlowDownloadDiagnosis.FreeSpace.Bytes(1L shl 30), detail(15_000, metadataPending = true))!!.text)
        assertEquals(Evidence.UNKNOWN, storage(SlowDownloadDiagnosis.FreeSpace.NotReported)!!.evidence)
        assertEquals(Evidence.UNKNOWN, storage(SlowDownloadDiagnosis.FreeSpace.Unreadable)!!.evidence)
        // An erroring transfer may have run out of space; a stopped one is explained by its state alone.
        val erroring = SlowDownloadDiagnosis.diagnose(detail(0, hasError = true),
            listOfNotNull(SlowDownloadDiagnosis.sample(detail(0, hasError = true))), SlowDownloadDiagnosis.FreeSpace.Bytes(0))
        assertEquals(listOf(Stage.READ, Stage.STATE, Stage.STORAGE), erroring.map { it.stage })
        assertEquals(listOf(Stage.READ, Stage.STATE), SlowDownloadDiagnosis.diagnose(detail(0, started = false),
            listOfNotNull(SlowDownloadDiagnosis.sample(detail(0, started = false))), SlowDownloadDiagnosis.FreeSpace.Bytes(0))
            .map { it.stage })
    }

    @Test fun localFreeSpaceReadsOnlyAnExistingAbsoluteSaveFolderAndRemotesAreNotRead() {
        val root = java.nio.file.Files.createTempDirectory("chunks-free").toFile()
        try {
            val read = mutableListOf<java.io.File>()
            val reader: (java.io.File) -> Long = { read += it; 42L }
            assertEquals(SlowDownloadDiagnosis.FreeSpace.Bytes(42), LocalSaveFolderFreeSpace.read(root.path, reader))
            for (bad in listOf(null, "relative/folder", root.path + "/missing", root.path + "/../" + root.name)) {
                assertEquals("$bad", SlowDownloadDiagnosis.FreeSpace.Unreadable, LocalSaveFolderFreeSpace.read(bad, reader))
            }
            val link = java.io.File(root, "link").toPath()
            java.nio.file.Files.createSymbolicLink(link, root.toPath())
            assertEquals("a link is not followed", SlowDownloadDiagnosis.FreeSpace.Unreadable,
                LocalSaveFolderFreeSpace.read(link.toString(), reader))
            assertEquals(SlowDownloadDiagnosis.FreeSpace.Unreadable, LocalSaveFolderFreeSpace.read(root.path) { -1L })
            assertEquals("only the valid folder was read", listOf(root), read)
            val remote = UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(key.environment,
                EnvironmentAvailability.LIVE, true, 1L, listOf(UnifiedTransferObservation(key, "Film", "Film", size, 0, true,
                    0L, 0L, 0, reportedSaveFolder = root.path)))), null, 11L)
            assertEquals("a remote path names another machine's disk", SlowDownloadDiagnosis.FreeSpace.NotReported,
                kotlinx.coroutines.runBlocking { LocalSaveFolderFreeSpace.readerFor(remote)() })
            // Only the transfer's own connected client is asked, and only while it still belongs to this session.
            val asked = mutableListOf<String>()
            val client = object : io.github.gamesbyian.chunks.rpc.TorrentClient by RemotePeerBansTest.BanClient() {
                override suspend fun freeSpaceFor(hash: String): Long? { asked += hash; return 7L }
            }
            fun ask(id: String, owner: Boolean = true) = kotlinx.coroutines.runBlocking { LocalSaveFolderFreeSpace.readerFor(remote,
                ProtocolMoveTarget(id, "Client", ownerCurrent = { owner }) { io.github.gamesbyian.chunks.rpc.ClientOperations(client) })() }
            assertEquals(SlowDownloadDiagnosis.FreeSpace.NotReported, ask("another"))
            assertEquals(SlowDownloadDiagnosis.FreeSpace.NotReported, ask(key.environment.value, owner = false))
            assertTrue(asked.isEmpty())
            assertEquals(SlowDownloadDiagnosis.FreeSpace.Bytes(7), ask(key.environment.value))
            assertEquals(listOf(key.infoHash), asked)
        } finally { root.deleteRecursively() }
    }

    @Test fun detailsShowsTheFreeSpaceReadingOnceTheCheckEnds() {
        val current = mutableStateOf(detail(1_000))
        var reads = 0
        rule.setContent { ChunksTheme { Surface {
            SlowDownloadDiagnosisSection(current.value) { reads++; SlowDownloadDiagnosis.FreeSpace.Bytes(10L * 1024 * 1024) }
        } } }
        rule.onNodeWithText("Diagnose").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Watching current reads: 1 so far, 0s watched.").fetchSemanticsNodes().isNotEmpty() }
        current.value = detail(8_000)
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Watching current reads: 2 so far, 7s watched.").fetchSemanticsNodes().isNotEmpty() }
        current.value = detail(16_000)
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Free space (inferred): The client reports 10.0 MiB free where this transfer saves", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Next: Free up space on the client's disk, or move this transfer to a folder with more room.", substring = true).assertExists()
        current.value = detail(30_000)
        rule.waitForIdle()
        assertEquals("one reading per check, not per read", 1, reads)
    }

    @Test fun aStaleReadCannotStartTheCheck() {
        rule.setContent { ChunksTheme { Surface {
            UnifiedTransferDetailPanel(detail(1_000, availability = EnvironmentAvailability.STALE), "Test client", onBack = {})
        } } }
        DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
        rule.onNodeWithText("Diagnose").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Needs a current read:", substring = true).assertExists()
    }
}
