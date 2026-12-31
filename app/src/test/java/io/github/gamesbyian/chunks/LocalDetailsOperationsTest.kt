package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalTrackerEditReview
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalQueueDeletion
import io.github.gamesbyian.chunks.engine.LocalVerifiedDeletion
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalDeleteDataPreview
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReceipt
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Canonical Details for a Local Device job carries files & priorities and Remove,
 * reusing the guarded device-screen components. Writes take the shared local lock,
 * use the identity shown in the confirmation, read back once and never retry.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h5000dp-xhdpi")
class LocalDetailsOperationsTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "ab".repeat(20)
    private val status = LocalTransferStatus(hash, "Show S01", LocalTransferState.SEEDING, true,
        1_000_000, 10, 10, 0, 0, 0, "/storage/Download/Chunks Downloads", null, nativeReviewToken = "gen-7")

    internal class FakePort(var current: LocalTransferStatus?) : LocalDetailsPort {
        val calls = CopyOnWriteArrayList<String>()
        var grouped = false
        var dataPreview: LocalDeleteDataPreview = LocalDeleteDataPreview.Reviewed(2)
        var dataReceipt = LocalDeleteDataReceipt(LocalDeleteDataDispatch.REFUSED, reason = "Folder changed")
        val fileList = listOf(LocalTransferFile(0, "Show S01/e01.mkv", 5, 5, true),
            LocalTransferFile(1, "Show S01/e02.mkv", 5, 0, true))
        override fun exactV2Status(identity: TorrentIdentity) = current?.takeIf { it.verifiedV2Identity == identity }
        override fun reviewVerifiedDeletion(review: LocalTransferStatus): LocalVerifiedDeletion {
            check(review == current)
            calls += "check"
            val files = if (grouped) listOf(
                LocalQueueDeletion.Entry(review.savePath + "/a/episode.mkv", 4, "first"),
                LocalQueueDeletion.Entry(review.savePath + "/b/episode.mkv", 6, "second")
            ) else listOf(LocalQueueDeletion.Entry(review.savePath + "/episode.mkv", 10, "file-key"))
            return LocalVerifiedDeletion(requireNotNull(review.verifiedV2Identity), review.nativeReviewToken,
                LocalQueueDeletion.Scope(files, 10))
        }
        override fun removeFullIdentityWithData(review: LocalTransferStatus) =
            dataReceipt.also { check(review == current); calls += "removeFull:${review.verifiedV2Identity?.encode()}" }
        override fun removeVerifiedPayload(review: LocalTransferStatus, approval: LocalVerifiedDeletion): LocalDeleteDataReceipt {
            check(review == current && approval.identity == review.verifiedV2Identity &&
                approval.registration == review.nativeReviewToken && approval.scope.files.map { it.bytes } ==
                    (if (grouped) listOf(4L, 6L) else listOf(10L)))
            calls += "delete-verified"
            return dataReceipt
        }
        override fun status(infoHash: String) = current
        override fun files(infoHash: String) = fileList.map { file ->
            file.copy(registration = current?.let { row ->
                io.github.gamesbyian.chunks.engine.LocalFolderOwner(
                    row.verifiedV2Identity ?: TorrentIdentity(row.infoHash, null), row.nativeReviewToken, row.savePath)
            })
        }
        override fun fileCopyGeneration(infoHash: String) = current?.nativeReviewToken
        var notes: Map<Int, io.github.gamesbyian.chunks.engine.LocalSharedPieces.Note>? = null
        override fun sharedPieces(infoHash: String) = notes
        override fun setFileWanted(infoHash: String, reviewed: LocalTransferFile, wanted: Boolean) =
            LocalCommandOutcome.VERIFIED.also { calls += "wanted:${reviewed.index}:$wanted" }
        override fun setFilePriority(infoHash: String, reviewed: LocalTransferFile, priority: Int) =
            LocalFileBatchOutcome.VERIFIED.also { calls += "priority" }
        override fun setFilesWantedBatch(infoHash: String, reviewed: List<LocalTransferFile>, wanted: Boolean) =
            LocalFileBatchOutcome.VERIFIED.also { calls += "batch" }
        override fun focusEpisodesOnce(infoHash: String, plan: io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner.Plan) =
            LocalFileBatchOutcome.VERIFIED.also { calls += "focus" }
        override fun removeKeepingDataIfMatching(infoHash: String, name: String, savePath: String, token: String): Boolean {
            calls += "remove:$infoHash:$name:$savePath:$token"
            current = null
            return true
        }
        override fun removeWithDataIfMatching(infoHash: String, name: String, savePath: String, token: String) =
            dataReceipt.also { calls += "removeData:$token" }
        override fun previewDeleteWithData(review: LocalTransferStatus) = dataPreview
        var superSeed: Boolean? = false
        var superSeedOutcome = io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome.APPLIED
        override fun superSeeding(infoHash: String) = superSeed
        override fun setSuperSeeding(reviewed: LocalTransferStatus, on: Boolean) = superSeedOutcome.also {
            check(reviewed == current)
            val infoHash = reviewed.infoHash
            calls += "superSeed:$infoHash:$on"
            if (it == io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome.APPLIED) superSeed = on
        }
        var disc: io.github.gamesbyian.chunks.engine.LocalTransferDiscovery? =
            io.github.gamesbyian.chunks.engine.LocalTransferDiscovery(true, true, false, true)
        var discOutcome = io.github.gamesbyian.chunks.engine.LocalDiscoveryOutcome.APPLIED
        override fun discovery(infoHash: String) = disc
        override fun setDiscovery(infoHash: String, dht: Boolean, pex: Boolean, lsd: Boolean,
            expected: io.github.gamesbyian.chunks.engine.LocalTransferDiscovery) = discOutcome.also {
            check(expected == disc)
            calls += "discovery:$infoHash:$dht:$pex:$lsd"
            if (it == io.github.gamesbyian.chunks.engine.LocalDiscoveryOutcome.APPLIED) disc = disc?.copy(dhtAllowed = dht, pexAllowed = pex, lsdAllowed = lsd)
        }
        var trackers: List<io.github.gamesbyian.chunks.engine.LocalTrackerEntry>? = listOf(
            io.github.gamesbyian.chunks.engine.LocalTrackerEntry(0, "https", "tracker.example.org",
                io.github.gamesbyian.chunks.engine.LocalTrackerState.WORKING, 0, 5, 3, 7, token = "t0",
                schedule = io.github.gamesbyian.chunks.engine.LocalTrackerSchedule(300, 90)))
        var trackerOutcome = io.github.gamesbyian.chunks.engine.LocalTrackerRequestOutcome.REQUESTED
        var webSeeds: io.github.gamesbyian.chunks.engine.LocalWebSeedView? =
            io.github.gamesbyian.chunks.engine.LocalWebSeedView(listOf("https" to "cdn.example.org", "http" to "mirror.example.net"), 1, 1_048_576, 2048,
                tokens = listOf("w0", "w1"), connectionLimit = 2, editWitness = "roster")
        override fun webSeedView(infoHash: String) = webSeeds
        var sslRead: (() -> io.github.gamesbyian.chunks.engine.LocalSslStatus?)? = null
        override fun sslStatus(infoHash: String) = sslRead?.invoke()
        var counterReads = 0
        var counters: io.github.gamesbyian.chunks.engine.LocalTransferCounters? =
            io.github.gamesbyian.chunks.engine.LocalTransferCounters(3_145_728, 2_097_152, 2048, 0, 32_768, 0, 2_097_152, 1024)
        override fun transferCounters(infoHash: String) = counters.also { counterReads++ }
        override fun trackerEntries(infoHash: String) = trackers
        override fun requestReviewedTrackers(reviewed: LocalTransferStatus, tokens: List<String>, announce: Boolean,
                                             current: () -> Boolean) = trackerOutcome.also {
            check(this.current == reviewed && tokens == trackers.orEmpty().map { it.token } && current())
            calls += (if (announce) "announce:" else "scrape:") + reviewed.infoHash
        }
        var editOutcome = io.github.gamesbyian.chunks.engine.LocalTrackerEditOutcome.APPLIED
        override fun editReviewedTracker(review: LocalTrackerEditReview, value: String, remove: Boolean) = editOutcome.also {
            val row = requireNotNull(current)
            check(review.identity.v1 == row.infoHash && review.registration == row.nativeReviewToken &&
                review.place == row.savePath && review.tokens == trackers.orEmpty().map { it.token } && review.current())
            calls += (if (remove) "removeTracker:" else "addTracker:") + row.infoHash + ":" + value
        }
        override fun promoteTrackerTier(infoHash: String, witness: String, tier: Int) =
            editOutcome.also { calls += "promote:$infoHash:$witness:$tier" }
        var webSeedOutcome = io.github.gamesbyian.chunks.engine.LocalWebSeedEditOutcome.APPLIED
        override fun addWebSeed(infoHash: String, witness: String, url: String) = webSeedOutcome.also { calls += "addWebSeed:$infoHash:$witness:$url" }
        override fun replaceWebSeed(infoHash: String, witness: String, token: String, url: String) =
            webSeedOutcome.also { calls += "replace:$infoHash:$witness:$token:$url" }
        override fun removeWebSeed(infoHash: String, witness: String, token: String) = webSeedOutcome.also { calls += "removeWebSeed:$infoHash:$witness:$token" }
        var uploadFlag = false
        var uploadChosen = false
        var uploadOutcome = io.github.gamesbyian.chunks.engine.LocalUploadOnlyOutcome.APPLIED
        override fun uploadOnlyFlags(infoHash: String) = uploadFlag to uploadChosen
        override fun setUploadOnly(infoHash: String, on: Boolean) = uploadOutcome.also {
            calls += "uploadOnly:$infoHash:$on"
            when (it) {
                io.github.gamesbyian.chunks.engine.LocalUploadOnlyOutcome.APPLIED -> { uploadFlag = on; uploadChosen = on }
                io.github.gamesbyian.chunks.engine.LocalUploadOnlyOutcome.OFF_HELD -> uploadChosen = false
                else -> Unit
            }
        }
    }

    @Before fun freshLocalReadback() {
        LocalDetailsRuns.outcomes.clear()
        settleFence()
    }

    /** Wait for the in-flight change's own settle, then accept a fresh readback (no race with finally). */
    private fun settleFence() {
        val fence = LocalMutationFence.revision
        rule.waitUntil(5_000) {
            LocalDetailsRuns.running.isEmpty() && fence.acceptObservation(fence.snapshot(), emptyList<Any>())
        }
    }

    private fun show(port: FakePort, stale: Boolean = false, current: Boolean = true) = rule.setContent {
        ChunksTheme {
            // Match UnifiedTransferDetailPanel. Expanded sections must not consume
            // the height constraints of the actions that follow them.
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LocalDetailsOperations(hash, current = current, stale = stale, engine = { port })
            }
        }
    }
    private fun showWithRegistration(port: FakePort, stale: Boolean = false) {
        val reviewed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, requireNotNull(port.current))
        val owner = DetailCopyOwner(reviewed.key) { true }
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalDetailsOperations(hash, current = true, stale = stale, engine = { port },
                        reviewedRegistration = reviewed, copyOwner = owner)
                }
            }
        }
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodes(androidx.compose.ui.test.hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun exactStatisticsKeepLargeCountsAndMissingDurationsDistinctFromZero() {
        val report = exactTransferStatistics(io.github.gamesbyian.chunks.engine.LocalTransferCounters(
            101, 90, 108, 85, 5, 6, Long.MAX_VALUE, 1, 0, null, -1))
        assertTrue(report.contains("overhead 11 bytes"))
        assertTrue(report.contains("overhead 23 bytes"))
        assertTrue(report.contains("${Long.MAX_VALUE} bytes"))
        assertTrue(report.contains("0 seconds"))
        assertEquals(2, report.lines().count { it.contains("unavailable") })
    }

    @Test fun stopRetainsOnlyTheDonorHintThroughStaleReadbackOfTheSameDestination() {
        val live = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, status.copy(stopped = false))
        val stopped = live.copy(started = false)
        val donor = LocalStoppedSwarmReview.Job(
            io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, "cd".repeat(20)),
            "donor", "/other", "candidate", 10L)
        val row = androidx.compose.runtime.mutableStateOf<io.github.gamesbyian.chunks.model.UnifiedTransferObservation?>(live)
        lateinit var slot: androidx.compose.runtime.MutableState<LocalStoppedSwarmReview.Job?>
        rule.setContent { slot = rememberSwarmSource(row.value) }
        rule.runOnIdle {
            slot.value = donor
            row.value = stopped
        }
        for (changed in listOf(stopped.copy(localRegistration = "new"),
                stopped.copy(reportedSaveFolder = "/moved"), stopped.copy(key = donor.key), null)) {
            rule.runOnIdle {
                assertEquals(donor, slot.value)
                row.value = changed
            }
            rule.runOnIdle {
                assertEquals(null, slot.value)
                row.value = stopped
            }
            rule.runOnIdle { slot.value = donor }
        }
    }

    @Test fun v1ReplacementCannotSupplyAConfirmationOrStatisticsToThePreviousJob() {
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, status)
        val replacement = status.copy(nativeReviewToken = "next")
        val port = FakePort(status)
        assertEquals(null, port.readForDetails(hash, observed) {
            transferCounters(hash).also { port.current = replacement }
        })
        assertEquals(null, port.readForDetails(hash, observed) { transferCounters(hash) })
        assertEquals(1, port.counterReads)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalDetailsOperations(hash, current = true, stale = false, reviewedRegistration = observed,
                        engine = { port })
                }
            }
        }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).performScrollTo().performClick()
        waitText("current identity could not be read")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA).assertDoesNotExist()
        assertTrue(port.calls.isEmpty())
    }

    @Test fun sslCertificatePanelRefusesAReadingFromAReplacedRegistration() {
        val reviewed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, status)
        val port = FakePort(status)
        val read = java.util.concurrent.atomic.AtomicBoolean(false)
        port.sslRead = {
            port.current = status.copy(nativeReviewToken = "replacement")
            read.set(true)
            io.github.gamesbyian.chunks.engine.LocalSslStatus(
                io.github.gamesbyian.chunks.engine.SslTorrentFixture.ROOT, true, false, false, 0)
        }
        rule.setContent {
            ChunksTheme {
                LocalDetailsSslCertificate(reviewed, locked = false, engine = { port },
                    change = { error("No certificate action was reviewed") })
            }
        }
        rule.waitUntil(5_000) { read.get() }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_SSL_CERTIFICATE).assertDoesNotExist()
    }

    @Test fun sameV1WithDifferentHybridDigestCannotOpenTheRemovalConfirmation() {
        val identity = TorrentIdentity(hash, "cd".repeat(32))
        val row = status.copy(verifiedV2Identity = identity)
        val port = FakePort(row.copy(verifiedV2Identity = identity.copy(v2 = "de".repeat(32))))
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalDetailsOperations(hash, current = true, stale = false, reviewedRegistration = observed,
                        engine = { port })
                }
            }
        }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).performScrollTo().performClick()
        waitText("current identity could not be read")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA).assertDoesNotExist()
        assertTrue(port.calls.isEmpty())
    }

    @Test fun aLargeOrRunningPureV2TransferIsRemovedWithItsDataByItsWholeIdentity() {
        val identity = TorrentIdentity(null, "cd".repeat(32))
        val short = identity.legacyLocator()
        val row = status.copy(infoHash = short, verifiedV2Identity = identity, stopped = false,
            wantedBytes = 9L * 1024 * 1024 * 1024, doneBytes = 9L * 1024 * 1024 * 1024)
        val port = FakePort(row)
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalDetailsOperations(requireNotNull(identity.v2), current = true, stale = false, reviewedRegistration = observed, engine = { port })
                }
            }
        }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).performScrollTo().performClick()
        waitText("Reviewed 2 torrent file paths")
        rule.onNodeWithText("Check file for deletion").assertDoesNotExist()
        assertTrue("a review deletes nothing", port.calls.isEmpty())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA).performScrollTo().performClick()
        waitText("Deletion was not requested: Folder changed")
        assertEquals(listOf("removeFull:${identity.encode()}"), port.calls.toList())
    }

    @Test fun browserStatusRequiresTheSameRegistrationBeforeAndAfterReading() {
        val row = status.copy(verifiedV2Identity = TorrentIdentity(hash, "ab".repeat(32)))
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val port = FakePort(row)
        assertTrue(port.readBrowserSharing(hash, observed) != null)
        val switched = object : LocalDetailsPort by port {
            override fun browserSharing(infoHash: String): io.github.gamesbyian.chunks.engine.LocalBrowserShareStatus? {
                port.current = row.copy(nativeReviewToken = "replaced")
                return null
            }
        }
        assertEquals(null, switched.readBrowserSharing(hash, observed))
        port.current = row.copy(verifiedV2Identity = TorrentIdentity(hash, "cd".repeat(32)))
        assertEquals(null, port.readBrowserSharing(hash, observed))
        assertTrue(port.calls.isEmpty())
    }

    @Test fun hybridSourceListsRequireBothTopicsThroughoutReadback() {
        val row = status.copy(verifiedV2Identity = TorrentIdentity(hash, "ab".repeat(32)))
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val port = FakePort(row)
        assertEquals(port.trackers, port.verifiedTrackerList(observed))
        assertEquals(port.webSeeds, port.verifiedWebSeeds(observed))
        val switched = object : LocalDetailsPort by port {
            override fun trackerEntries(infoHash: String) = port.trackers.also {
                port.current = row.copy(verifiedV2Identity = TorrentIdentity(hash, "cd".repeat(32)))
            }
            override fun webSeedView(infoHash: String) = port.webSeeds.also {
                port.current = row.copy(nativeReviewToken = "next")
            }
        }
        assertEquals(null, switched.verifiedTrackerList(observed))
        port.current = row
        assertEquals(null, switched.verifiedWebSeeds(observed))
    }

    @Test fun pureV2PiecesReadOnlyTheExactRegistrationAndThePieceMap() {
        val row = status.copy(verifiedV2Identity = TorrentIdentity(null, hash + "cd".repeat(12)))
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val native = FakePort(row)
        val reads = CopyOnWriteArrayList<String>()
        val port = object : LocalDetailsPort by native {
            override fun exactV2Status(identity: TorrentIdentity): LocalTransferStatus? {
                reads += "registration"
                return native.exactV2Status(identity)
            }

            override fun verifiedPieceMap(reviewed: LocalTransferStatus): io.github.gamesbyian.chunks.engine.LocalVerifiedPieceMap? {
                assertEquals(row, reviewed)
                reads += "pieces"
                return null
            }
        }
        val nav = DetailsNav(androidx.compose.runtime.mutableStateOf(null))
        rule.setContent {
            ChunksTheme {
                androidx.compose.runtime.CompositionLocalProvider(LocalDetailsNav provides nav) {
                    Column {
                        LocalV2Pieces(observed) { port }
                        DetailsInlineSections(nav, "Local")
                    }
                }
            }
        }
        rule.waitForIdle()
        assertTrue(reads.isEmpty())

        rule.runOnIdle { nav.show(DetailsSection.PIECES) }
        waitText("Current verified-piece information is unavailable.")

        assertEquals(listOf("registration", "pieces"), reads.toList())
        assertEquals(0, native.counterReads)
    }

    @Test fun pureV2DiagnosticsRequireFullDigestGenerationAndPlaceThroughout() {
        val row = status.copy(verifiedV2Identity = TorrentIdentity(null, hash + "cd".repeat(12)))
        val port = FakePort(row)
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val sample = requireNotNull(port.readV2Diagnostics(observed))
        assertEquals(row, sample.row)
        assertEquals(5, sample.sections.size)
        assertEquals(1, port.counterReads)
        for (wrong in listOf(row.copy(nativeReviewToken = "replacement"), row.copy(savePath = "/changed"),
            row.copy(verifiedV2Identity = TorrentIdentity(null, hash + "ef".repeat(12))), row.copy(identityUnresolved = true))) {
            port.current = wrong
            assertEquals(null, port.readV2Diagnostics(observed))
        }
        assertEquals(1, port.counterReads)
        port.current = row
        val changedDuringRead = object : LocalDetailsPort by port {
            override fun transferCounters(infoHash: String) = port.transferCounters(infoHash).also {
                port.current = row.copy(nativeReviewToken = "next")
            }
        }
        assertEquals(null, changedDuringRead.readV2Diagnostics(observed))
    }

    @Test fun pureV2RemovalNeedsASeparateFileReviewAndNeverReplaysAnUncertainRequest() = pureRemoval(false)

    @Test fun pureV2RemovalShowsEveryPathAndSizeAndRequiresFreshApprovalAfterCancel() = pureRemoval(true)

    private fun pureRemoval(grouped: Boolean) {
        val full = hash + "cd".repeat(12)
        val row = status.copy(verifiedV2Identity = TorrentIdentity(null, full))
        val port = FakePort(row).apply { dataReceipt = LocalDeleteDataReceipt(LocalDeleteDataDispatch.UNCERTAIN) }
        port.grouped = grouped
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalDetailsOperations(full, current = true, stale = false, reviewedRegistration = observed,
                        engine = { port })
                }
            }
        }
        fun review() {
            rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).performScrollTo().performClick()
            waitText("Check file for deletion")
            rule.onNodeWithText("Infohash: $full").assertExists()
            rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA).assertDoesNotExist()
            rule.onNodeWithText("Check file for deletion").performScrollTo().performClick()
            if (grouped) {
                waitText("Permanently delete all 2 files (10 bytes)")
                rule.onNodeWithText("${row.savePath}/a/episode.mkv · 4 bytes").assertExists()
                rule.onNodeWithText("${row.savePath}/b/episode.mkv · 6 bytes").assertExists()
                rule.onNodeWithText("Remove transfer and permanently delete all listed files").assertExists()
            } else waitText("episode.mkv (10 bytes)")
        }
        review()
        rule.onNodeWithText("Cancel").performScrollTo().performClick()
        assertEquals(listOf("check"), port.calls.toList())
        review()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA).performScrollTo()
            .assertHeightIsAtLeast(48.dp).performClick()
        waitText("Deletion outcome is still uncertain")
        settleFence()
        rule.waitForIdle()
        assertEquals(listOf("check", "check", "delete-verified"), port.calls.toList())
    }

    @Test fun removeKeepingDataUsesTheReviewedIdentityAndReportsReadback() {
        val port = FakePort(status)
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).assertHeightIsAtLeast(48.dp).performClick()
        waitText("Remove from this device: Show S01")
        rule.onNodeWithText("Infohash: $hash").assertExists()
        rule.onNodeWithText("Remove transfer, keep data").performScrollTo().assertIsDisplayed().performClick()
        waitText("Removed from this device. Downloaded files were kept.")
        assertEquals(listOf("remove:$hash:Show S01:/storage/Download/Chunks Downloads:gen-7"), port.calls.toList())
        settleFence()
    }

    @Test fun removeWithDataReportsARefusalAndNeverRetries() {
        val port = FakePort(status)
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).performClick()
        waitText("Remove from this device: Show S01")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        waitText("Deletion was not requested: Folder changed")
        assertEquals(listOf("removeData:gen-7"), port.calls.toList())
        settleFence()
    }

    @Test fun sharedBackingStopsDeleteDataAtReviewAndLeavesKeepDataAvailable() {
        val port = FakePort(status).apply {
            dataPreview = LocalDeleteDataPreview.Blocked("A payload file has multiple hardlinks")
        }
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).performClick()
        waitText("A payload file has multiple hardlinks")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA).assertIsNotEnabled()
        assertTrue(port.calls.isEmpty())
        rule.onNodeWithText("Remove transfer, keep data").performScrollTo().assertIsDisplayed().performClick()
        waitText("Removed from this device. Downloaded files were kept.")
        assertEquals(listOf("remove:$hash:Show S01:/storage/Download/Chunks Downloads:gen-7"), port.calls.toList())
        settleFence()
    }

    private fun assertDataRemovalUnavailable(unverifiable: LocalTransferStatus) {
        val port = FakePort(unverifiable)
        rule.setContent { ChunksTheme { LocalDetailsOperations(unverifiable.infoHash, current = true,
            stale = false, engine = { port }) } }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).performClick()
        waitText("Remove from this device: Show S01")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA).assertIsNotEnabled()
        rule.onNodeWithText("Remove transfer and data (unavailable)").assertExists()
        assertTrue("no write was sent", port.calls.isEmpty())
        settleFence()
    }

    /** Invariant control `local-delete-data-without-metadata`. */
    @Test fun removeWithDataIsUnavailableWhileTheFileMappingIsUnknown() =
        assertDataRemovalUnavailable(status.copy(metadataKnown = false))

    /** Invariant control `local-delete-data-v2-hash`. */
    @Test fun removeWithDataIsUnavailableForANonV1Identity() =
        assertDataRemovalUnavailable(status.copy(infoHash = "ab".repeat(32)))

    @Test fun aStaleListOrHeldLockWritesNothing() {
        val port = FakePort(status)
        show(port, stale = true)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).assertIsEnabled()
        assertTrue(port.calls.isEmpty())
    }

    @Test fun anotherLocalChangeInFlightRefusesTheWrite() {
        val port = FakePort(status)
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).performClick()
        waitText("Remove from this device: Show S01")
        val fence = LocalMutationFence.revision
        assertTrue(fence.beginMutation())
        try {
            // The observed lock disables the confirmation itself.
            rule.waitUntil(5_000) { runCatching {
                rule.onNodeWithText("Remove transfer, keep data").assertIsNotEnabled() }.isSuccess }
            // A run that races the lock is refused without invoking any engine call.
            var invoked = false
            assertTrue(!LocalDetailsRuns.run(hash) { invoked = true; "x" })
            assertEquals(LocalDetailsRuns.LOCKED, LocalDetailsRuns.outcomes[hash])
            assertTrue(!invoked)
            assertTrue("nothing written while another change holds the lock", port.calls.isEmpty())
        } finally {
            fence.settledMutation()
            settleFence()
        }
    }

    @Test fun detailsCannotEditFilesReadFromAReplacementRegistration() {
        val port = FakePort(status.copy(nativeReviewToken = "replacement"))
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, status)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalDetailsOperations(hash, current = true, stale = false, reviewedRegistration = observed,
                        engine = { port })
                }
            }
        }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).performScrollTo().performClick()
        waitText("Refresh Details to review them again")
        rule.onNodeWithTag("local-file-toggle-1").assertDoesNotExist()
        assertTrue(port.calls.isEmpty())
    }

    @Test fun filesDisclosureShowsTheExactJobsFiles() {
        val port = FakePort(status)
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).assertHeightIsAtLeast(48.dp).performClick()
        waitText("e02.mkv")
        rule.onNodeWithText("Hide files & priorities").assertExists()
        assertTrue("reading files writes nothing", port.calls.isEmpty())
    }

    @Test fun fileSelectionCopiesExactPathAndRejectsTheReplacedNativeGeneration() {
        val port = FakePort(status)
        val clipboard = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(ClipboardManager::class.java)
        rule.setContent {
            ChunksTheme {
                LocalDetailsOperations(hash, current = true, stale = false,
                    copyOwner = DetailCopyOwner(hash) { true }, engine = { port })
            }
        }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).performClick()
        waitText("Select text")
        rule.onNodeWithText("Select page").performClick()
        rule.onNodeWithText("Confirm select page").assertExists()
        rule.onNodeWithText("Select text").performClick()
        rule.onNodeWithTag("local-file-toggle-1").assertDoesNotExist()
        rule.onNodeWithText("Confirm select page").assertDoesNotExist()
        val copy = rule.onNodeWithTag("local-file-copy-1")
        copy.assertHeightIsAtLeast(48.dp).performClick()
        rule.runOnIdle {
            assertEquals("Show S01/e02.mkv", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            clipboard.setPrimaryClip(ClipData.newPlainText("test", "unchanged"))
            port.current = status.copy(nativeReviewToken = "replacement")
        }
        copy.performClick()
        rule.runOnIdle {
            assertEquals("unchanged", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(port.calls.isEmpty())
        }
        rule.onNodeWithText("Done selecting text").performClick()
        rule.onNodeWithTag("local-file-toggle-1").assertExists()
        rule.onNodeWithText("Confirm select page").assertDoesNotExist()
    }

    @Test fun theFileListExplainsPiecesSharedAcrossAFileBoundary() {
        val port = FakePort(status)
        val layout = io.github.gamesbyian.chunks.engine.LocalSharedPieces.Layout(4, 3,
            longArrayOf(0, 5), longArrayOf(5, 5), booleanArrayOf(false, false))
        port.notes = io.github.gamesbyian.chunks.engine.LocalSharedPieces.notes(layout, { true }, { it == 0 })
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).performClick()
        waitText("Waiting only on 1 piece it shares with e02.mkv.")
        rule.onNodeWithTag("local-file-shared-0", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("local-file-shared-1", useUnmergedTree = true).assertDoesNotExist()
        assertTrue("explaining writes nothing", port.calls.isEmpty())
    }

    @Test fun removedHybridKeepsItsOwnReceiptSeparateFromItsV1AndOtherHybrid() {
        val identity = TorrentIdentity(hash, "cd".repeat(32))
        val other = identity.copy(v2 = "de".repeat(32))
        val selected = androidx.compose.runtime.mutableStateOf(identity.encode())
        LocalDetailsRuns.outcomes[hash] = "Earlier v1 result"
        LocalDetailsRuns.outcomes[other.encode()] = "Other hybrid result"
        assertTrue(LocalDetailsRuns.run(hash, identity.encode()) { "Reviewed hybrid result" })
        settleFence()
        rule.setContent {
            ChunksTheme {
                LocalDetailsOperations(hash, current = false, stale = true, outcomeKey = selected.value,
                    engine = { null })
            }
        }
        waitText("Reviewed hybrid result")
        rule.onNodeWithText("Earlier v1 result").assertDoesNotExist()
        rule.onNodeWithText("Other hybrid result").assertDoesNotExist()
        rule.runOnIdle { selected.value = other.encode() }
        waitText("Other hybrid result")
        rule.runOnIdle { selected.value = hash }
        waitText("Earlier v1 result")
        assertEquals(null, LocalDetailsRuns.outcomes[identity.encode()])
    }

    @Test fun anOutcomeOutlivesItsJobLeavingTheList() {
        // After Remove the job is gone: Details is no longer CURRENT but must still say what happened.
        LocalDetailsRuns.outcomes[hash] = "Native deletion finished but at least one reviewed payload file remains."
        show(FakePort(null), current = false)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_OUTCOME).assertExists()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).assertDoesNotExist()
    }

    @Test fun controlsFollowTheSharedLockAsItIsTakenAndReleased() {
        show(FakePort(status))
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).assertIsEnabled()
        val fence = LocalMutationFence.revision
        assertTrue(fence.beginMutation())
        rule.waitUntil(5_000) { runCatching {
            rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).assertIsNotEnabled() }.isSuccess }
        fence.settledMutation()
        settleFence()
        rule.waitUntil(5_000) { runCatching {
            rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).assertIsEnabled() }.isSuccess }
    }

    @Test fun aCompleteJobOffersTheVerifiedLibraryCopy() {
        show(FakePort(status))
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Copy finished files").assertExists() }.isSuccess }
        rule.onNodeWithText("Copy single file to Downloads").assertExists()
        rule.onNodeWithText("Copy multiple files to Downloads").assertExists()
    }

    @Test fun anIncompleteJobGetsNoLibraryCopy() {
        show(FakePort(status.copy(progressPpm = 400_000)))
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).assertExists() }.isSuccess }
        rule.waitForIdle()
        rule.onNodeWithText("Copy finished files").assertDoesNotExist()
        rule.onNodeWithText("Copy single file to Downloads").assertDoesNotExist()
        rule.onNodeWithText("Copy multiple files to Downloads").assertDoesNotExist()
    }

    @Test fun trackerHealthIsStatedWithoutUrls() {
        show(FakePort(status.copy(stopped = false,
            trackers = io.github.gamesbyian.chunks.engine.LocalTrackerSummary(total = 3, working = 1, updating = 0, failing = 2))))
        rule.waitUntil(5_000) { runCatching {
            rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKERS).assertExists() }.isSuccess }
        rule.onNodeWithText("Trackers: 1 of 3 responding.").assertExists()
    }

    @Test fun superSeedingIsReadOnOpenTurnedOnForAVerifiedSeedAndReadBack() {
        val port = FakePort(status)
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING).assertHeightIsAtLeast(48.dp).performClick()
        waitText("Super-seeding is off for this transfer.")
        assertTrue("opening the panel writes nothing", port.calls.isEmpty())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING_TOGGLE).assertHeightIsAtLeast(48.dp)
            .assertIsEnabled().performClick()
        waitText("Super-seeding is on and saved.")
        waitText("Super-seeding is on for this transfer.")
        assertEquals(listOf("superSeed:$hash:true"), port.calls.toList())
        settleFence()
    }

    @Test fun remountingSeedingControlsKeepsTheirDisclosureAndReadsTheNativeFlagAgain() {
        val port = FakePort(status)
        val visible = androidx.compose.runtime.mutableStateOf(true)
        val disclosures = LocalSeedDisclosures()
        rule.setContent {
            ChunksTheme {
                androidx.compose.runtime.CompositionLocalProvider(LocalSeedDisclosureState provides disclosures) {
                    if (visible.value) Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalDetailsOperations(hash, current = true, stale = false, engine = { port })
                    }
                }
            }
        }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING).performClick()
        waitText("Super-seeding is off for this transfer.")
        rule.runOnIdle { visible.value = false }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING).assertDoesNotExist()
        rule.runOnIdle {
            port.superSeed = true
            visible.value = true
        }
        waitText("Super-seeding is on for this transfer.")
        assertTrue(port.calls.isEmpty())
    }

    @Test fun superSeedingCannotBeTurnedOnForAnIncompleteTransfer() {
        val port = FakePort(status.copy(state = LocalTransferState.DOWNLOADING, progressPpm = 500_000))
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING).performClick()
        waitText("available only while this transfer is a complete, verified seed")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING_TOGGLE).assertIsNotEnabled()
        assertTrue(port.calls.isEmpty())
    }

    @Test fun anUnsavedSuperSeedingChangeIsReportedAsUncertainDurability() {
        val port = FakePort(status).apply {
            superSeed = true
            superSeedOutcome = io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome.APPLIED_NOT_SAVED
        }
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING).performClick()
        waitText("Super-seeding is on for this transfer.")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING_TOGGLE).performClick()
        waitText("Super-seeding is off, but saving it could not be confirmed.")
        assertEquals(listOf("superSeed:$hash:false"), port.calls.toList())
        settleFence()
    }

    @Test fun uploadOnlyIsReadOnOpenTurnedOnAndShowsWhatStaysMissing() {
        val port = FakePort(status.copy(state = LocalTransferState.DOWNLOADING, stopped = false,
            progressPpm = 400_000, wantedBytes = 10, doneBytes = 4))
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY).assertHeightIsAtLeast(48.dp).performClick()
        waitText("Upload only is off.")
        assertTrue("opening the panel writes nothing", port.calls.isEmpty())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY_TOGGLE).assertHeightIsAtLeast(48.dp)
            .assertIsEnabled().performClick()
        waitText("Upload only is on and saved. No new pieces will be requested.")
        waitText("Upload only is on (your choice).")
        waitText("of wanted data is still missing. It will not download while upload only is on.")
        assertEquals(listOf("uploadOnly:$hash:true"), port.calls.toList())
        settleFence()
    }

    @Test fun turningUploadOnlyOffNamesTheEngineHoldItLeavesInPlace() {
        val port = FakePort(status).apply {
            uploadFlag = true; uploadChosen = true
            uploadOutcome = io.github.gamesbyian.chunks.engine.LocalUploadOnlyOutcome.OFF_HELD
        }
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY).performClick()
        waitText("Upload only is on (your choice).")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY_TOGGLE).performClick()
        waitText("Your upload-only choice is off. This transfer stays upload-only until Start checks its files again")
        waitText("That hold is not this choice, and turning this off does not clear it.")
        assertEquals(listOf("uploadOnly:$hash:false"), port.calls.toList())
        settleFence()
    }

    @Test fun uploadOnlyWaitsForMetadataAndAStaleListOffersNoChange() {
        val magnet = FakePort(status.copy(metadataKnown = false, state = LocalTransferState.DOWNLOADING_METADATA))
        show(magnet)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY).performClick()
        waitText("Upload only is available once the transfer's file information has arrived.")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY_TOGGLE).assertIsNotEnabled()
        assertTrue(magnet.calls.isEmpty())
    }

    @Test fun aStaleListOffersNoUploadOnlyChange() {
        val port = FakePort(status)
        show(port, stale = true)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY).performClick()
        waitText("Upload only is off.")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY_TOGGLE).assertIsNotEnabled()
        assertTrue(port.calls.isEmpty())
    }

    @Test fun peerExchangeCanBeStoppedForOneTransferAndIsReadBack() {
        val port = FakePort(status)
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY).assertHeightIsAtLeast(48.dp).performClick()
        waitText("DHT is allowed by this transfer and the running engine.")
        waitText("Peer exchange is allowed for this transfer.")
        assertTrue("opening the panel writes nothing", port.calls.isEmpty())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_PEX).assertHeightIsAtLeast(48.dp).performClick()
        waitText("Peer discovery for this transfer is changed and saved.")
        waitText("Peer exchange: stopped for this transfer.")
        assertEquals(listOf("discovery:$hash:true:false:true"), port.calls.toList())
        settleFence()
    }

    @Test fun stoppingLocalAnnouncementsPreservesDhtAndPexWhileTheSessionIsOff() {
        val port = FakePort(status).apply { disc = disc?.copy(engineLsd = false) }
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY).performClick()
        waitText("Local peer discovery is off for this device.")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_LSD).assertHeightIsAtLeast(48.dp).performClick()
        waitText("Local network announcements are blocked for this transfer.")
        assertEquals(listOf("discovery:$hash:true:true:false"), port.calls.toList())
        settleFence()
    }

    @Test fun fallbackDoesNotClaimAnObservedDhtAnnounce() {
        val port = FakePort(status).apply {
            disc = io.github.gamesbyian.chunks.engine.LocalTransferDiscovery(true, true, false, true, true)
        }
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY).performClick()
        waitText("DHT is allowed as fallback. A verified tracker suppresses DHT announces.")
        assertTrue(port.calls.isEmpty())
    }

    @Test fun engineWideDhtOffIsShownAsNotInUseRatherThanAllowed() {
        val port = FakePort(status).apply {
            disc = io.github.gamesbyian.chunks.engine.LocalTransferDiscovery(true, true, false, false)
        }
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY).performClick()
        waitText("DHT: allowed for this transfer, but DHT is off for this device, so it is not in use.")
        assertTrue(port.calls.isEmpty())
    }

    @Test fun aPrivateTorrentOffersNoDiscoveryAllowance() {
        val port = FakePort(status).apply {
            disc = io.github.gamesbyian.chunks.engine.LocalTransferDiscovery(false, false, true, true)
        }
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY).performClick()
        waitText("This is a private torrent: it uses only its trackers.")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_DHT).assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_PEX).assertIsNotEnabled()
        assertTrue(port.calls.isEmpty())
    }

    @Test fun aStaleListOffersNoSuperSeedingChange() {
        val port = FakePort(status)
        show(port, stale = true)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING).performClick()
        waitText("Super-seeding is off for this transfer.")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING_TOGGLE).assertIsNotEnabled()
        assertTrue(port.calls.isEmpty())
    }

    @Test fun trackersAreListedByHostAndAnnounceIsRequestedNotClaimed() {
        val port = FakePort(status.copy(stopped = false))
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST)
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        waitText("Tier 1: tracker.example.org (HTTPS), responding. Tracker reports 5 seeds, 3 downloading, 7 completed.")
        waitText("At refresh, the next announce was scheduled in about 300 s. Minimum wait remaining: 90 s.")
        assertTrue("opening the panel sends nothing", port.calls.isEmpty())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_ANNOUNCE)
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        waitText("Announce requested. Each tracker's own minimum wait still applies")
        assertEquals(listOf("announce:$hash"), port.calls.toList())
        settleFence()
    }

    @Test fun aRefusedTrackerRequestSaysNothingWasSent() {
        val port = FakePort(status).apply {
            trackerOutcome = io.github.gamesbyian.chunks.engine.LocalTrackerRequestOutcome.TOO_SOON
        }
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST)
            .performScrollTo().assertIsDisplayed().performClick()
        waitText("tracker.example.org (HTTPS)")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_SCRAPE)
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        waitText("Trackers were asked less than a minute ago. Nothing was sent")
        assertEquals(listOf("scrape:$hash"), port.calls.toList())
        settleFence()
    }

    @Test fun aTransferWithoutTrackersOffersNoTrackerRequest() {
        val port = FakePort(status).apply { trackers = emptyList() }
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST).performClick()
        waitText("This transfer has no trackers.")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_ANNOUNCE).assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_SCRAPE).assertIsNotEnabled()
        assertTrue(port.calls.isEmpty())
    }

    @Test fun aStaleListOffersNoTrackerRequest() {
        val port = FakePort(status)
        showWithRegistration(port, stale = true)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST).performClick()
        waitText("tracker.example.org (HTTPS)")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_ANNOUNCE).assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_SCRAPE).assertIsNotEnabled()
        assertTrue(port.calls.isEmpty())
    }

    @Test fun transferStatisticsAreReadOnlyOnRequestAndSeparateOverheadFromFileData() {
        val port = FakePort(status)
        showWithRegistration(port)
        rule.waitForIdle()
        assertEquals("nothing is read while collapsed", 0, port.counterReads)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_COUNTERS).assertHeightIsAtLeast(48.dp).performClick()
        waitText("received 3.0 MiB (2.0 MiB file data, 1.0 MiB protocol overhead)")
        waitText("Discarded after failing a piece check: 32.0 KiB.")
        assertEquals(1, port.counterReads)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_COUNTERS_REFRESH).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { port.counterReads == 2 }
        assertTrue("reading statistics changes nothing", port.calls.isEmpty())
    }

    @Test fun unreadableStatisticsSayWhy() {
        val port = FakePort(status).apply { counters = null }
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_COUNTERS).performClick()
        waitText("Statistics could not be read.")
    }

    @Test fun webSeedsAreListedByHostWithPlainHttpNamedAsUnencrypted() {
        val port = FakePort(status)
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS)
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        waitText("cdn.example.org (HTTPS).")
        waitText("mirror.example.net (HTTP, not encrypted")
        waitText("Running web seed limit · 2 per transfer")
        waitText("cannot use legacy BEP 17")
        waitText("1 web seed connection in use now: 1.0 MiB received over it, 2.0 KiB/s.")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_REFRESH)
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        assertTrue(port.calls.isEmpty())
    }

    @Test fun aTransferWithoutWebSeedsSaysSo() {
        val port = FakePort(status).apply { webSeeds = io.github.gamesbyian.chunks.engine.LocalWebSeedView(emptyList(), 0, 0, 0) }
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS).performClick()
        waitText("This transfer has no web seeds.")
    }

    @Test fun adjacentTierReviewShowsBothGroupsAndCanBeCancelled() {
        val port = FakePort(status).apply {
            val first = requireNotNull(trackers).single().copy(tierReview = "bound")
            trackers = listOf(first, first.copy(tier = 2, host = "two.example", token = "t2"),
                first.copy(tier = 2, host = "three.example", token = "t3"))
        }
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST)
            .performScrollTo().assertIsDisplayed().performClick()
        val promote = "Move tier 3 earlier…"
        waitText(promote)
        for (cancel in listOf(true, false)) {
            rule.onNodeWithText(promote).assertHeightIsAtLeast(48.dp).performClick()
            waitText("Tier 3 → 1 · two.example (HTTPS)")
            waitText("Tier 3 → 1 · three.example (HTTPS)")
            waitText("Tier 1 → 3 · tracker.example.org (HTTPS)")
            assertTrue(port.calls.isEmpty())
            rule.onNodeWithText(if (cancel) "Keep tracker tier order" else "Apply tracker tier order")
                .assertHeightIsAtLeast(48.dp).performClick()
        }
        waitText("The tracker list for this transfer is changed and saved.")
        assertEquals(listOf("promote:$hash:bound:2"), port.calls.toList())
        settleFence()
    }

    @Test fun removingATrackerNeedsAReviewedSecondStepAndNamesTheExactEntry() {
        val port = FakePort(status)
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST)
            .performScrollTo().assertIsDisplayed().performClick()
        waitText("tracker.example.org (HTTPS)")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_REMOVE)
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        waitText("Remove tracker.example.org (HTTPS) from this transfer?")
        assertTrue("the first step changes nothing", port.calls.isEmpty())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_REMOVE_CONFIRM)
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        waitText("The tracker list for this transfer is changed and saved.")
        assertEquals(listOf("removeTracker:$hash:t0"), port.calls.toList())
        settleFence()
    }

    @Test fun addingATrackerSendsTheTypedAddressAndAPrivateRefusalIsExplained() {
        val port = FakePort(status).apply {
            editOutcome = io.github.gamesbyian.chunks.engine.LocalTrackerEditOutcome.PRIVATE
        }
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST)
            .performScrollTo().assertIsDisplayed().performClick()
        // The list is read off the main thread; the Add controls exist only once it has arrived.
        waitText("tracker.example.org (HTTPS)")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_ADD)
            .performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_ADDRESS)
            .performScrollTo().assertIsDisplayed()
            .performTextInput("udp://backup.example:6969/announce")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_TRACKER_LIST_ADD)
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        waitText("A private torrent's trackers belong to its tracker site")
        assertEquals(listOf("addTracker:$hash:udp://backup.example:6969/announce"), port.calls.toList())
        settleFence()
    }

    @Test fun replacementCanCancelAndBindsOnlyTheConfirmedAddressAndRoster() {
        val port = FakePort(status).apply { webSeeds = webSeeds?.copy(replacementWitness = "list") }
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS).performClick()
        val replace = "Replace cdn.example.org (HTTPS)…"
        val newUrl = "https://new.example.org/file.bin"
        waitText(replace)
        for (cancel in listOf(true, false)) {
            rule.onNodeWithText(replace).assertHeightIsAtLeast(48.dp).performClick()
            rule.onNodeWithText("Review replacement").assertIsNotEnabled()
            rule.onNodeWithText("New HTTPS web seed").performTextInput(newUrl)
            rule.onNodeWithText("Review replacement").performClick()
            assertTrue(port.calls.isEmpty())
            rule.onNodeWithText(if (cancel) "Cancel replacement" else "Confirm replacement")
                .performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        }
        waitText("The web seeds for this transfer are changed and saved.")
        assertEquals(listOf("replace:$hash:list:w0:$newUrl"), port.calls.toList())
        settleFence()
    }

    @Test fun removingAWebSeedNeedsAReviewedSecondStepAndNamesTheExactSeed() {
        val port = FakePort(status)
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS)
            .performScrollTo().assertIsDisplayed().performClick()
        waitText("mirror.example.net (HTTP, not encrypted: the network can see what is downloaded from it).")
        rule.onAllNodesWithTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_REMOVE)[1]
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        waitText("Remove mirror.example.net (HTTP) from this transfer?")
        assertTrue("the first step changes nothing", port.calls.isEmpty())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_REMOVE_CONFIRM)
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        waitText("The web seeds for this transfer are changed and saved.")
        assertEquals(listOf("removeWebSeed:$hash:roster:w1"), port.calls.toList())
        settleFence()
    }

    @Test fun addingAWebSeedSendsTheTypedAddressAndACredentialRefusalIsExplained() {
        val port = FakePort(status).apply {
            webSeedOutcome = io.github.gamesbyian.chunks.engine.LocalWebSeedEditOutcome.CREDENTIALS
        }
        showWithRegistration(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS)
            .performScrollTo().assertIsDisplayed().performClick()
        waitText("cdn.example.org (HTTPS).")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_ADD)
            .performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_ADDRESS)
            .performScrollTo().assertIsDisplayed()
            .performTextInput("https://user:pw@mirror.example.org/file.bin")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_WEB_SEEDS_ADD)
            .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertTrue("review sends nothing", port.calls.isEmpty())
        rule.onNodeWithText("Confirm web seed").performScrollTo().assertIsDisplayed().performClick()
        waitText("That address contains a user name or password.")
        assertEquals(listOf("addWebSeed:$hash:roster:https://user:pw@mirror.example.org/file.bin"), port.calls.toList())
        settleFence()
    }
}
