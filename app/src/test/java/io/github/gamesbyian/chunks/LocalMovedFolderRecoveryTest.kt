package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalCommandResult
import io.github.gamesbyian.chunks.engine.LocalMovedFolderFinder
import io.github.gamesbyian.chunks.engine.LocalMovedFolderRebind
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalMovedFolderRecoveryTest {
    @get:Rule val rule = createComposeRule()
    private val calls = CopyOnWriteArrayList<String>()

    /** Production's observation pump reopens the shared fence with a fresh readback. */
    @Before fun freshLocalReadback() {
        val fence = LocalMutationFence.revision
        fence.acceptObservation(fence.snapshot(), emptyList<Any>())
    }
    private val hash = "a".repeat(40)
    private val folder = File("/storage/emulated/0/Download/Chunks Downloads/Archive")
    private val candidate = LocalMovedFolderFinder.Candidate(folder, 2, 2, 2,
        listOf(LocalMovedFolderFinder.Seen("Show/a.mkv", 10, 1)))

    private fun status(ppm: Int) = LocalTransferStatus(hash, "Show", LocalTransferState.FINISHED, true, ppm,
        10, 10, 0, 0, 0, folder.path, null)

    private fun show(rebind: LocalMovedFolderRebind) = rule.setContent {
        LocalMovedFolderRecovery(hash,
            find = { _, _ -> calls += "find"; LocalMovedFolderFinder.Result.Found(listOf(candidate), false) },
            rebind = { calls += "rebind:${it.saveFolder.path}"; rebind },
            recheck = { calls += "recheck"; LocalCommandResult(LocalCommandOutcome.VERIFIED, status(1_000_000)) },
            roots = { listOf(File("/roots")) })
    }

    private fun waitFor(tag: String) = rule.waitUntil(5_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    @Test fun findingIsReadOnlyAndOnlyTheConfirmedFolderIsUsedThenChecked() {
        show(LocalMovedFolderRebind.Rebound(folder, persisted = true, untouched = true))
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_FIND).performClick()
        waitFor(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE)
        rule.onNodeWithText("2 of 2 files found, 2 at full size", substring = true).assertExists()
        assertEquals("a scan changes nothing", listOf("find"), calls.toList())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE).performClick()
        rule.onNodeWithText("No file is moved, renamed or deleted", substring = true).assertExists()
        assertEquals("choosing a folder is not the approval", listOf("find"), calls.toList())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CONFIRM).performClick()
        waitFor(ChunksSemantics.DETAILS_MOVED_FOLDER_OUTCOME)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_OUTCOME)
            .assertTextContains("Now using ${folder.path}. Check finished: 100.0% verified", substring = true)
        assertEquals(listOf("find", "rebind:${folder.path}", "recheck"), calls.toList())
    }

    @Test fun cancellingAScanDiscardsItsLateCandidateAndAllowsAFreshScan() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val freshFolder = File(folder.parentFile, "Fresh")
        try {
            rule.setContent {
                LocalMovedFolderRecovery(hash,
                    find = { _, cancelled ->
                        if (calls.isEmpty()) {
                            calls += "first scan"
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                            calls += if (cancelled()) "cancel observed" else "still active"
                            LocalMovedFolderFinder.Result.Found(listOf(candidate), false)
                        } else {
                            calls += "fresh scan"
                            LocalMovedFolderFinder.Result.Found(listOf(candidate.copy(saveFolder = freshFolder)), false)
                        }
                    },
                    rebind = { calls += "rebind"; null },
                    recheck = { calls += "recheck"; null },
                    roots = { listOf(File("/roots")) })
            }
            rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_FIND).performClick()
            rule.waitUntil(5_000) { entered.count == 0L }
            rule.onNodeWithText("Cancel search").performClick()
            rule.onNodeWithText("Search stopped. Nothing was changed.").assertExists()
            rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_FIND).assertIsNotEnabled()
            release.countDown()
            rule.waitUntil(5_000) { rule.onAllNodesWithText("Find moved files (read-only)").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE).assertDoesNotExist()
            rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_FIND).performClick()
            waitFor(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE)
            rule.onNodeWithText("${freshFolder.path}: 2 of 2 files found, 2 at full size.").assertExists()
            assertEquals(listOf("first scan", "cancel observed", "fresh scan"), calls.toList())
        } finally {
            release.countDown()
        }
    }

    @Test fun aRefusedRebindIsReportedAndNothingIsChecked() {
        show(LocalMovedFolderRebind.Refused("The found files changed since the scan; scan again"))
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_FIND).performClick()
        waitFor(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CONFIRM).performClick()
        waitFor(ChunksSemantics.DETAILS_MOVED_FOLDER_OUTCOME)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_OUTCOME)
            .assertTextContains("The found files changed since the scan; scan again. Nothing was changed.")
        assertEquals(listOf("find", "rebind:${folder.path}"), calls.toList())
    }

    @Test fun anUncertainRebindIsNeverFollowedByACheckOrARetry() {
        show(LocalMovedFolderRebind.Uncertain("The new folder was not confirmed in time; nothing will be retried"))
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_FIND).performClick()
        waitFor(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CONFIRM).performClick()
        waitFor(ChunksSemantics.DETAILS_MOVED_FOLDER_OUTCOME)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_OUTCOME)
            .assertTextContains("Reopen Details to see which folder the transfer uses", substring = true)
        assertEquals(listOf("find", "rebind:${folder.path}"), calls.toList())
    }

    @Test fun anotherLocalChangeInProgressBlocksTheRebind() {
        show(LocalMovedFolderRebind.Rebound(folder, persisted = true, untouched = true))
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_FIND).performClick()
        waitFor(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE).performClick()
        val fence = LocalMutationFence.revision
        rule.runOnIdle { check(fence.beginMutation()) }
        try {
            rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CONFIRM).performClick()
            waitFor(ChunksSemantics.DETAILS_MOVED_FOLDER_OUTCOME)
            rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_OUTCOME)
                .assertTextContains("Another change to this device's transfers is in progress", substring = true)
            assertEquals(listOf("find"), calls.toList())
        } finally { clearLocalMutationFence() }
    }
}
