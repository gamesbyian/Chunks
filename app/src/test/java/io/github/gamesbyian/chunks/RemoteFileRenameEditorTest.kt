package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRename
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The remote rename panel hands over only reviewed names, and offers nothing on a client that cannot rename safely. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemoteFileRenameEditorTest {
    @get:Rule val rule = createComposeRule()

    private val files = listOf("Films/One.Film.1999.1080p.mkv", "Films/One.Film.1999.1080p.en.srt", "Films/Two.Film.2001.1080p.mkv")
        .mapIndexed { index, path -> ClientFile(index, path, 100L - index, 100L - index, ClientFilePriority.NORMAL) }
    private val sent = mutableListOf<List<ClientRename>>()

    private fun client(problem: String?) = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TorrentClient::class.java)) { self, method, args ->
        when (method.name) {
            "getRenamesFiles" -> true
            "getRenamesInnerFolders" -> true
            "renameProblem" -> problem
            "equals" -> args[0] === self
            "hashCode" -> 1
            else -> error("unexpected ${method.name}")
        }
    } as TorrentClient

    private fun show(problem: String? = null, undo: List<ClientRename> = emptyList()) {
        val client = client(problem)
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) {
            RemoteFileRenameEditor(client, files, "Server", enabled = true, undo = undo) { sent += it }
        } }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_RENAME).performClick()
    }
    private fun waitFor(text: String) = rule.waitUntil(10_000) {
        rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun oneReviewedNameTakesItsSubtitleAlong() {
        show()
        waitFor("Folder: Films")
        rule.onNodeWithText(files[0].path).performScrollTo().performClick()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_RENAME_CONFIRM).performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_RENAME_NAME).performTextReplacement("../x.mkv")
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_RENAME_CONFIRM).assertIsNotEnabled()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_RENAME_NAME).performTextReplacement("First.mkv")
        waitFor("Also: One.Film.1999.1080p.en.srt → First.en.srt")
        assertTrue(sent.isEmpty())
        rule.onNodeWithText("Rename 2 files on Server").performScrollTo().performClick()
        assertEquals(listOf("Films/First.mkv", "Films/First.en.srt"), sent.single().map { it.to })
    }

    @Test fun plexNamesAreReviewedTogether() {
        show()
        waitFor("Review names for Plex (2)")
        rule.onNodeWithText("Review names for Plex (2)").performScrollTo().performClick()
        waitFor("Two.Film.2001.1080p.mkv → ")
        assertTrue(sent.isEmpty())
        val offered = RemoteFileRename.plexNames(files)
        val second = offered.single { it.choice.index == 2 }
        rule.onNodeWithText("Two.Film.2001.1080p.mkv → ${second.changes.single().name}").performScrollTo().performClick()
        val chosen = offered.filter { it.certain != (it == second) }.flatMap { it.changes }
        rule.onNodeWithText("on Server", substring = true).performScrollTo().performClick()
        assertEquals(chosen, sent.single())
    }

    @Test fun theLastConfirmedRenameCanBeTakenBackWhileItsNamesStillStand() {
        val before = files.map { it.copy(path = it.path.replace("Films/One.Film.1999.1080p", "Films/Other")) }
        val made = RemoteFileRename.changes(before, RemoteFileRename.Choice(0, before[0].path), "One.Film.1999.1080p.mkv")
        assertEquals(2, made.size)
        RemoteRenameUndo.confirmed("client", "job", made)
        assertTrue(RemoteRenameUndo.offer("other client", "job", files).isEmpty())
        assertTrue("already back", RemoteRenameUndo.offer("client", "job", before).isEmpty())
        val undo = RemoteRenameUndo.offer("client", "job", files)
        assertEquals(before.take(2).map { it.path }.toSet(), undo.map { it.to }.toSet())
        assertEquals(before, undo.fold(files) { now, change -> change.applied(now) })
        show(undo = undo)
        waitFor("Undo last rename (2)…")
        rule.onNodeWithText("Undo last rename (2)…").performScrollTo().performClick()
        assertTrue(sent.isEmpty())
        rule.onNodeWithText("Use the earlier names").performScrollTo().performClick()
        assertEquals(undo, sent.single())
    }

    @Test fun aClientThatCannotCheckTheNewNameSaysSo() {
        show("Renaming needs a newer version")
        waitFor("Renaming needs a newer version.")
        assertTrue(rule.onAllNodesWithText("Find a file or folder").fetchSemanticsNodes().isEmpty())
    }
}
