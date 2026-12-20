package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.engine.LocalBackingIdentity
import io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalArchiveSourceCleanupActionTest {
    @get:Rule val rule = createComposeRule()
    private val continueRecheck = java.util.concurrent.CountDownLatch(1)
    private val visible = androidx.compose.runtime.mutableStateOf(true)
    private val calls = CopyOnWriteArrayList<String>()
    private val hash = "c".repeat(40)
    private val files = listOf(
        LocalTransferFile(0, "Release/release.part1.rar", 4L * 1024 * 1024, 4L * 1024 * 1024, true),
        LocalTransferFile(1, "Release/release.part2.rar", 2L * 1024 * 1024, 2L * 1024 * 1024, true))
    private val candidate = RarVolumeCandidates.Candidate("Release", "release", RarVolumeCandidates.Form.MODERN,
        files.mapIndexed { i, f -> RarVolumeCandidates.Volume(f, i + 1, 1) }, false, 0, null)
    private val review = LocalArchiveInventory.Review(hash, "token", "/storage/emulated/0/Download/Chunks Downloads",
        1_000_000, true, listOf(candidate))
    private val eligible = LocalArchiveSourceCleanup.Check.Eligible(LocalArchiveSourceCleanup.Origin.Rar(review, candidate), files.map {
        LocalArchiveSourceCleanup.Volume(it.index, it.path, "0".repeat(64),
            LocalExclusiveRename.Identity(LocalBackingIdentity(1, it.index + 10L, it.sizeBytes), 5))
    }, "f".repeat(32), "Show.S01E01.mkv", 5L * 1024 * 1024)

    @Before fun freshLocalReadback() {
        val fence = LocalMutationFence.revision
        fence.acceptObservation(fence.snapshot(), emptyList<Any>())
    }
    @After fun releaseFence() {
        LocalMutationFence.revision.settledMutation()
        freshLocalReadback()
    }

    private fun show(check: LocalArchiveSourceCleanup.Check, removal: LocalArchiveSourceCleanup.Removal =
        LocalArchiveSourceCleanup.Removal.Removed(2, 6L * 1024 * 1024), blockRecheck: Boolean = false) {
        val port = object : LocalDetailsPort {
            override fun status(infoHash: String): LocalTransferStatus? = null
            override fun files(infoHash: String): List<LocalTransferFile>? = null
            override fun setFileWanted(infoHash: String, reviewed: LocalTransferFile, wanted: Boolean) = unused()
            override fun setFilePriority(infoHash: String, reviewed: LocalTransferFile, priority: Int) = unused()
            override fun setFilesWantedBatch(infoHash: String, reviewed: List<LocalTransferFile>, wanted: Boolean) = unused()
            override fun focusEpisodesOnce(infoHash: String, plan: LocalEpisodeFocusPlanner.Plan) = unused()
            override fun removeKeepingDataIfMatching(infoHash: String, name: String, savePath: String, token: String) = unused()
            override fun removeWithDataIfMatching(infoHash: String, name: String, savePath: String, token: String) = unused()
            override fun checkArchiveCleanup(context: android.content.Context, review: LocalArchiveInventory.Review,
                candidate: RarVolumeCandidates.Candidate, cancelled: () -> Boolean) = check.also { calls += "check" }
            override fun removeArchiveVolumes(context: android.content.Context,
                eligible: LocalArchiveSourceCleanup.Check.Eligible, cancelled: () -> Boolean): LocalArchiveSourceCleanup.Removal {
                if (blockRecheck) {
                    calls += "recheck"
                    check(continueRecheck.await(15, java.util.concurrent.TimeUnit.SECONDS))
                    if (cancelled()) {
                        calls += "cancel"
                        return LocalArchiveSourceCleanup.Removal.Refused("Stopped")
                    }
                }
                return removal.also { calls += "remove:${eligible.volumes.size}" }
            }
        }
        rule.setContent { if (visible.value) LocalArchiveSourceCleanupAction(review, candidate) { port } }
    }

    private fun unused(): Nothing = throw AssertionError("This action must not reach any other operation")

    private fun waitFor(tag: String) = rule.waitUntil(5_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    @Test fun checkingOnlyReadsAndDeletionNeedsItsOwnConfirmation() {
        show(eligible)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_CHECK).performClick()
        waitFor(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_DELETE)
        rule.onNodeWithText("Show.S01E01.mkv (5.0 MiB) in Downloads/Chunks Exports: extracted from exactly these 2 volumes",
            substring = true).assertExists()
        rule.onNodeWithText("can no longer seed them", substring = true).assertExists()
        rule.onNodeWithText("Actual space freed may differ", substring = true).assertExists()
        files.forEach { file ->
            rule.onNodeWithText("${file.path} · ${file.sizeBytes} bytes", substring = true).assertExists()
        }
        assertEquals(listOf("check"), calls.toList())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_DELETE).performClick()
        assertEquals("opening the confirmation deletes nothing", listOf("check"), calls.toList())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_CONFIRM).performClick()
        waitFor(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_OUTCOME)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_OUTCOME)
            .assertTextContains("Deleted 2 archive volumes (6.0 MiB). The transfer skips them and stays stopped", substring = true)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_OUTCOME)
            .assertTextContains("whole archive source volume", substring = true)
        assertEquals(listOf("check", "remove:2"), calls.toList())
    }

    @Test fun closingTheReviewDuringTheSecondReadCancelsBeforeTheSkip() {
        show(eligible, blockRecheck = true)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_CHECK).performClick()
        waitFor(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_DELETE)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_DELETE).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_CONFIRM).performClick()
        try {
            rule.waitUntil(5_000) { "recheck" in calls }
            rule.runOnUiThread { visible.value = false }
            rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP).assertDoesNotExist()
        } finally {
            // Robolectric advances the simulated clock independently of the IO worker.
            // Only sample cancellation after the composition has actually been disposed.
            continueRecheck.countDown()
        }
        rule.waitUntil(5_000) { calls.size >= 3 }
        assertEquals(listOf("check", "recheck", "cancel"), calls.toList())
    }

    @Test fun removeReviewListsCompleteArchiveSetsOnlyWhenAsked() {
        val zipFile = LocalTransferFile(2, "Release/extras.zip", 4096, 4096, true)
        val zips = LocalZipTransferExtraction.Review(hash, "token", review.savePath, null,
            listOf(zipFile, LocalTransferFile(3, "Release/partial.zip", 4096, 100, true)))
        val port = object : LocalDetailsPort {
            override fun status(infoHash: String): LocalTransferStatus? = null
            override fun files(infoHash: String): List<LocalTransferFile>? = null
            override fun setFileWanted(infoHash: String, reviewed: LocalTransferFile, wanted: Boolean) = unused()
            override fun setFilePriority(infoHash: String, reviewed: LocalTransferFile, priority: Int) = unused()
            override fun setFilesWantedBatch(infoHash: String, reviewed: List<LocalTransferFile>, wanted: Boolean) = unused()
            override fun focusEpisodesOnce(infoHash: String, plan: LocalEpisodeFocusPlanner.Plan) = unused()
            override fun removeKeepingDataIfMatching(infoHash: String, name: String, savePath: String, token: String) = unused()
            override fun removeWithDataIfMatching(infoHash: String, name: String, savePath: String, token: String) = unused()
            override fun archiveReview(infoHash: String) = review.also { calls += "rar" }
            override fun zipReview(infoHash: String) = zips.also { calls += "zip" }
            override fun sevenZipReview(infoHash: String): LocalSevenZipInventory.Review? = null.also { calls += "7z" }
            override fun checkZipCleanup(context: android.content.Context, review: LocalZipTransferExtraction.Review,
                file: LocalTransferFile, cancelled: () -> Boolean) =
                LocalArchiveSourceCleanup.Check.NotEligible("Not every file was saved").also { calls += "check:${file.path}" }
        }
        rule.setContent { LocalRemoveArchiveCleanup(hash, false) { port } }
        assertTrue("nothing is read until asked", calls.isEmpty())
        rule.onNodeWithText("Find archives to delete after extraction").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP).fetchSemanticsNodes().size == 2 }
        rule.onNodeWithText("RAR · Release/release.part1.rar").assertExists()
        rule.onNodeWithText("ZIP · Release/extras.zip").assertExists()
        assertTrue(rule.onAllNodesWithText("ZIP · Release/partial.zip").fetchSemanticsNodes().isEmpty())
        assertEquals(listOf("rar", "zip", "7z"), calls.toList())
        rule.onAllNodesWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_CHECK)[1].performClick()
        waitFor(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_OUTCOME)
        assertEquals(listOf("rar", "zip", "7z", "check:Release/extras.zip"), calls.toList())
        assertTrue(rule.onAllNodesWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_DELETE).fetchSemanticsNodes().isEmpty())
    }

    @Test fun anUnverifiedExtractionOffersNoDeletion() {
        show(LocalArchiveSourceCleanup.Check.NotEligible(
            "No verified extraction of exactly these volumes was found in Downloads/Chunks Exports"))
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_CHECK).performClick()
        waitFor(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_OUTCOME)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_OUTCOME)
            .assertTextContains("No verified extraction of exactly these volumes was found", substring = true)
        assertTrue(rule.onAllNodesWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_DELETE).fetchSemanticsNodes().isEmpty())
        assertEquals(listOf("check"), calls.toList())
    }

    @Test fun anotherLocalChangeInProgressDeletesNothing() {
        show(eligible)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_CHECK).performClick()
        waitFor(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_DELETE)
        assertTrue(LocalMutationFence.revision.beginMutation())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_DELETE).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_CONFIRM).performClick()
        waitFor(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_OUTCOME)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_ARCHIVE_CLEANUP_OUTCOME)
            .assertTextContains("Nothing was deleted.", substring = true)
        assertEquals(listOf("check"), calls.toList())
    }
}
