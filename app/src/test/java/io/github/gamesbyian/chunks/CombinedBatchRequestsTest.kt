package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.TransmissionReadOnlyRpc
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O219/O031: more peers, or a file check, for several transfers: one request each, on its own client, never repeated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class CombinedBatchRequestsTest {
    @get:Rule val rule = createComposeRule()

    private class Client : TorrentClient by RemotePeerBansTest.BanClient(emptySet()) {
        val stopped = mutableSetOf<String>()
        val sent = mutableListOf<String>()
        var lost: String? = null
        override val supportsAnnounce get() = true
        override suspend fun session() = ClientSessionInfo(TorrentClientKind.QBITTORRENT, "5", "2", setOf(ClientCapability.RECHECK))
        override suspend fun torrent(hash: String) = ClientTorrent(hash, "One",
            if (hash in stopped) ClientRunState.STOPPED else ClientRunState.DOWNLOADING, 1L, 0L, 0L, 0L, "/fixture")
        private fun send(kind: String, hash: String) { sent += "$kind ${hash.first()}"; if (hash == lost) throw IOException("reply lost") }
        override suspend fun reannounce(hash: String) = send("peers", hash)
        override suspend fun recheck(hash: String) = send("check", hash)
    }

    private val one = Client()
    private val two = Client()
    private fun hash(n: Int) = "$n".repeat(40)
    // Every run has its own clients: an exact transfer is asked for peers at most once a minute in one process.
    private val run = System.nanoTime().toString()
    private fun row(client: String, n: Int) = UnifiedTransferObservation(UnifiedTransferKey.of(EnvironmentId(client + run), hash(n)),
        "Job $n", "Job $n", null, null, null, null, null, null)
    private val rows = listOf(row("a", 1), row("a", 2), row("b", 3), row("gone", 4))
    private var owned = true
    private val connections = listOf("a" to one, "b" to two).map { (id, client) ->
        ProtocolMoveTarget(id + run, "Client $id", null, ownerCurrent = { owned }) { ClientOperations(client) } }
    private fun send(request: BatchRequest, which: List<UnifiedTransferObservation> = rows) =
        runBlocking { BatchRequests.run(request, which, connections.associateBy { it.id }) { true } }

    @Test fun eachRunningTransferIsAskedOnceOnItsOwnClient() {
        one.stopped += hash(2)
        assertEquals(listOf("The clients took 2 of 4 requests for peers.",
            "Job 2: This transfer is stopped on Client a, so it does not contact trackers.",
            "Job 4: Its client is not connected."), send(BatchRequest.PEERS))
        assertEquals(listOf("peers 1"), one.sent)
        assertEquals(listOf("peers 3"), two.sent)
        assertTrue("asked again too soon", send(BatchRequest.PEERS).first().contains("took 0 of 4"))
        assertEquals(1, one.sent.size + two.sent.size - 1)
    }

    @Test fun aLostReplyEndsTheBatchAndIsNotRepeated() {
        one.lost = hash(2)
        val report = send(BatchRequest.CHECK)
        assertEquals(listOf("check 1", "check 2"), one.sent)
        assertTrue(two.sent.isEmpty())
        assertEquals("The clients took 1 of 4 file checks. Refresh to follow them.", report.first())
        assertEquals("The batch stopped here. 2 not sent.", report.last())
        owned = false
        assertEquals("nothing goes to a connection that changed", "The clients took 0 of 4 file checks. Refresh to follow them.",
            send(BatchRequest.CHECK).first())
        assertEquals(2, one.sent.size)
    }

    /** One Transmission with two running transfers; the second one's limit cannot be read. */
    private fun transmission(rows: Map<String, JSONObject>, writes: MutableList<String>) = TransmissionClient(
        RemoteCredentials("http://127.0.0.1:19091/transmission/rpc", "user", "fixture"), TransmissionReadOnlyRpc.Wire { request ->
            if (request.csrfSession == null) return@Wire TransmissionReadOnlyRpc.Response(409,
                mapOf("X-Transmission-Session-Id" to listOf("fixture-token")), "")
            val body = JSONObject(request.body.decodeToString())
            val args = body.getJSONObject("arguments")
            val result = when (body.getString("method")) {
                "session-get" -> """{"version":"4.0.5 (a6fe2a64aa)","units":{"speed-bytes":1000}}"""
                "torrent-get" -> """{"torrents":[${rows[args.getJSONArray("ids").getString(0)]}]}"""
                else -> {
                    val row = rows.getValue((args.remove("ids") as org.json.JSONArray).getString(0))
                    writes += args.toString()
                    args.keys().forEach { row.put(it, args.get(it)) }
                    "{}"
                }
            }
            TransmissionReadOnlyRpc.Response(200, emptyMap(), """{"result":"success","arguments":$result}""")
        })

    @Test fun oneLimitIsSetOnEachRunningTransferInTheUnitOfItsClient() {
        val writes = mutableListOf<String>()
        val jobs = (1..2).associate { n -> hash(n) to JSONObject("""{"hashString":"${hash(n)}","magnetLink":"magnet:?xt=urn:btih:${hash(n)}",
            "totalSize":1,"peer-limit":50,"status":4,"id":$n,"downloadDir":"/data","addedDate":50,"downloadLimit":100,"uploadLimit":100,
            "downloadLimited":false,"uploadLimited":false,"honorsSessionLimits":true}""") }
        jobs.getValue(hash(2)).put("uploadLimited", "unknown")
        val server = transmission(jobs, writes)
        val targets = mapOf("a$run" to ProtocolMoveTarget("a$run", "Transmission", null, ownerCurrent = { true }) { ClientOperations(server) },
            "b$run" to connections[1])
        fun set(limit: Long) = runBlocking { BatchRequests.run(BatchRequest.UPLOAD_LIMIT, rows.take(3), targets, limit) { true } }
        assertEquals(listOf("The upload limit is confirmed on 1 of 3 transfers.",
            "Job 2: Upload limit: not changed. Its current limit could not be read.",
            "Job 3: Chunks cannot set a limit for one transfer on Client b."), set(100 * 1024L))
        assertEquals(listOf("""{"uploadLimited":true,"uploadLimit":102}"""), writes)
        assertEquals("already there, so nothing is sent", 1, set(100 * 1024L).first().filter(Char::isDigit).first().digitToInt())
        assertEquals(1, writes.size)
        set(0L)
        assertEquals("""{"uploadLimited":false}""", writes.last())
    }

    @Test fun nothingIsSentBeforeTheConfirmation() {
        var done: List<String>? = null
        rule.setContent { val scope = rememberCoroutineScope(); ChunksTheme { Column {
            CombinedBatchRequests(rows.take(3), enabled = true, connections = { connections }, scope = scope, current = { true },
                onRunning = {}, onDone = { lines, _ -> done = lines })
        } } }
        rule.onNodeWithTag("$BATCH_REQUEST_TAG.CHECK").performClick()
        rule.onNodeWithText("3 transfers on connected remote clients, one at a time. " + BatchRequest.CHECK.explained +
            " The first lost reply stops the batch.").assertExists()
        assertTrue(one.sent.isEmpty() && two.sent.isEmpty())
        rule.onNodeWithTag("$BATCH_REQUEST_TAG.confirm").performClick()
        rule.waitUntil(10_000) { done != null }
        assertEquals(listOf("The clients took 3 of 3 file checks. Refresh to follow them."), done)
    }
}
