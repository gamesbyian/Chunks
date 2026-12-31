package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.DelugeQueueActivity
import io.github.gamesbyian.chunks.rpc.NativeQueue
import io.github.gamesbyian.chunks.rpc.QBittorrentQueueActivity
import io.github.gamesbyian.chunks.rpc.QueueField
import io.github.gamesbyian.chunks.rpc.QueueTarget
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.rpc.TransmissionQueueActivity
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Client settings queue section: one reviewed client-wide change, never sent without Apply. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class NativeQueueEditTest {
    @get:Rule val rule = createComposeRule()

    private class Daemon(var value: NativeQueue) : TorrentClient {
        override val kind = TorrentClientKind.DELUGE
        val writes = mutableListOf<Pair<QueueField, QueueTarget>>()
        val onNextRead = AtomicReference<(() -> Unit)?>()
        override suspend fun nativeQueue(): NativeQueue {
            onNextRead.getAndSet(null)?.invoke()
            return value
        }
        override suspend fun setNativeQueue(reviewed: NativeQueue, field: QueueField, target: QueueTarget) {
            writes += field to target
            value = value.copy(seeds = NativeQueue.Limit(true, (target as QueueTarget.Slots).count))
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

    private fun waitForText(text: String) = rule.waitUntil(10_000) {
        rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun importedSeedLimitRequiresExplicitApplyAndFreshSettings() {
        val daemon = Daemon(NativeQueue(null, NativeQueue.Limit(true, 3), NativeQueue.Limit(false, -1), NativeQueue.Limit(true, 8)))
        val editor = ClientQueueEditor(daemon, 2, 0)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeQueueSettings("Studio", "Deluge", editor) { daemon.nativeQueue() }
                }
            }
        }
        waitForText("Active seeds · unlimited")
        rule.onNodeWithText("Transfer queue limits").performScrollTo().performClick()
        val saved = PortableNativeSettings.export(PortableNativeSettings.Client.DELUGE_QUEUE,
            mapOf("seeds" to 4L, "downloads" to 2L))
        rule.onNode(hasSetTextAction() and hasText("Saved native settings text")).performScrollTo().performTextReplacement(saved)
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved active seed limit: 4 slots").performScrollTo().performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Apply change").performScrollTo().performClick()
        waitForText("Active seeds · 4")
        assertEquals(listOf(QueueField.SEEDS to QueueTarget.Slots(4)), daemon.writes)
        assertEquals(3L, daemon.value.downloads.slots)
        rule.onNodeWithText("Continue settings transfer · Deluge queue").performScrollTo().performClick()
        rule.onNodeWithText("Review saved active seed limit: 4 slots").assertDoesNotExist()
        rule.onNodeWithText("Review saved active download limit: 2 slots").performScrollTo().performClick()
        rule.onNodeWithText("Cancel").performScrollTo().performClick()
        assertEquals(1, daemon.writes.size)
        rule.onNodeWithText("Continue settings transfer · Deluge queue").performScrollTo().performClick()
        rule.onNodeWithText("Hide settings transfer").performScrollTo().performClick()
        rule.onNodeWithText("Transfer queue limits").assertExists()
    }

    @Test fun reviewedSeedLimitChangeIsSentOnceAndShownFromAFreshRead() {
        val daemon = Daemon(NativeQueue(null, NativeQueue.Limit(true, 3), NativeQueue.Limit(false, -1), NativeQueue.Limit(true, 8)))
        rule.setContent {
            ChunksTheme {
                NativeQueueSettings("Studio", "Deluge", ClientQueueEditor(daemon, 2, 0)) { daemon.nativeQueue() }
            }
        }
        waitForText("Active seeds · unlimited")
        rule.onNodeWithText("All active transfers · 8").assertExists()
        rule.onNodeWithText("Change active seed limit").performClick()
        rule.onNodeWithText("New active seed limit (transfers)").performTextInput("4")
        rule.onNodeWithText("Review limit").performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Set the active seed limit on Studio to 4 transfers? This changes the client itself " +
            "and applies to every transfer on it, not only those added with Chunks.").assertExists()
        rule.onNodeWithText("Apply change").performClick()
        waitForText("Changed: the client now reports the new active seed limit.")
        waitForText("Active seeds · 4")
        assertEquals(listOf(QueueField.SEEDS to QueueTarget.Slots(4)), daemon.writes)
    }

    @Test fun transmissionReviewsExactWaitingJobsAndRefusesAChangedRosterBeforeWriting() {
        val daemon = Daemon(NativeQueue(null, NativeQueue.Limit(true, 3), NativeQueue.Limit(true, 2), null))
        fun roster(waitState: Int) = TransmissionQueueActivity.read(JSONArray("""[
            {"hashString":"${"a".repeat(40)}","id":1,"queuePosition":0,"name":"Active seed","status":6},
            {"hashString":"${"b".repeat(40)}","id":2,"queuePosition":1,"name":"Café  waiting seed","status":$waitState},
            {"hashString":"${"c".repeat(40)}","id":3,"queuePosition":2,"name":"Waiting download","status":3}
        ]"""))
        val current = AtomicReference(roster(5))
        val unlimited = daemon.value.copy(seeds = NativeQueue.Limit(false, 2))
        assertEquals("Saved seeding slots · 2 → 4",
            current.get().preview(QueueField.SEEDS, QueueTarget.StoredSlots(4), unlimited)?.first())
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeQueueSettings("Studio", "Transmission", ClientQueueEditor(daemon, 2, 0),
                        queueActivity = { current.get() }) { daemon.nativeQueue() }
                }
            }
        }
        waitForText("Active seeds · 2")
        rule.onNodeWithText("Change active seed limit").performScrollTo().performClick()
        rule.onNodeWithText("New active seed limit (transfers)").performScrollTo().performTextInput("4")
        rule.onNodeWithText("Review limit").performScrollTo().performClick()
        waitForText("Queue position 2 · Café  waiting seed")
        rule.onNodeWithText("Queue position 3 · Waiting download").assertDoesNotExist()
        rule.onNodeWithText("Copy queue limit review").assertExists()
        assertTrue(daemon.writes.isEmpty())
        // The native limits remain the same, but the reviewed jobs change during the fresh limits read.
        daemon.onNextRead.set { current.set(roster(6)) }
        rule.onNodeWithText("Apply change").performScrollTo().performClick()
        waitForText("No change sent: the waiting or active jobs changed since this review.")
        assertTrue(daemon.writes.isEmpty())
        assertEquals(2L, daemon.value.seeds.slots)
    }

    @Test fun qbittorrentRequiresFreshRegistrationEvenWhenCountsAndNamesAreUnchanged() =
        staleRegistration(importSwitch = false)

    @Test fun importedQueueSwitchAlsoRequiresFreshRegistration() = staleRegistration(importSwitch = true)

    private fun staleRegistration(importSwitch: Boolean) {
        val limit = NativeQueue.Limit(true, 3)
        val daemon = Daemon(NativeQueue(true, limit, limit, limit))
        fun roster(added: Int) = QBittorrentQueueActivity.read(JSONArray("""[
            {"hash":"${"a".repeat(40)}","added_on":$added,"priority":-1,"name":"Seed","state":"stalledUP","force_start":false}
        ]"""))
        val current = AtomicReference(roster(1))
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeQueueSettings("Studio", "qBittorrent", ClientQueueEditor(daemon, 2, 0),
                        queueActivity = { current.get() }) { daemon.nativeQueue() }
                }
            }
        }
        waitForText("Active seeds · 3")
        if (importSwitch) {
            rule.onNodeWithText("Transfer queue limits").performScrollTo().performClick()
            val saved = PortableNativeSettings.export(PortableNativeSettings.Client.QBITTORRENT_QUEUE,
                mapOf("queueing" to 0L))
            rule.onNode(hasSetTextAction() and hasText("Saved native settings text")).performScrollTo().performTextReplacement(saved)
            rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
            rule.onNodeWithText("Review saved Queueing: Off").performScrollTo().performClick()
            assertTrue(daemon.writes.isEmpty())
        } else {
            rule.onNodeWithText("Change active seed limit").performScrollTo().performClick()
            rule.onNodeWithText("New active seed limit (transfers)").performScrollTo().performTextInput("1")
            rule.onNodeWithText("Review limit").performScrollTo().performClick()
        }
        waitForText("Seeding · Seed")
        daemon.onNextRead.set { current.set(roster(2)) }
        rule.onNodeWithText("Apply change").performScrollTo().performClick()
        waitForText("No change sent: the waiting or active jobs changed since this review.")
        assertTrue(daemon.writes.isEmpty())
    }

    @Test fun delugeRejectsChangedManagementEvenWhenQueuePositionAndStateAgree() {
        val limit = NativeQueue.Limit(true, 3)
        val daemon = Daemon(NativeQueue(null, limit, limit, limit))
        fun roster(auto: Boolean) = DelugeQueueActivity.read(JSONObject("""
            {"${"a".repeat(40)}":{"name":"Seed","queue":0,"time_added":1,"state":"Queued",
                "is_finished":true,"is_auto_managed":$auto}}
        """))
        val current = AtomicReference(roster(true))
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeQueueSettings("Studio", "Deluge", ClientQueueEditor(daemon, 2, 0),
                        queueActivity = { current.get() }) { daemon.nativeQueue() }
                }
            }
        }
        waitForText("Active seeds · 3")
        rule.onNodeWithText("Change active seed limit").performScrollTo().performClick()
        rule.onNodeWithText("New active seed limit (transfers)").performScrollTo().performTextInput("1")
        rule.onNodeWithText("Review limit").performScrollTo().performClick()
        waitForText("Queued, reported finished · automatic · Seed")
        daemon.onNextRead.set { current.set(roster(false)) }
        rule.onNodeWithText("Apply change").performScrollTo().performClick()
        waitForText("No change sent: the waiting or active jobs changed since this review.")
        assertTrue(daemon.writes.isEmpty())
    }

    @Test fun zeroIsExplainedForTheClientThatTakesItAndTheOneThatDoesNot() {
        val two = NativeQueue.Limit(true, 2)
        val qBittorrent = NativeQueue(true, two, two, two, checking = two)
        assertTrue(queueZeroMeaning(qBittorrent, QueueField.SEEDS)!!.contains("do not start by themselves"))
        assertEquals("Choose 1 to 10,000 checks.", queueZeroMeaning(qBittorrent, QueueField.CHECKING))
        assertTrue(queueZeroMeaning(NativeQueue(null, two, two, null), QueueField.DOWNLOADS)!!.endsWith("does not take zero."))
        assertEquals(null, queueZeroMeaning(qBittorrent, QueueField.QUEUEING))
    }
}
