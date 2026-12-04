package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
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
@Config(sdk = [35], qualifiers = "w412dp-h1600dp-xxhdpi")
class LocalDetailsOperationsTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "ab".repeat(20)
    private val status = LocalTransferStatus(hash, "Show S01", LocalTransferState.SEEDING, true,
        1_000_000, 10, 10, 0, 0, 0, "/storage/Download/Chunks Downloads", null, nativeReviewToken = "gen-7")

    private class FakePort(var current: LocalTransferStatus?) : LocalDetailsPort {
        val calls = CopyOnWriteArrayList<String>()
        var dataReceipt = LocalDeleteDataReceipt(LocalDeleteDataDispatch.REFUSED, reason = "Folder changed")
        val fileList = listOf(LocalTransferFile(0, "Show S01/e01.mkv", 5, 5, true),
            LocalTransferFile(1, "Show S01/e02.mkv", 5, 0, true))
        override fun status(infoHash: String) = current
        override fun files(infoHash: String) = fileList
        var notes: Map<Int, io.github.gamesbyian.chunks.engine.LocalSharedPieces.Note>? = null
        override fun sharedPieces(infoHash: String) = notes
        var links: io.github.gamesbyian.chunks.engine.LocalPayloadLinks.Review? = null
        val linkReads = java.util.concurrent.atomic.AtomicInteger()
        override fun deleteDataLinks(infoHash: String) = links.also {
            linkReads.incrementAndGet(); check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
        }
        override fun setFileWanted(infoHash: String, index: Int, wanted: Boolean) =
            LocalCommandOutcome.VERIFIED.also { calls += "wanted:$index:$wanted" }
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
        ChunksTheme { LocalDetailsOperations(hash, current = current, stale = stale, engine = { port }) }
    }
    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodes(androidx.compose.ui.test.hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun removeKeepingDataUsesTheReviewedIdentityAndReportsReadback() {
        val port = FakePort(status)
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).assertHeightIsAtLeast(48.dp).performClick()
        waitText("Remove from this device: Show S01")
        rule.onNodeWithText("Infohash: $hash").assertExists()
        rule.onNodeWithText("Remove transfer, keep data").performClick()
        waitText("Removed from this device. Downloaded files were kept.")
        assertEquals(listOf("remove:$hash:Show S01:/storage/Download/Chunks Downloads:gen-7"), port.calls.toList())
        settleFence()
    }

    /** F03.20: the delete review says which files keep their bytes under another name, and unknown is never "unshared". */
    @Test fun removeWithDataReviewNamesHardLinkedFilesAndUnknownLinks() {
        val port = FakePort(status)
        port.links = io.github.gamesbyian.chunks.engine.LocalPayloadLinks.Review.Known(2, 2, 1, listOf("Show S01/e01.mkv"),
            listOf("Show S01 (cross-seed)"), 5, 2048)
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).performClick()
        waitText("Remove from this device: Show S01")
        waitText("1 of 2 files also have another name on this storage, including in \"Show S01 (cross-seed)\": Show S01/e01.mkv.")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA_LINKS).assertTextContains("so this frees about 5 B", substring = true)
        rule.onNodeWithText("Cancel").performClick()
        port.links = null
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).performClick()
        waitText("Remove from this device: Show S01")
        waitText("so the space this frees is unknown")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA_LINKS).assertExists()
        assertEquals(2, port.linkReads.get())
        assertEquals("reviewing never removes", emptyList<String>(), port.calls.toList())
    }

    @Test fun removeWithDataReportsARefusalAndNeverRetries() {
        val port = FakePort(status)
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE).performClick()
        waitText("Remove from this device: Show S01")
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_REMOVE_DATA).assertHeightIsAtLeast(48.dp).performClick()
        waitText("Deletion was not requested: Folder changed")
        assertEquals(listOf("removeData:gen-7"), port.calls.toList())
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

    @Test fun filesDisclosureShowsTheExactJobsFiles() {
        val port = FakePort(status)
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).assertHeightIsAtLeast(48.dp).performClick()
        waitText("e02.mkv")
        rule.onNodeWithText("Hide files & priorities").assertExists()
        assertTrue("reading files writes nothing", port.calls.isEmpty())
    }

    @Test fun theFileListExplainsPiecesSharedAcrossAFileBoundary() {
        val port = FakePort(status)
        port.notes = mapOf(0 to io.github.gamesbyian.chunks.engine.LocalSharedPieces.Note(1, emptyList(), 1, listOf(1)),
            1 to io.github.gamesbyian.chunks.engine.LocalSharedPieces.Note(1, emptyList(), 0, listOf(0)))
        show(port)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_LOCAL_FILES).performClick()
        waitText("Waiting only on 1 piece it shares with e02.mkv.")
        rule.onNodeWithTag("local-file-shared-0", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("local-file-shared-1", useUnmergedTree = true).assertDoesNotExist()
        assertTrue("explaining writes nothing", port.calls.isEmpty())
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
}
