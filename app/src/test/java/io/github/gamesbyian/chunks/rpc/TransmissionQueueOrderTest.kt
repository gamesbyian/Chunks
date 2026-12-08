package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransmissionQueueOrderTest {
    private val a = "a".repeat(40)
    private val b = "b".repeat(40)
    private val c = "c".repeat(40)

    private fun row(hash: String, index: Int, status: Int = 0, id: Int = hash.first().code) =
        """{"hashString":"$hash","queuePosition":$index,"status":$status,"id":$id,"downloadDir":"/fixture"}"""

    private fun roster(vararg rows: String) =
        """{"result":"success","arguments":{"torrents":[${rows.joinToString()}]}}"""

    private fun before() = roster(row(a, 0), row(b, 1), row(c, 2))
    private fun moved() = roster(row(b, 0), row(a, 1), row(c, 2))

    private class Wire(vararg replies: String?) : TransmissionReadOnlyRpc.Wire {
        val calls = mutableListOf<JSONObject>()
        private val responses = replies.iterator()
        override suspend fun exchange(request: TransmissionReadOnlyRpc.Request): TransmissionReadOnlyRpc.Response {
            calls += JSONObject(request.body.toString(Charsets.UTF_8))
            val next = responses.next() ?: throw IOException("Lost reply")
            return TransmissionReadOnlyRpc.Response(200, emptyMap(), next)
        }
    }

    private fun client(wire: Wire) =
        TransmissionClient(RemoteCredentials("https://example.invalid/transmission/rpc", "", ""), wire)

    @Test fun exactBoundaryAndIndependentFullOrderReadbackConfirmOneMove() = runBlocking {
        val wire = Wire(before(), before(), """{"result":"success"}""", moved())
        val client = client(wire)
        val reviewed = client.queueRoster()
        var attempts = 0
        val outcome = withContext(ClientOperationWriteBoundary {
            assertEquals(2, wire.calls.size)
            attempts++
        }) { client.moveInStoppedQueue(b, reviewed, TransmissionQueueMove.FRONT) }
        assertTrue(outcome is ClientOperationOutcome.Verified)
        assertEquals(1, attempts)
        assertEquals(listOf("torrent-get", "torrent-get", "queue-move-top", "torrent-get"),
            wire.calls.map { it.getString("method") })
        val ids = wire.calls[2].getJSONObject("arguments").getJSONArray("ids")
        assertEquals(1, ids.length())
        assertEquals(b, ids.getString(0))
    }

    @Test fun adjacentMovesShiftExactlyOnePositionInTheFullQueue() = runBlocking {
        val later = roster(row(a, 0), row(c, 1), row(b, 2))
        val wire = Wire(before(), before(), """{"result":"success"}""", later,
            later, """{"result":"success"}""", before())
        val client = client(wire)
        val reviewed = client.queueRoster()
        var dispatched = 0
        withContext(ClientOperationWriteBoundary { dispatched++ }) {
            assertTrue(client.moveInStoppedQueue(b, reviewed, TransmissionQueueMove.LATER) is ClientOperationOutcome.Verified)
            val moved = requireNotNull(reviewed.move(b, TransmissionQueueMove.LATER))
            assertEquals(3, moved.position(b))
            assertTrue(client.moveInStoppedQueue(b, moved, TransmissionQueueMove.LATER) is ClientOperationOutcome.Refused)
            assertTrue(client.moveInStoppedQueue(b, moved, TransmissionQueueMove.EARLIER) is ClientOperationOutcome.Verified)
        }
        assertEquals(2, dispatched)
        assertEquals(listOf("queue-move-down", "queue-move-up"),
            wire.calls.map { it.getString("method") }.filter { it.startsWith("queue-move-") })
        assertEquals(7, wire.calls.size)
    }

    @Test fun changedRosterAndMissingBoundaryNeverSendAMove() = runBlocking {
        val wire = Wire(before(), roster(row(a, 0), row(b, 1, id = 1000), row(c, 2)))
        val client = client(wire)
        val reviewed = client.queueRoster()
        assertTrue(client.moveInStoppedQueue(b, reviewed, TransmissionQueueMove.FRONT) is ClientOperationOutcome.Refused)
        assertTrue(withContext(ClientOperationWriteBoundary { fail("No dispatch") }) {
            client.moveInStoppedQueue(b, reviewed, TransmissionQueueMove.FRONT)
        } is ClientOperationOutcome.Refused)
        assertEquals(listOf("torrent-get", "torrent-get"), wire.calls.map { it.getString("method") })
    }

    @Test fun rejectsAmbiguousAndNonStoppedRostersBeforeDispatch() = runBlocking {
        val broken = listOf(
            roster(row(a, 0), row(b, 0)),
            roster(row(a, 0), row(b, 2)),
            roster(row(a, 0), row(a, 1, id = 10)),
            roster(row(a, 0), row(b, 1, id = a.first().code)),
            roster(row(a, 0).replace("\"status\":0", "\"status\":6,\"status\":0"))
        )
        for (reply in broken) {
            try {
                client(Wire(reply)).queueRoster()
                fail("Ambiguous queue must be rejected")
            } catch (_: IOException) { }
        }
        val wire = Wire(roster(row(a, 0, status = 4), row(b, 1)))
        val client = client(wire)
        val active = client.queueRoster()
        assertTrue(withContext(ClientOperationWriteBoundary { fail("No dispatch") }) {
            client.moveInStoppedQueue(b, active, TransmissionQueueMove.FRONT)
        } is ClientOperationOutcome.Refused)
        assertEquals(1, wire.calls.size)
    }

    @Test fun lostReplyIsNeverReplayedAndAckAloneIsNeverVerified() = runBlocking {
        val noAck = Wire(before(), before(), null)
        val client = client(noAck)
        val reviewed = client.queueRoster()
        assertTrue(withContext(ClientOperationWriteBoundary {}) {
            client.moveInStoppedQueue(b, reviewed, TransmissionQueueMove.FRONT)
        } is ClientOperationOutcome.Uncertain)
        assertEquals(1, noAck.calls.count { it.getString("method") == "queue-move-top" })

        val noOrder = Wire(before(), before(), """{"result":"success"}""", before())
        val other = client(noOrder)
        val otherReview = other.queueRoster()
        assertTrue(withContext(ClientOperationWriteBoundary {}) {
            other.moveInStoppedQueue(b, otherReview, TransmissionQueueMove.FRONT)
        } is ClientOperationOutcome.Pending)
        assertEquals(1, noOrder.calls.count { it.getString("method") == "queue-move-top" })
    }
}
