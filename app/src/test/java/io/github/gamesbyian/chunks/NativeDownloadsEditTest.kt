package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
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
        val folders = mutableListOf<String>()
        override suspend fun setNativeDefaultDirectory(reviewed: NativeDownloads, directory: String) {
            folders += directory
            value = value.copy(defaultDirectory = directory)
        }
        val seconds = mutableListOf<NativeDownloads.Directory>()
        override suspend fun setNativeSecondDirectory(reviewed: NativeDownloads, target: NativeDownloads.Directory) {
            seconds += target
            value = value.copy(incompleteDirectory = target)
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

    @Test fun importedSwitchUsesOneConfirmationAndLeavesTheFoldersAndOtherSwitchAlone() {
        val daemon = Daemon(initial)
        val editor = ClientDownloadsEditor(daemon, 2, 0)
        rule.setContent {
            ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                NativeDownloadsSettings("Studio", "Deluge", editor) { daemon.nativeDownloads() }
            } }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Transfer download defaults")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Transfer download defaults").performScrollTo().performClick()
        rule.onNodeWithText("Saved native settings text").performScrollTo().performTextInput(PortableNativeSettings.export(
            PortableNativeSettings.Client.DELUGE_DOWNLOADS, mapOf("add_paused" to 1L, "preallocate" to 1L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved disk space reservation: On").performScrollTo().performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Apply change").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Reserve disk space for whole transfers · on")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(DownloadsField.PREALLOCATE to true), daemon.writes)
        assertEquals(initial.copy(preallocate = true), daemon.value)
    }

    @Test fun renewedTransmissionSessionCannotResubmitDownloadDefaults(): Unit = kotlinx.coroutines.runBlocking {
        for (status in listOf(401, 409)) {
            var attempts = 0
            val client = io.github.gamesbyian.chunks.rpc.TransmissionClient(
                io.github.gamesbyian.chunks.rpc.RemoteCredentials("http://127.0.0.1/transmission/rpc", "fixture", "test")) {
                attempts++
                io.github.gamesbyian.chunks.rpc.TransmissionReadOnlyRpc.Response(status,
                    mapOf("X-Transmission-Session-Id" to listOf("renewed"), "WWW-Authenticate" to listOf("Basic realm=\"fixture\"")), "")
            }
            try {
                client.setNativeDownloads(initial, DownloadsField.ADD_PAUSED, true)
                error("Unexpected write")
            } catch (_: io.github.gamesbyian.chunks.rpc.ClientRefusedException) {
                assertEquals(1, attempts)
            }
        }
    }

    @Test fun qbitReviewDisclosesExistingFileRenamesBeforeApply() {
        val daemon = Daemon(initial.copy(partialSuffix = true))
        val editor = ClientDownloadsEditor(daemon, 2, 0)
        rule.setContent { ChunksTheme { NativeDownloadsSettings("Studio", "qBittorrent", editor) { daemon.nativeDownloads() } } }
        val change = "Change unfinished-file suffix"
        rule.waitUntil(10_000) { rule.onAllNodes(hasText(change)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(change).performClick()
        rule.onNodeWithText("immediately rename existing incomplete files across this client by removing .!qB",
            substring = true).assertExists()
        rule.onNodeWithText("Cancel").performClick()
        assertTrue(daemon.writes.isEmpty())
    }

    @Test fun foldersAreReadOnlyAndOneSwitchChangesAfterApply() {
        val daemon = Daemon(initial)
        render(daemon)
        rule.onNodeWithText("Default folder · /srv/downloads").assertExists()
        rule.onNodeWithText("Second folder · /srv/done, not in use").assertExists()
        assertEquals(0, rule.onAllNodes(hasText("Change unfinished-file suffix")).fetchSemanticsNodes().size)
        rule.onNodeWithText("Change disk space reservation").performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Apply change").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Reserve disk space for whole transfers · on")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(DownloadsField.PREALLOCATE to true), daemon.writes)
    }

    @Test fun theDefaultFolderChangesOnlyAfterItsOwnReview() {
        val daemon = Daemon(initial)
        rule.setContent {
            ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                NativeDownloadsSettings("Studio", "Deluge", ClientDownloadsEditor(daemon, 2, 0),
                    folderEditor = io.github.gamesbyian.chunks.rpc.ClientDefaultFolderEditor(daemon, 2, 0)) {
                    daemon.nativeDownloads()
                }
            } }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Change default folder")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Change default folder").performScrollTo().performClick()
        rule.onNodeWithText("Default folder on Studio").performTextClearance()
        rule.onNodeWithText("Default folder on Studio").performTextInput("/srv/new")
        rule.onNodeWithText("Review folder").performScrollTo().performClick()
        assertTrue(daemon.folders.isEmpty())
        rule.onNodeWithText("Apply folder").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Default folder · /srv/new")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf("/srv/new"), daemon.folders)
        assertEquals(initial.copy(defaultDirectory = "/srv/new"), daemon.value)
    }

    @Test fun theSecondFolderAndItsSwitchChangeTogetherAfterReview() {
        val daemon = Daemon(initial)
        rule.setContent {
            ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                NativeDownloadsSettings("Studio", "Deluge", ClientDownloadsEditor(daemon, 2, 0),
                    folderEditor = io.github.gamesbyian.chunks.rpc.ClientDefaultFolderEditor(daemon, 2, 0)) {
                    daemon.nativeDownloads()
                }
            } }
        }
        val open = "Change completed-files folder"
        rule.waitUntil(10_000) { rule.onAllNodes(hasText(open)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(open).performScrollTo().performClick()
        rule.onNodeWithText("Use this folder: off").performScrollTo().performClick()
        rule.onNodeWithText("Review second folder").performScrollTo().performClick()
        assertTrue(daemon.seconds.isEmpty())
        rule.onNodeWithText("Apply second folder").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Second folder · /srv/done, in use")).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(NativeDownloads.Directory(true, "/srv/done")), daemon.seconds)
    }

    @Test fun aListedFolderFillsTheDraftWithoutWritingIt() {
        val daemon = Daemon(initial)
        rule.setContent {
            ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                NativeDownloadsSettings("Studio", "Deluge", ClientDownloadsEditor(daemon, 2, 0),
                    folderEditor = io.github.gamesbyian.chunks.rpc.ClientDefaultFolderEditor(daemon, 2, 0),
                    folderBrowser = ClientFolderBrowser({ true }, { path -> listOf(path.trimEnd('/') + "/films") })) {
                    daemon.nativeDownloads()
                }
            } }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Change default folder")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Change default folder").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Browse folders")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Browse folders").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Open films")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Open films").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Browsing /srv/downloads/films")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Use this folder").performScrollTo().performClick()
        rule.onNodeWithText("/srv/downloads/films").assertExists()
        assertTrue(daemon.folders.isEmpty())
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
