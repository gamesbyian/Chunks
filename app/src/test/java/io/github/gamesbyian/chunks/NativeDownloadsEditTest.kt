package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientDownloadsEditor
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.DownloadsField
import io.github.gamesbyian.chunks.rpc.NativeDownloads
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Download defaults: folders read-only; one switch changes only after an explicit Apply. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class NativeDownloadsEditTest {
    @get:Rule val rule = createComposeRule()

    private class Daemon(var value: NativeDownloads) : TorrentClient {
        override val kind = TorrentClientKind.DELUGE
        val writes = mutableListOf<Pair<DownloadsField, Boolean>>()
        var changeBeforeNextRead: NativeDownloads? = null
        override suspend fun nativeDownloads(): NativeDownloads {
            changeBeforeNextRead?.let { value = it; changeBeforeNextRead = null }
            return value
        }
        override suspend fun setNativeDownloads(reviewed: NativeDownloads, field: DownloadsField, on: Boolean) {
            writes += field to on
            value = value.copy(preallocate = on)
        }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private val initial = NativeDownloads("/srv/downloads", NativeDownloads.Directory(false, "/srv/done"),
        addPaused = false, preallocate = false, partialSuffix = null)

    private fun render(daemon: Daemon) {
        rule.setContent {
            ChunksTheme { NativeDownloadsSettings("Studio", "Deluge", ClientDownloadsEditor(daemon, 2, 0)) { daemon.nativeDownloads() } }
        }
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Reserve disk space for whole transfers · off")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun foldersAreReadOnlyAndOneSwitchChangesAfterApply() {
        val daemon = Daemon(initial)
        render(daemon)
        rule.onNodeWithText("Default folder · /srv/downloads (read-only here)").assertExists()
        rule.onNodeWithText("Second folder · /srv/done, not in use (read-only here)").assertExists()
        assertEquals(0, rule.onAllNodes(hasText("Change unfinished-file suffix")).fetchSemanticsNodes().size)
        rule.onNodeWithText("Change disk space reservation").performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Apply change").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Reserve disk space for whole transfers · on")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(DownloadsField.PREALLOCATE to true), daemon.writes)
    }

    @Test fun aClientChangedSinceTheReviewIsNotWritten() {
        val daemon = Daemon(initial)
        render(daemon)
        rule.onNodeWithText("Change disk space reservation").performClick()
        daemon.changeBeforeNextRead = initial.copy(addPaused = true)
        rule.onNodeWithText("Apply change").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("No change sent: the client's download settings changed since you reviewed them. " +
                "Check the current values.")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(daemon.writes.isEmpty())
    }
}
