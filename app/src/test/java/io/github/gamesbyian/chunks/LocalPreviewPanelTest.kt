package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F09.02 Details: only selected unfinished files of a running transfer are offered; a refusal is stated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class LocalPreviewPanelTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "ab".repeat(20)
    private val tag = ChunksSemantics.DETAILS_LOCAL_PREVIEW

    private class Port(val stopped: Boolean, val additional: List<LocalTransferFile> = emptyList()) : LocalDetailsPort {
        var prepares = 0
        override fun status(infoHash: String) = LocalTransferStatus(infoHash, "Fixture", LocalTransferState.DOWNLOADING,
            stopped, 100_000, 300, 30, 30, 0, 1, "/place", null)
        override fun files(infoHash: String) = listOf(
            LocalTransferFile(0, "show/ep1.mkv", 100, 40, true),
            LocalTransferFile(1, "show/ep2.mkv", 100, 0, false),
            LocalTransferFile(2, "show/done.mkv", 100, 100, true)) + additional
        override fun setFileWanted(infoHash: String, reviewed: LocalTransferFile, wanted: Boolean) = LocalCommandOutcome.REFUSED
        override fun setFilePriority(infoHash: String, reviewed: LocalTransferFile, priority: Int) = error("unused")
        override fun setFilesWantedBatch(infoHash: String, reviewed: List<LocalTransferFile>, wanted: Boolean) = error("unused")
        override fun focusEpisodesOnce(infoHash: String, plan: LocalEpisodeFocusPlanner.Plan) = error("unused")
        override fun removeKeepingDataIfMatching(infoHash: String, name: String, savePath: String, token: String) = false
        override fun removeWithDataIfMatching(infoHash: String, name: String, savePath: String, token: String) = error("unused")
        override fun preparePreview(context: android.content.Context, infoHash: String, file: LocalTransferFile):
            LocalPreviewAccess.Prepared? { prepares++; return null }
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun offersOnlySelectedUnfinishedFilesAndStatesARefusal() {
        val port = Port(stopped = false)
        var opened = 0
        rule.setContent { ChunksTheme { LocalPreviewPanel(hash, { port }, open = { _, _ -> opened++ }) } }
        rule.onNodeWithTag(tag).assertHeightIsAtLeast(48.dp).performClick()
        waitText("Skipped files are never fetched for a preview")
        assertEquals("only the selected unfinished file", 1, rule.onAllNodesWithTag("$tag.file").fetchSemanticsNodes().size)
        rule.onNodeWithText("Preview show/ep1.mkv (40% here)").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Preview is not available for this file now")
        assertEquals(1, port.prepares)
        assertEquals("nothing is opened without a grant", 0, opened)
    }

    @Test fun completionPercentRoundsDownWithoutFloatingPointError() {
        val file = LocalTransferFile(0, "movie.mkv", 100, 29, true)
        assertEquals(29, file.completionPercent)
        assertEquals(99, file.copy(sizeBytes = Long.MAX_VALUE, doneBytes = Long.MAX_VALUE - 1).completionPercent)
    }

    @Test fun retainsOnlyTheVisibleRosterAndReportsTheExactRemainder() {
        val extra = (3..26).map {
            LocalTransferFile(it, "show/part-$it.mkv", Long.MAX_VALUE, Long.MAX_VALUE - 1, true)
        }
        rule.setContent { ChunksTheme { LocalPreviewPanel(hash, { Port(stopped = false, additional = extra) }) } }

        rule.onNodeWithTag(tag).performClick()
        waitText("and 5 more")
        assertEquals(20, rule.onAllNodesWithTag("$tag.file").fetchSemanticsNodes().size)
        rule.onNodeWithText("Preview show/part-3.mkv (99% here)").assertExists()
    }

    @Test fun aStoppedTransferIsNotStartedForAPreview() {
        val port = Port(stopped = true)
        rule.setContent { ChunksTheme { LocalPreviewPanel(hash, { port }) } }
        rule.onNodeWithTag(tag).performClick()
        waitText("Chunks does not start it for a preview")
        assertEquals(0, rule.onAllNodesWithTag("$tag.file").fetchSemanticsNodes().size)
        assertEquals(0, port.prepares)
    }
}
