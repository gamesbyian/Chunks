package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientScheduleEditor
import io.github.gamesbyian.chunks.rpc.NativeSchedule
import io.github.gamesbyian.chunks.rpc.ScheduleField
import io.github.gamesbyian.chunks.rpc.ScheduleTarget
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Native speed schedule edits are reviewed on the selected client before one verified write. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class NativeScheduleEditTest {
    @get:Rule val rule = createComposeRule()

    private class Daemon(var value: NativeSchedule?) : TorrentClient {
        override val kind = TorrentClientKind.TRANSMISSION
        val writes = mutableListOf<Boolean>()
        override suspend fun nativeSchedule() = value
        override suspend fun setNativeSchedule(reviewed: NativeSchedule, field: ScheduleField, target: ScheduleTarget) {
            val on = (target as ScheduleTarget.Switch).on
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
        rule.onNodeWithText("Alternative limits from 09:00 to 17:00 on weekdays (in the client's time zone)").assertExists()
        rule.onNodeWithText("Turn speed schedule on").performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Turn the speed schedule on for Studio? The client will switch every transfer to its " +
            "alternative limits from 09:00 to 17:00 on weekdays, and back to its normal limits outside it.").assertExists()
        rule.onNodeWithText("Apply change").performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Speed schedule · on")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(true), daemon.writes)
    }

    @Test fun aStartTimeChangeIsReviewedInTheClientTimeZoneAndSentOnce() {
        val writes = mutableListOf<Pair<ScheduleField, ScheduleTarget>>()
        val daemon = object : TorrentClient by Daemon(null) {
            var value = NativeSchedule(true, 540, 1020, NativeSchedule.Days.EveryDay)
            override suspend fun nativeSchedule() = value
            override suspend fun setNativeSchedule(reviewed: NativeSchedule, field: ScheduleField, target: ScheduleTarget) {
                writes += field to target
                value = value.copy(fromMinute = (target as ScheduleTarget.Minute).minute)
            }
        }
        rule.setContent {
            ChunksTheme { NativeScheduleSettings("Studio", "qBittorrent", ClientScheduleEditor(daemon, 2, 0)) { daemon.nativeSchedule() } }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Speed schedule · on")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Change start time").performClick()
        rule.onNodeWithText("New start time (HH:MM, client time zone)").performTextInput("07:30")
        rule.onNodeWithText("Review time").performClick()
        rule.onNodeWithText("Set the schedule start on Studio to 07:30 (client time zone)? The schedule is on, so this " +
            "changes when every transfer switches limits.").assertExists()
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Apply change").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Alternative limits from 07:30 to 17:00 every day (in the client's time zone)"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(ScheduleField.START to ScheduleTarget.Minute(450)), writes)
    }

    @Test fun transmissionCustomDaysStartFromTheNativeValueAndRequireAnExplicitReview() {
        val writes = mutableListOf<Pair<ScheduleField, ScheduleTarget>>()
        val original = NativeSchedule(true, 540, 1020, NativeSchedule.Days.Specific(listOf(1)))
        val daemon = object : TorrentClient by Daemon(null) {
            var value = original
            override suspend fun nativeSchedule() = value
            override suspend fun setNativeSchedule(reviewed: NativeSchedule, field: ScheduleField, target: ScheduleTarget) {
                assertEquals(original, reviewed)
                writes += field to target
                value = reviewed.copy(days = (target as ScheduleTarget.Days).days)
            }
        }
        rule.setContent {
            ChunksTheme { NativeScheduleSettings("Studio", "Transmission", ClientScheduleEditor(daemon, 2, 0)) { daemon.nativeSchedule() } }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Change days")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Change days").performClick()
        rule.onNodeWithText("Monday").performClick()
        rule.onNodeWithText("Review days").assertIsNotEnabled()
        rule.onNodeWithText("Tuesday").performClick()
        rule.onNodeWithText("Thursday").performClick()
        rule.onNodeWithText("Review days").performClick()
        rule.onNodeWithText("Set the schedule days on Studio to Tue, Thu? The schedule is on, so this changes " +
            "when every transfer switches limits.").assertExists()
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Apply change").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("Alternative limits from 09:00 to 17:00 on Tue, Thu (in the client's time zone)"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(listOf(ScheduleField.DAYS to ScheduleTarget.Days(NativeSchedule.Days.Specific(listOf(2, 4)))), writes)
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
