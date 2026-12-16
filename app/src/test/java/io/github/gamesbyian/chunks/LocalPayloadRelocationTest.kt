package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalCommandResult
import io.github.gamesbyian.chunks.engine.LocalMovedFolderFinder
import io.github.gamesbyian.chunks.engine.LocalMovedFolderRebind
import io.github.gamesbyian.chunks.engine.LocalOriginalRemoval
import io.github.gamesbyian.chunks.engine.LocalPayloadCopy
import io.github.gamesbyian.chunks.engine.LocalRelocationCopy
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
class LocalPayloadRelocationTest {
    @get:Rule val rule = createComposeRule()
    private val calls = CopyOnWriteArrayList<String>()
    private val hash = "b".repeat(40)
    private val original = File("/storage/emulated/0/Download/Chunks Downloads")
    private val place = File("/storage/sdcard1/Android/media/io.github.gamesbyian.chunks/Chunks Downloads")
    private val made = LocalRelocationCopy(hash, original, place, emptyList(), emptyList(), 4L * 1024 * 1024,
        LocalMovedFolderFinder.Candidate(place, 2, 2, 2, emptyList()))
    private val copiedResult = LocalPayloadCopy.Result.Copied(place, emptyList(), emptyList(), made.bytes)

    @Before fun freshLocalReadback() {
        val fence = LocalMutationFence.revision
        fence.acceptObservation(fence.snapshot(), emptyList<Any>())
    }

    // Never leak a held fence into later tests in this process.
    @After fun releaseFence() {
        LocalMutationFence.revision.settledMutation()
        freshLocalReadback()
    }

    private fun status(ppm: Int) = LocalTransferStatus(hash, "Show", LocalTransferState.FINISHED, true, ppm,
        10, 10, 0, 0, 0, place.path, null)

    private fun show(
        copy: (File, () -> Boolean, (Long) -> Unit) -> Pair<LocalRelocationCopy?, LocalPayloadCopy.Result>? =
            { to, _, progress -> calls += "copy:${to.path}"; progress(made.bytes); made to copiedResult },
        checking: () -> Unit = {},
        removal: LocalOriginalRemoval = LocalOriginalRemoval.Removed(2, made.bytes, 0)
    ) = rule.setContent {
        LocalPayloadRelocation(hash,
            places = { listOf(place) },
            copy = copy,
            switch = { calls += "switch:${it.destination.path}"; LocalMovedFolderRebind.Rebound(place, persisted = true, untouched = true) },
            recheck = { checking(); calls += "recheck"; LocalCommandResult(LocalCommandOutcome.VERIFIED, status(1_000_000)) },
            removeOriginals = { calls += "remove"; removal })
    }

    private fun waitFor(tag: String) = rule.waitUntil(5_000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    @Test fun copyAndSwitchKeepsOriginalsAndRemovalNeedsItsOwnConfirmation() {
        val checking = CountDownLatch(1)
        val finish = CountDownLatch(1)
        show(checking = {
            checking.countDown()
            check(finish.await(10, TimeUnit.SECONDS))
        })
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CHOOSE).performClick()
        waitFor(ChunksSemantics.DETAILS_RELOCATE_PLACE)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_PLACE).performClick()
        rule.onNodeWithText("the original files stay where they are", substring = true).assertExists()
        assertEquals("choosing a place is not the approval", emptyList<String>(), calls.toList())

        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CONFIRM).performClick()
        try {
            rule.waitUntil(5_000) { checking.count == 0L }
            rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_REMOVE).assertDoesNotExist()
            rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CANCEL).assertDoesNotExist()
            assertEquals(listOf("copy:${place.path}", "switch:${place.path}"), calls.toList())
        } finally {
            finish.countDown()
        }
        waitFor(ChunksSemantics.DETAILS_RELOCATE_REMOVE)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_OUTCOME)
            .assertTextContains("Copied 4.0 MiB and now using ${place.path}. Check finished: 100.0% verified", substring = true)
        assertEquals(listOf("copy:${place.path}", "switch:${place.path}", "recheck"), calls.toList())

        rule.onNodeWithText("This cannot be undone", substring = true).assertExists()
        // Details' observation pump reads the switched transfer back before the next change.
        freshLocalReadback()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_REMOVE).performClick()
        assertEquals("opening the confirmation removes nothing", 3, calls.size)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_REMOVE_CONFIRM).performClick()
        rule.waitUntil(5_000) { "remove" in calls }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(ChunksSemantics.DETAILS_RELOCATE_REMOVE).fetchSemanticsNodes().isEmpty() &&
            rule.onAllNodesWithTag(ChunksSemantics.DETAILS_RELOCATE_REMOVE_CONFIRM).fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_OUTCOME)
            .assertTextContains("Removed 2 original files (4.0 MiB). The transfer uses only the new copy.", substring = true)
    }

    @Test fun aRefusedCopyChangesNothingAndOffersNoRemoval() {
        show(copy = { _, _, _ -> calls += "copy"; null to LocalPayloadCopy.Result.Refused("\"Show\" is already in that folder") })
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CHOOSE).performClick()
        waitFor(ChunksSemantics.DETAILS_RELOCATE_PLACE)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_PLACE).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CONFIRM).performClick()
        waitFor(ChunksSemantics.DETAILS_RELOCATE_OUTCOME)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_OUTCOME)
            .assertTextContains("\"Show\" is already in that folder. Nothing was copied.", substring = true)
        assertEquals(listOf("copy"), calls.toList())
        assertTrue(rule.onAllNodesWithTag(ChunksSemantics.DETAILS_RELOCATE_REMOVE).fetchSemanticsNodes().isEmpty())
    }

    @Test fun stopCopyingEndsTheCopyAndReportsWhatWasLeft() {
        val entered = CountDownLatch(1)
        show(copy = { _, cancelled, _ ->
            entered.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!cancelled() && System.nanoTime() < deadline) Thread.sleep(10)
            calls += "stopped:${cancelled()}"
            null to LocalPayloadCopy.Result.Stopped("Copy stopped", cleaned = true)
        })
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CHOOSE).performClick()
        waitFor(ChunksSemantics.DETAILS_RELOCATE_PLACE)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_PLACE).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CONFIRM).performClick()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        waitFor(ChunksSemantics.DETAILS_RELOCATE_CANCEL)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CANCEL).performClick()
        waitFor(ChunksSemantics.DETAILS_RELOCATE_OUTCOME)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_OUTCOME)
            .assertTextContains("Copy stopped. The partial copy was removed. The original files were not changed.", substring = true)
        assertEquals(listOf("stopped:true"), calls.toList())
    }

    @Test fun lateStopAfterCopyBeforeSwitchLeavesCompletedCopyForReview() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        show(copy = { _, _, _ ->
            entered.countDown()
            check(finish.await(10, TimeUnit.SECONDS))
            made to copiedResult
        })
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CHOOSE).performClick()
        waitFor(ChunksSemantics.DETAILS_RELOCATE_PLACE)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_PLACE).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CONFIRM).performClick()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            waitFor(ChunksSemantics.DETAILS_RELOCATE_CANCEL)
            rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CANCEL).performClick()
        } finally { finish.countDown() }
        waitFor(ChunksSemantics.DETAILS_RELOCATE_OUTCOME)
        rule.onNodeWithText("Stopped before switching", substring = true).assertExists()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_REMOVE).assertDoesNotExist()
        assertTrue(calls.isEmpty())
    }

    @Test fun anotherLocalChangeInProgressKeepsTheTransferOnItsOriginals() {
        show()
        assertTrue(LocalMutationFence.revision.beginMutation())
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CHOOSE).performClick()
        waitFor(ChunksSemantics.DETAILS_RELOCATE_PLACE)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_PLACE).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CONFIRM).performClick()
        waitFor(ChunksSemantics.DETAILS_RELOCATE_OUTCOME)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_OUTCOME)
            .assertTextContains("The copy was not used.", substring = true)
        assertEquals(listOf("copy:${place.path}"), calls.toList())
    }
}
