package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.RemoteAnnounce.Result
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O219 on a remote client: one request for one running transfer, at most once a minute, never reported as an answer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class RemoteAnnounceTest {
    @get:Rule val rule = createComposeRule()
    private val rows = mutableListOf<List<Any>>()

    private class Client(@Volatile var state: ClientRunState? = ClientRunState.DOWNLOADING,
                         override val supportsAnnounce: Boolean = true, val reply: () -> Unit = {}) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val sent = AtomicInteger()
        override suspend fun torrent(hash: String) =
            state?.let { ClientTorrent(hash, "One", it, 1L, 0L, 0L, 0L, "/fixture") }
        override suspend fun reannounce(hash: String) { sent.incrementAndGet(); reply() }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private fun record() {
        TransferActionLog.sink = object : TransferActionLog.Sink {
            override fun requested(environment: String, identity: String, kind: TransferActionKind,
                                   origin: TransferActionOrigin): Long { rows += listOf(environment, kind, origin); return 7 }
            override fun settled(id: Long, result: TransferActionResult) { rows += listOf(id, result) }
        }
    }
    @After fun clear() { TransferActionLog.sink = null }

    @Test fun oneRequestAMinuteForEachExactTransferAndClient() = runBlocking {
        record()
        val client = Client()
        var now = 1_000L
        suspend fun ask(environment: String = "a", hash: String = "ab".repeat(20)) =
            RemoteAnnounce.ask(client, environment, hash, { true }) { now }
        assertEquals(Result.Accepted, ask())
        assertEquals(listOf(listOf("a", TransferActionKind.ANNOUNCE, TransferActionOrigin.PERSON),
            listOf(7L, TransferActionResult.ACCEPTED)), rows)
        now += 1_500
        assertEquals(Result.TooSoon(59), ask())
        assertEquals("another client is separate", Result.Accepted, ask(environment = "b"))
        assertEquals("another transfer is separate", Result.Accepted, ask(hash = "cd".repeat(20)))
        now = 61_000
        assertEquals(Result.Accepted, ask())
        assertEquals(4, client.sent.get())
    }

    @Test fun sendsNothingUnlessTheTransferIsRunningNow() = runBlocking {
        record()
        suspend fun ask(client: Client, environment: String, owner: Boolean = true) =
            RemoteAnnounce.ask(client, environment, "ef".repeat(20), { owner })
        val clients = listOf(ClientRunState.STOPPED, ClientRunState.CHECKING, ClientRunState.QUEUED, null).map { Client(it) }
        assertEquals(Result.Stopped, ask(clients[0], "stopped"))
        clients.drop(1).forEachIndexed { index, client -> assertTrue(ask(client, "state$index") is Result.Refused) }
        val changed = Client()
        assertTrue(ask(changed, "changed", owner = false) is Result.Refused)
        val unable = Client(supportsAnnounce = false)
        assertTrue(ask(unable, "unable") is Result.Refused)
        assertEquals(0, (clients + changed + unable).sumOf { it.sent.get() })
        assertTrue("nothing that was not sent is recorded", rows.isEmpty())
    }

    @Test fun aRefusalAndALostReplyAreToldApartAndNeverRepeated() = runBlocking {
        val refusing = Client { throw ClientRefusedException("no") }
        assertTrue(RemoteAnnounce.ask(refusing, "refusing", "12".repeat(20), { true }) is Result.Refused)
        val lost = Client { throw java.io.IOException("gone") }
        assertEquals(Result.Uncertain, RemoteAnnounce.ask(lost, "lost", "12".repeat(20), { true }))
        assertEquals(1, refusing.sent.get())
        assertEquals(1, lost.sent.get())
    }

    @Test fun theButtonAsksOnceAndSaysTrackersAnswerLater() {
        val client = Client()
        val current = mutableStateOf(true)
        rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column {
            RemoteAnnounceControl("34".repeat(20), "Studio", "ui", current.value, client) { true }
        } } }
        val button = rule.onNodeWithTag(ChunksSemantics.PROTOCOL_ANNOUNCE)
        button.assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Studio took the request.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        button.performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("less than a minute ago", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, client.sent.get())
        rule.runOnIdle { current.value = false }
        button.assertIsNotEnabled()
    }
}
