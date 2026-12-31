package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.TransmissionReadOnlyRpc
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

    @Test fun renewedSessionRequiresFreshScheduleReview(): Unit = kotlinx.coroutines.runBlocking {
        for (status in listOf(401, 409)) {
            var attempts = 0
            val client = TransmissionClient(RemoteCredentials("http://127.0.0.1/transmission/rpc", "fixture", "test")) {
                attempts++
                TransmissionReadOnlyRpc.Response(status, mapOf("X-Transmission-Session-Id" to listOf("renewed"),
                    "WWW-Authenticate" to listOf("Basic realm=\"fixture\"")), "")
            }
            try {
                client.setNativeSchedule(NativeSchedule(false, 0, 540, NativeSchedule.Days.EveryDay),
                    ScheduleField.ENABLED, ScheduleTarget.Switch(true))
                error("Unexpected schedule write")
            } catch (_: ClientRefusedException) {
                assertEquals(1, attempts)
            }
        }
    }

    @Test fun importRequiresOneFreshConfirmationAndCannotChangeOtherFields() {
        val original = NativeSchedule(false, 540, 1020, NativeSchedule.Days.Weekdays)
        val daemon = Daemon(original)
        val editor = ClientScheduleEditor(daemon, 2, 0)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeScheduleSettings("Studio", "Transmission", editor) { daemon.nativeSchedule() }
                }
            }
        }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Speed schedule · off")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Transfer speed schedule").performScrollTo().performClick()
        rule.onNodeWithText("Saved native settings text").performScrollTo().performTextInput(PortableNativeSettings.export(
            PortableNativeSettings.Client.TRANSMISSION_SCHEDULE, mapOf("enabled" to 1L, "days" to 65L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Schedule days: weekends").assertExists()
        rule.onNodeWithText("Review saved Speed schedule: On").performScrollTo().performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Apply change").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Speed schedule · on")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(true), daemon.writes)
        assertEquals(original.copy(enabled = true), daemon.value)
    }

    @Test fun dayCodesAreScopedToTheClientAndMinuteBoundsAreStrict() {
        val transmission = PortableNativeSettings.Client.TRANSMISSION_SCHEDULE
        val qbit = PortableNativeSettings.Client.QBITTORRENT_SCHEDULE
        val schedule = NativeSchedule(false, 0, 1439, NativeSchedule.Days.Specific(listOf(2, 3, 6, 7)))
        val values = PortableScheduleSettings.capture(transmission, schedule)
        assertEquals(77L, values["days"])
        val report = PortableNativeSettings.export(transmission, values)
        assertEquals(values, PortableNativeSettings.parse(transmission, report))
        assertEquals(null, PortableNativeSettings.parse(qbit, report))
        assertEquals(null, PortableNativeSettings.parse(qbit, report.replace("transmission", "qbittorrent")))
        assertEquals(null, PortableNativeSettings.parse(transmission, report.replace("1439", "1440")))
        assertEquals(null, PortableScheduleSettings.review(transmission, schedule, "days", 77))
        assertEquals(NativeSchedule.Days.Specific(listOf(7)), PortableScheduleSettings.days(qbit, 9))
        assertEquals(NativeSchedule.Days.Specific(listOf(3, 7)), PortableScheduleSettings.days(transmission, 9))
    }

    @Test fun turningTheScheduleOnIsReviewedWithItsWindowAndSentOnce() {
        val daemon = Daemon(NativeSchedule(false, 540, 1020, NativeSchedule.Days.Weekdays))
        var refreshes = 0
        val editor = ClientScheduleEditor(daemon, 2, 0)
        rule.setContent {
            ChunksTheme { NativeScheduleSettings("Studio", "Transmission", editor, refreshBandwidth = { refreshes++ }) { daemon.nativeSchedule() } }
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
        assertEquals(1, refreshes)
        rule.onNodeWithText("Refresh speed schedule").performClick()
        assertEquals(2, refreshes)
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
