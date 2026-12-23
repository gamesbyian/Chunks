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
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The rename panel over the real engine: names listed for review, one file left out, then Undo. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ResumeHostOsShadow::class])
class LocalFileRenamePanelTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val temp = TemporaryFolder()
    @Before fun native() = DesktopLibtorrent.ensureLoaded()

    private fun shown(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun text(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Test fun reviewedPlexNamesApplyToChosenFilesAndCanBeUndone() {
        val place = temp.newFolder("Films")
        val film = File(place, "Film").apply { mkdirs() }
        val names = listOf("One.Film.1999.1080p.mkv", "One.Film.1999.1080p.en.srt", "Two.Film.2001.1080p.mkv")
        names.forEachIndexed { index, name -> File(film, name).writeBytes(ByteArray(40_000 + index) { index.toByte() }) }
        val torrent = TorrentBuilder().path(film).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", enableDht = false, enableLsd = false,
            enablePortMapping = false, stateDirectory = temp.newFolder("state"), fileRenameRoots = { listOf(temp.root) }))
        engine.start()
        try {
            val hash = (engine.addStoppedChecked(torrent, place) as LocalAddResult.AddedStopped).status.infoHash
            engine.resume(hash)
            rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
            engine.pause(hash)
            rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) {
                LocalFileRename(hash, engine = { EngineLocalDetailsPort(engine) })
            } }
            rule.onNodeWithTag("local.fileRename.begin").performClick()
            rule.waitUntil(20_000) { shown("local.fileRename.plex") }
            rule.onNodeWithText("Review names for Plex (3)…").performScrollTo().performClick()
            val second = engine.files(hash)!!.single { it.path.endsWith(names[2]) }.index
            rule.onNodeWithTag("local.fileRename.change.$second").performScrollTo().performClick()
            rule.onNodeWithText("Rename 2 files").performClick()
            rule.waitUntil(60_000) { text("Renamed 2 files. Every piece") }
            assertEquals(setOf("One.Film.(1999).1080p.mkv", "One.Film.(1999).1080p.en.srt", names[2]), film.list()!!.toSet())

            // The next confirmed list observation releases the change latch, as the transfer list does.
            rule.runOnUiThread {
                val fence = LocalMutationFence.revision
                fence.acceptObservation(fence.snapshot(), engine.completeIdentityInventory())
            }
            rule.onNodeWithTag("local.fileRename.begin").performScrollTo().performClick()
            rule.waitUntil(20_000) { shown("local.fileRename.undo") }
            rule.onNodeWithTag("local.fileRename.undo").performScrollTo().performClick()
            rule.onNodeWithTag("local.fileRename.list.confirm").performClick()
            rule.waitUntil(60_000) { film.list()!!.toSet() == names.toSet() && text("Renamed 2 files. Every piece") }

            rule.runOnUiThread {
                val fence = LocalMutationFence.revision
                fence.acceptObservation(fence.snapshot(), engine.completeIdentityInventory())
            }
            rule.onNodeWithTag("local.folderRename.begin").performScrollTo().performClick()
            rule.waitUntil(20_000) { shown("local.folderRename.folder.0") }
            rule.onNodeWithTag("local.folderRename.folder.0").performScrollTo().performClick()
            rule.waitUntil(20_000) { shown("local.folderRename.name") }
            rule.onNodeWithTag("local.folderRename.name").performTextReplacement("Movies")
            rule.onNodeWithTag("local.folderRename.review").performScrollTo().performClick()
            rule.onNodeWithTag("local.folderRename.confirm").performClick()
            rule.waitUntil(60_000) { text("Folder renamed. Every piece") }
            assertEquals(names.toSet(), File(place, "Movies").list()!!.toSet())
            assertEquals(false, film.exists())
        } finally {
            val fence = LocalMutationFence.revision
            fence.acceptObservation(fence.snapshot(), emptyList<Any>())
            engine.close()
        }
    }
}
