package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class LocalToClientFillControlTest {
    @get:Rule val rule = createComposeRule()

    private class Job(var row: ClientTorrent?) : TorrentClient by RemotePeerBansTest.BanClient(emptySet()) {
        override suspend fun torrent(hash: String) = row
    }

    @Test fun anUnfinishedJobExplainsWhatThisDeviceLacksAndAFinishedOneOffersNothing() {
        val hash = "cd".repeat(20)
        val job = Job(ClientTorrent(hash, "Fixture", runState = ClientRunState.DOWNLOADING, totalBytes = 100, completedBytes = 40,
            downloadBytesPerSecond = 0, uploadBytesPerSecond = 0, downloadDirectory = null))
        var complete by mutableStateOf(false)
        var current by mutableStateOf(true)
        var sources = 0
        rule.setContent { ChunksTheme { LocalToClientFillControl(hash, "Studio", "g", current, complete, { job }, { true },
            engine = { null }) { sources++; error("never read before this device has pieces") } } }
        fun waitText(text: String) = rule.waitUntil(5_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(FILL_TAG).performClick()
        waitText("This device does not have this torrent. Add it here first.")
        job.row = job.row!!.copy(completedBytes = 100)
        rule.onNodeWithTag(FILL_TAG).performClick()
        waitText("Studio already has everything it asked for.")
        job.row = null
        rule.onNodeWithTag(FILL_TAG).performClick()
        waitText("Studio no longer lists this transfer.")
        assertEquals(0, sources)
        assertEquals(0, rule.onAllNodesWithTag("$FILL_TAG.confirm").fetchSemanticsNodes().size)
        current = false
        rule.onNodeWithTag(FILL_TAG).assertIsNotEnabled()
        complete = true
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithTag(FILL_TAG).fetchSemanticsNodes().size)
    }
}
