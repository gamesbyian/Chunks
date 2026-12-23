package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.LocalZipTransferExtraction.Inspection
import io.github.gamesbyian.chunks.LocalZipTransferExtraction.Outcome
import io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalZipPasswordPanelTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "c".repeat(40)
    private val file = LocalTransferFile(0, "Release/Pack.zip", 5000, 5000, true)
    private val review = LocalZipTransferExtraction.Review(hash, "token", "/storage/emulated/0/Download", null, listOf(file))
    private val calls = CopyOnWriteArrayList<String>()
    private val secrets = CopyOnWriteArrayList<CharArray>()

    private fun unused(): Nothing = error("Not part of ZIP review")
    private val port = object : LocalDetailsPort {
        override fun status(infoHash: String): LocalTransferStatus? = null
        override fun files(infoHash: String): List<LocalTransferFile>? = null
        override fun setFileWanted(infoHash: String, reviewed: LocalTransferFile, wanted: Boolean) = unused()
        override fun setFilePriority(infoHash: String, reviewed: LocalTransferFile, priority: Int) = unused()
        override fun setFilesWantedBatch(infoHash: String, reviewed: List<LocalTransferFile>, wanted: Boolean) = unused()
        override fun focusEpisodesOnce(infoHash: String, plan: LocalEpisodeFocusPlanner.Plan) = unused()
        override fun removeKeepingDataIfMatching(infoHash: String, name: String, savePath: String, token: String) = unused()
        override fun removeWithDataIfMatching(infoHash: String, name: String, savePath: String, token: String) = unused()
        override fun zipReview(infoHash: String) = review
        override fun inspectZip(context: android.content.Context, review: LocalZipTransferExtraction.Review,
            file: LocalTransferFile, password: CharArray?, authorized: () -> Boolean): Inspection {
            val typed = String(password!!).also { secrets += password }
            calls += "inspect:$typed"
            return when (typed) {
                "" -> Inspection.NeedsPassword(false)
                "right" -> Inspection.Verified(file, "0".repeat(64),
                    listOf(LocalZipTransferExtraction.Member("Notes.txt", 310, "1".repeat(64))), encrypted = true)
                else -> Inspection.NeedsPassword(true)
            }
        }
        override fun saveZipMembers(context: android.content.Context, review: LocalZipTransferExtraction.Review,
            verified: Inspection.Verified, chosen: Set<String>, password: CharArray?, authorized: () -> Boolean): Outcome {
            calls += "save:${String(password!!)}:$chosen"
            secrets += password
            return Outcome.Saved(1, 0, 0, 1)
        }
    }

    private fun settle(text: String) {
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun aProtectedZipAsksForItsPasswordAndNeverKeepsIt() {
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { LocalZipTransferPanel(hash, { port }, null) } }
        rule.onNodeWithText("Review ZIP archives…").performClick()
        settle("Review files inside this ZIP")
        assertTrue(rule.onAllNodesWithTag("chunks.local.zip.password").fetchSemanticsNodes().isEmpty())
        rule.onNodeWithText("Review files inside this ZIP").performScrollTo().performClick()
        settle("protected by a password")
        rule.onNodeWithTag("chunks.local.zip.password").performScrollTo().performTextInput("wrong")
        rule.onNodeWithText("Review files inside this ZIP").performScrollTo().performClick()
        settle("That password is wrong")
        rule.onNodeWithTag("chunks.local.zip.password").performScrollTo().performTextReplacement("right")
        rule.onNodeWithText("Review files inside this ZIP").performScrollTo().performClick()
        settle("checked against their sizes and integrity codes")
        rule.onNodeWithTag("chunks.local.zip.save-all").performScrollTo().performClick()
        settle("1 new file(s) saved and verified")
        assertEquals(listOf("inspect:", "inspect:wrong", "inspect:right", "save:right:[Notes.txt]"), calls)
        assertTrue(secrets.all { secret -> secret.all { it == '\u0000' } })

        // Closing the review forgets what was typed.
        rule.onNodeWithText("Hide ZIP archive review").performScrollTo().performClick()
        rule.onNodeWithText("Review ZIP archives…").performClick()
        settle("Review files inside this ZIP")
        rule.onNodeWithText("Review files inside this ZIP").performScrollTo().performClick()
        settle("protected by a password")
        assertEquals("inspect:", calls.last())
    }
}
