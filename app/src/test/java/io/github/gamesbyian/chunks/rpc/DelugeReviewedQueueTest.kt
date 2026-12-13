package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DelugeReviewedQueueTest {
    private val daemon = "reviewed-daemon"
    private val first = "a".repeat(40)
    private val second = "b".repeat(40)
    private val third = "c".repeat(40)

    private inner class Wire : DelugeReadOnlyRpc.Wire {
        var activityReads = 0
        var changeDuringReview = false
        var hybrid = false
        var multipleHosts = false
        var loseReply = false
        var duplicateQueue = false
        var expireBeforeDaemon = false
        var order = listOf(first, second, third)
        var oldNativeRepliesAfterAcknowledgement = 0
        var staleReadbacks = 0
        var changeBystanderDuringMove = false
        private var bystanderChanged = false
        private var nextOrder: List<String>? = null
        val writes = mutableListOf<Pair<String, String>>()
        var logins = 0

        override suspend fun exchange(request: DelugeReadOnlyRpc.Request): DelugeReadOnlyRpc.Response {
            val rpc = JSONObject(request.body.toString(Charsets.UTF_8))
            val id = rpc.getInt("id")
            val method = rpc.getString("method")
            val args = rpc.getJSONArray("params")
            fun result(value: String) = DelugeReadOnlyRpc.Response(200, """{"id":$id,"error":null,"result":$value}""")
            return when (method) {
                "auth.login" -> {
                    logins++
                    DelugeReadOnlyRpc.Response(200, """{"id":1,"error":null,"result":true}""",
                        mapOf("Set-Cookie" to listOf("_session_id=disposable-queue; Path=/")))
                }
                "web.get_hosts" -> result("[[\"$daemon\",\"127.0.0.1\",58946,\"fixture\"]" +
                    (if (multipleHosts) ",[\"second-daemon\",\"127.0.0.1\",58947,\"fixture 2\"]" else "") + "]")
                "web.get_host_status" -> result("""["$daemon","Connected","2.2.0"]""")
                "daemon.get_method_list" -> result("""["core.get_torrents_status","core.get_magnet_uri","core.queue_top","core.queue_up","core.queue_down","core.queue_bottom"]""")
                "core.get_torrents_status" -> {
                    assertTrue(request.searchBounded)
                    if ("is_auto_managed" in args.getJSONArray(1).toString()) {
                        assertEquals(0, args.getJSONObject(0).length())
                        val automatic = ++activityReads == 1 || !changeDuringReview
                        return result("""{"$first":{"state":"Paused","queue":0,"time_added":1500,
                            "name":"Fixture","is_finished":false,"is_auto_managed":$automatic}}""")
                    }
                    val rows = order.mapIndexed { position, hash ->
                        val repeated = if (duplicateQueue) """"queue":0,""" else ""
                        val completed = if (bystanderChanged && hash == first) 16_384 else 0
                        """"$hash":{"state":"Paused",$repeated"queue":$position,"download_location":"/fixture","time_added":1500,"total_size":32768,"total_done":$completed}"""
                    }
                    nextOrder?.let {
                        staleReadbacks++
                        if (staleReadbacks >= oldNativeRepliesAfterAcknowledgement) {
                            order = it
                            bystanderChanged = changeBystanderDuringMove
                            nextOrder = null
                        }
                    }
                    result(rows.joinToString(",", "{", "}"))
                }
                "core.get_magnet_uri" -> {
                    val hash = args.getString(0)
                    val v2 = if (hybrid && hash == second) "&xt=urn:btmh:1220dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" else ""
                    result(JSONObject.quote("magnet:?xt=urn:btih:$hash$v2&tr=http%3A%2F%2Ffixture.invalid%2Fsecret"))
                }
                "core.queue_up", "core.queue_down" -> {
                    val ids = args.getJSONArray(0)
                    assertEquals(1, ids.length())
                    val target = ids.getString(0)
                    writes += method to target
                    if (loseReply) throw IOException("Lost daemon reply")
                    if (expireBeforeDaemon) return DelugeReadOnlyRpc.Response(200,
                        """{"id":$id,"error":{"code":1,"message":"Not authenticated"},"result":null}""")
                    val current = order.indexOf(target)
                    val moved = order.toMutableList()
                    moved.add(current + if (method == "core.queue_up") -1 else 1, moved.removeAt(current))
                    if (oldNativeRepliesAfterAcknowledgement > 0) nextOrder = moved else order = moved
                    result("null")
                }
                else -> error("Unexpected Deluge method $method")
            }
        }
    }

    private fun client(wire: Wire) = DelugeClient(RemoteCredentials("https://deluge.invalid/json", "", "fixture"),
        daemon, wire)

    @Test fun queueLimitReviewNeedsTwoConsistentBoundedReadsFromSelectedDaemon() = runBlocking {
        for (changed in listOf(false, true)) {
            val wire = Wire().apply { changeDuringReview = changed }
            assertEquals(!changed, client(wire).queueLimitActivity() != null)
            assertEquals(2, wire.activityReads)
            assertTrue(wire.writes.isEmpty())
        }
    }

    @Test fun exactV1TopicsAllowOneAdjacentWriteAndCompleteReadback() = runBlocking {
        val wire = Wire()
        val client = client(wire)
        val before = client.queueRoster()
        assertEquals(3, before.position(third))
        var journaled = 0
        val outcome = withContext(ClientOperationWriteBoundary {
            assertTrue(wire.writes.isEmpty())
            journaled++
        }) { client.moveInStoppedQueue(third, before, QueueOrderMove.EARLIER) }
        assertTrue(outcome is ClientOperationOutcome.Verified)
        assertEquals(1, journaled)
        assertEquals(listOf("core.queue_up" to third), wire.writes)
        assertEquals(listOf(first, third, second), wire.order)
        assertEquals(2, client.queueRoster().position(third))
    }

    @Test fun asynchronousAcknowledgementAllowsReadBackWithoutAnotherNativeWrite() = runBlocking {
        // An unchanged first observation includes both reads around the identity check.
        val wire = Wire().apply { oldNativeRepliesAfterAcknowledgement = 2 }
        val client = client(wire)
        val before = client.queueRoster()
        var journaled = 0
        val outcome = withContext(ClientOperationWriteBoundary { journaled++ }) {
            client.moveInStoppedQueue(third, before, QueueOrderMove.EARLIER)
        }
        assertTrue(outcome is ClientOperationOutcome.Verified)
        assertEquals(1, journaled)
        assertEquals(2, wire.staleReadbacks)
        assertEquals(listOf("core.queue_up" to third), wire.writes)
        assertEquals(listOf(first, third, second), wire.order)
    }

    @Test fun identityBracketCanConfirmOnlyTheExactAuthorizedAsynchronousTransition() = runBlocking {
        for (bystanderChanged in listOf(false, true)) {
            val wire = Wire().apply {
                oldNativeRepliesAfterAcknowledgement = 1
                changeBystanderDuringMove = bystanderChanged
            }
            val client = client(wire)
            val before = client.queueRoster()
            val outcome = withContext(ClientOperationWriteBoundary { }) {
                client.moveInStoppedQueue(third, before, QueueOrderMove.EARLIER)
            }
            if (bystanderChanged) assertTrue(outcome is ClientOperationOutcome.Uncertain)
            else assertTrue(outcome is ClientOperationOutcome.Verified)
            assertEquals(listOf("core.queue_up" to third), wire.writes)
        }
    }

    @Test fun ambiguousIdentitySharedWebUiAndDuplicatePositionFieldsRefuseBeforeWrite() = runBlocking {
        for (wire in listOf(Wire().apply { hybrid = true }, Wire().apply { multipleHosts = true },
            Wire().apply { duplicateQueue = true })) {
            val result = runCatching { client(wire).queueRoster() }
            assertTrue(result.exceptionOrNull() is IOException)
            assertTrue(wire.writes.isEmpty())
        }
    }

    @Test fun lostAndRejectedRepliesNeverRepeatTheNativeMove() = runBlocking {
        for (wire in listOf(Wire().apply { loseReply = true }, Wire().apply { expireBeforeDaemon = true })) {
            val client = client(wire)
            val before = client.queueRoster()
            val outcome = withContext(ClientOperationWriteBoundary { }) {
                client.moveInStoppedQueue(third, before, QueueOrderMove.EARLIER)
            }
            assertTrue(outcome is ClientOperationOutcome.Uncertain)
            assertEquals(1, wire.logins)
            assertEquals(listOf("core.queue_up" to third), wire.writes)
        }
    }
}
