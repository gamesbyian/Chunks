package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class QBittorrentQueueOrderTest {
    private val a = "a".repeat(40)
    private val b = "b".repeat(40)
    private val c = "c".repeat(40)

    private fun row(hash: String, position: Int, state: String = "stoppedDL") =
        """{"hash":"$hash","infohash_v1":"$hash","infohash_v2":"","priority":$position,"added_on":1711111111,"state":"$state","save_path":"/fixture","download_path":"","completed":0}"""

    private fun before() = "[${row(a, 1)},${row(b, 2)},${row(c, 3)}]"
    private fun front() = "[${row(a, 2)},${row(b, 3)},${row(c, 1)}]"

    private class Wire(
        vararg inventories: String,
        private val actionStatus: Int? = 204,
        private val version: String = "v5.3.1",
        private val queueEnabled: Boolean = true
    ) : QBittorrentReadOnlyRpc.Wire {
        private val remaining = inventories.iterator()
        val calls = mutableListOf<String>()
        val writes = mutableListOf<String>()

        override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response {
            val path = request.url.path.substringAfter("/api/v2/")
            calls += path
            if (path == "auth/login") return QBittorrentReadOnlyRpc.Response(204, "",
                mapOf("Set-Cookie" to listOf("QBT_SID_8080=disposable-queue-session")))
            assertNotNull(request.cookie)
            return when (path) {
                "app/version" -> QBittorrentReadOnlyRpc.Response(200, version)
                "app/preferences" -> QBittorrentReadOnlyRpc.Response(200, """{"queueing_enabled":$queueEnabled}""")
                "torrents/info" -> {
                    assertEquals("limit=513", request.url.query)
                    QBittorrentReadOnlyRpc.Response(200, remaining.next())
                }
                "torrents/topPrio", "torrents/bottomPrio", "torrents/increasePrio", "torrents/decreasePrio" -> {
                    assertEquals("POST", request.method)
                    writes += requireNotNull(request.body).toString(Charsets.UTF_8)
                    QBittorrentReadOnlyRpc.Response(actionStatus ?: throw IOException("lost reply"), "")
                }
                else -> error("Unexpected RPC path $path")
            }
        }
    }

    private fun client(wire: Wire) =
        QBittorrentClient(RemoteCredentials("https://example.invalid/", "fixture", "disposable"), wire)

    @Test fun limitImpactRequiresStableCompleteReadsAndKeepsForcedJobsDistinct(): Unit = runBlocking {
        fun job(hash: String, state: String) = row(hash, 1, state).dropLast(1) +
            ""","name":"Private fixture","force_start":${state == "forcedUP"}}"""
        val seed = job(a, "forcedUP")
        val download = job(b, "stalledDL")
        val first = "[$seed,$download]"
        val wire = Wire(first, "[$download,$seed]", first, first.replace("stalledDL", "queuedDL"),
            "[$seed,$seed]", first.replace("1711111111", "null"))
        val client = client(wire)
        val activity = requireNotNull(client.queueLimitActivity())
        val limit = NativeQueue.Limit(true, 3)
        val lines = requireNotNull(activity.preview(QueueField.SEEDS, QueueTarget.Slots(1),
            NativeQueue(true, limit, limit, limit)))
        assertTrue("Downloading · 1" in lines)
        assertTrue("Seeding (forced) · Private fixture" in lines)
        assertTrue("Forced across these groups · 1" in lines)
        assertFalse(activity.toString().contains("Private"))
        repeat(3) { assertNull(client.queueLimitActivity()) }
        assertTrue(wire.writes.isEmpty())
    }

    @Test fun observesAcknowledgedChangeBeforeConfirmingOneExactMove(): Unit = runBlocking {
        val wire = Wire(before(), before(), before(), front(), front(), front(), before())
        val client = client(wire)
        var attempts = 0
        val boundary = ClientOperationWriteBoundary {
            assertEquals(attempts, wire.writes.size)
            attempts++
        }
        val reviewed = client.queueRoster()
        assertTrue(withContext(boundary) { client.moveInStoppedQueue(c, reviewed, QueueOrderMove.FRONT) }
            is ClientOperationOutcome.Verified)
        val atFront = client.queueRoster()
        assertEquals(1, atFront.position(c))
        assertTrue(withContext(boundary) { client.moveInStoppedQueue(c, atFront, QueueOrderMove.BACK) }
            is ClientOperationOutcome.Verified)
        assertEquals(listOf("hashes=$c", "hashes=$c"), wire.writes)
        assertEquals(listOf("torrents/topPrio", "torrents/bottomPrio"),
            wire.calls.filter { it.endsWith("Prio") })
    }

    @Test fun adjacentMovesVerifyTheExactStoppedRosterAndRefuseTheTerminalPosition() = runBlocking {
        val earlier = "[${row(a, 1)},${row(b, 3)},${row(c, 2)}]"
        val wire = Wire(before(), before(), earlier, earlier, before())
        val client = client(wire)
        val review = client.queueRoster()
        withContext(ClientOperationWriteBoundary { }) {
            assertTrue(client.moveInStoppedQueue(c, review, QueueOrderMove.EARLIER) is ClientOperationOutcome.Verified)
            val reviewedEarlier = requireNotNull(review.move(c, QueueOrderMove.EARLIER))
            assertEquals(2, reviewedEarlier.position(c))
            assertTrue(client.moveInStoppedQueue(c, reviewedEarlier, QueueOrderMove.LATER) is ClientOperationOutcome.Verified)
            assertTrue(client.moveInStoppedQueue(c, review, QueueOrderMove.LATER) is ClientOperationOutcome.Refused)
        }
        assertEquals(listOf("hashes=$c", "hashes=$c"), wire.writes)
        assertEquals(listOf("torrents/increasePrio", "torrents/decreasePrio"), wire.calls.filter { it.endsWith("Prio") })
    }

    @Test fun rejectsUnknownIdentityNoncontiguousOrCoercedPositionsAndUnsupportedSessions(): Unit = runBlocking {
        val malformed = listOf(
            before().replaceFirst("\"infohash_v2\":\"\"", "\"infohash_v2\":\"${"f".repeat(64)}\""),
            before().replaceFirst("\"infohash_v2\":\"\",", ""),
            before().replaceFirst("\"priority\":1", "\"priority\":2"),
            before().replaceFirst("\"priority\":1", "\"priority\":1.0"),
            before().replaceFirst("\"priority\":1", "\"priority\":1,\"priority\":1")
        )
        val wires = malformed.map { Wire(it) } + listOf(Wire(version = "v5.3.0"), Wire(queueEnabled = false))
        wires.forEach {
            try {
                client(it).queueRoster()
                fail("An ambiguous or unsupported queue cannot be reviewed")
            } catch (_: IOException) { }
            assertTrue(it.writes.isEmpty())
        }
    }

    @Test fun refusesStalePlaceActiveBystanderAndAReviewFromAnotherClient(): Unit = runBlocking {
        val wire = Wire(before(), before().replaceFirst("/fixture", "/replaced"))
        val original = client(wire)
        val reviewed = original.queueRoster()
        val boundary = ClientOperationWriteBoundary { fail("No move is authorized") }
        assertTrue(withContext(boundary) { original.moveInStoppedQueue(c, reviewed, QueueOrderMove.FRONT) }
            is ClientOperationOutcome.Refused)
        val otherWire = Wire(before(), before().replaceFirst("stoppedDL", "downloading"))
        val other = client(otherWire)
        assertTrue(withContext(boundary) { other.moveInStoppedQueue(c, reviewed, QueueOrderMove.FRONT) }
            is ClientOperationOutcome.Refused)
        val active = other.queueRoster()
        assertFalse(active.allStopped)
        assertTrue(withContext(boundary) { other.moveInStoppedQueue(c, active, QueueOrderMove.FRONT) }
            is ClientOperationOutcome.Refused)
        assertTrue(wire.writes.isEmpty())
        assertTrue(otherWire.writes.isEmpty())
    }

    @Test fun lostReplyAndSessionRefusalNeverRepeatARequest(): Unit = runBlocking {
        listOf(null, 403).forEach { status ->
            val wire = Wire(before(), before(), actionStatus = status)
            val client = client(wire)
            val reviewed = client.queueRoster()
            assertTrue(withContext(ClientOperationWriteBoundary {}) {
                client.moveInStoppedQueue(c, reviewed, QueueOrderMove.FRONT)
            } is ClientOperationOutcome.Uncertain)
            assertEquals(1, wire.calls.count { it == "auth/login" })
            assertEquals(listOf("hashes=$c"), wire.writes)
        }
    }
}
