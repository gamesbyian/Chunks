package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientScheduleEditor
import io.github.gamesbyian.chunks.rpc.NativeSchedule
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Speed schedule: the window is shown read-only, and turning it on is reviewed with its effect. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class NativeScheduleEditTest {
    @get:Rule val rule = createComposeRule()

    private class Daemon(var value: NativeSchedule?) : TorrentClient {
        override val kind = TorrentClientKind.TRANSMISSION
        val writes = mutableListOf<Boolean>()
        override suspend fun nativeSchedule() = value
        override suspend fun setNativeScheduleEnabled(reviewed: NativeSchedule, on: Boolean) {
            writes += on
            value = value?.copy(enabled = on)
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

    @Test fun turningTheScheduleOnIsReviewedWithItsWindowAndSentOnce() {
        val daemon = Daemon(NativeSchedule(false, 540, 1020, NativeSchedule.Days.Weekdays))
        rule.setContent {
            ChunksTheme { NativeScheduleSettings("Studio", "Transmission", ClientScheduleEditor(daemon, 2, 0)) { daemon.nativeSchedule() } }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Speed schedule · off")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Alternative limits from 09:00 to 17:00 on weekdays (read-only here, in the client's time zone)").assertExists()
        rule.onNodeWithText("Turn speed schedule on").performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Turn the speed schedule on for Studio? The client will switch every transfer to its " +
            "alternative limits from 09:00 to 17:00 on weekdays, and back to its normal limits outside it.").assertExists()
        rule.onNodeWithText("Apply change").performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Speed schedule · on")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(true), daemon.writes)
    }

    @Test fun aClientWithoutAScheduleShowsNothing() {
        val daemon = Daemon(null)
        rule.setContent {
            ChunksTheme { NativeScheduleSettings("Studio", "Deluge", ClientScheduleEditor(daemon, 2, 0)) { daemon.nativeSchedule() } }
        }
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodes(hasText("Deluge · Speed schedule")).fetchSemanticsNodes().size)
    }
}
