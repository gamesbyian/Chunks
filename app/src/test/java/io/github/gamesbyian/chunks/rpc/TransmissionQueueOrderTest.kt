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

    @Test fun restoringDormantSeedCountNeverEnablesTheQueue(): Unit = runBlocking {
        fun read(count: Int, enabled: Boolean = false) = """{"result":"success","arguments":{"download-queue-enabled":true,
            "download-queue-size":5,"seed-queue-enabled":$enabled,"seed-queue-size":$count}}"""
        for (case in listOf("ok", "enabled", "stale", "ignored")) {
            val wire = Wire(read(10), read(10, case == "stale"), """{"result":"success","arguments":{}}""",
                read(if (case == "ignored") 10 else 7, case == "enabled"))
            val c = client(wire)
            val initial = requireNotNull(c.nativeQueue())
            val editor = ClientQueueEditor(c, 1, 0)
            val saved = QueueTarget.StoredSlots(7)
            assertTrue(editor.apply(initial, QueueField.DOWNLOADS, saved) is SettingEditOutcome.Refused)
            val result = editor.apply(initial, QueueField.SEEDS, saved)
            val writes = wire.calls.filter { it.getString("method") == "session-set" }
            if (case == "stale") {
                assertTrue(result is SettingEditOutcome.ChangedSinceReview)
                assertTrue(writes.isEmpty())
            } else {
                if (case == "ok") assertTrue(result is SettingEditOutcome.Verified)
                else assertTrue(result is SettingEditOutcome.Pending)
                val args = writes.single().getJSONObject("arguments")
                assertEquals(1, args.length())
                assertEquals(7, args.getInt("seed-queue-size"))
            }
        }
    }

    @Test fun stalledMinutesAreSeparateFromTheExemptionAndRejectStaleReview(): Unit = runBlocking {
        fun reading(minutes: Int, on: Boolean = false) = """{"result":"success","arguments":{"download-queue-enabled":true,
            "download-queue-size":5,"seed-queue-enabled":false,"seed-queue-size":3,
            "queue-stalled-enabled":$on,"queue-stalled-minutes":$minutes}}"""
        for (case in listOf("changed", "stale", "switch", "ignored")) {
            val wire = Wire(reading(30), reading(if (case == "stale") 31 else 30),
                """{"result":"success","arguments":{}}""", reading(if (case == "ignored") 30 else 47, case == "switch"))
            val connection = client(wire)
            val before = requireNotNull(connection.nativeQueue())
            val editor = ClientQueueEditor(connection, 1, 0)
            val field = QueueField.STALLED_MINUTES
            assertTrue(editor.apply(before, field, QueueTarget.Unlimited) is SettingEditOutcome.Refused)
            val result = editor.apply(before, field, QueueTarget.Minutes(47))
            val writes = wire.calls.filter { it.getString("method") == "session-set" }
            if (case == "stale") {
                assertTrue(result is SettingEditOutcome.ChangedSinceReview)
                assertTrue(writes.isEmpty())
            } else {
                if (case == "changed") assertTrue(result is SettingEditOutcome.Verified)
                else assertTrue(result is SettingEditOutcome.Pending)
                val args = writes.single().getJSONObject("arguments")
                assertEquals(1, args.length())
                assertEquals(47, args.getInt("queue-stalled-minutes"))
            }
        }
    }

    @Test fun stalledExemptionKeepsTheIntervalAndSlotCounts(): Unit = runBlocking {
        fun reading(on: Boolean) = """{"result":"success","arguments":{"download-queue-enabled":true,
            "download-queue-size":5,"seed-queue-enabled":false,"seed-queue-size":3,
            "queue-stalled-enabled":$on,"queue-stalled-minutes":30}}"""
        val wire = Wire(reading(false), reading(false), """{"result":"success","arguments":{}}""", reading(true))
        val c = client(wire)
        val before = requireNotNull(c.nativeQueue())
        assertEquals(30L, before.stalledMinutes)
        val result = ClientQueueEditor(c, 1, 0).apply(before, QueueField.EXEMPT_SLOW, QueueTarget.Switch(true))
        assertTrue(result is SettingEditOutcome.Verified)
        val args = wire.calls.single { it.getString("method") == "session-set" }.getJSONObject("arguments")
        assertEquals(1, args.length())
        assertEquals(true, args.get("queue-stalled-enabled"))
    }

    @Test fun numberedMoveUsesOneZeroBasedWriteAndRequiresTheEntireExpectedOrder(): Unit = runBlocking {
        val d = "d".repeat(40)
        val initial = roster(row(a, 0), row(b, 1), row(c, 2), row(d, 3))
        val expected = roster(row(a, 0), row(d, 1), row(b, 2), row(c, 3))
        val changed = roster(row(c, 0), row(d, 1), row(b, 2), row(a, 3))
        for (after in listOf(expected, changed, null)) {
            val wire = Wire(initial, initial, """{"result":"success"}""", after)
            val client = client(wire)
            val review = client.queueRoster()
            var attempts = 0
            withContext(ClientOperationWriteBoundary { attempts++ }) {
                for (invalid in listOf(-1, 0, 4, 5, Int.MAX_VALUE))
                    assertTrue(client.moveToStoppedPosition(d, review, QueuePositionTarget(invalid)) is ClientOperationOutcome.Refused)
                val outcome = client.moveToStoppedPosition(d, review, QueuePositionTarget(2))
                when (after) {
                    expected -> assertTrue(outcome is ClientOperationOutcome.Verified)
                    changed -> assertTrue(outcome is ClientOperationOutcome.Pending)
                    else -> assertTrue(outcome is ClientOperationOutcome.Uncertain)
                }
            }
            assertEquals(1, attempts)
            val args = wire.calls.single { it.getString("method") == "torrent-set" }.getJSONObject("arguments")
            assertEquals(2, args.length())
            assertEquals(1, args.getInt("queuePosition"))
            assertEquals(1, args.getJSONArray("ids").length())
            assertEquals(d, args.getJSONArray("ids").getString(0))
        }
    }

    @Test fun exactBoundaryAndIndependentFullOrderReadbackConfirmOneMove() = runBlocking {
        val wire = Wire(before(), before(), """{"result":"success"}""", moved())
        val client = client(wire)
        val reviewed = client.queueRoster()
        var attempts = 0
        val outcome = withContext(ClientOperationWriteBoundary {
            assertEquals(2, wire.calls.size)
            attempts++
        }) { client.moveInStoppedQueue(b, reviewed, QueueOrderMove.FRONT) }
        assertTrue(outcome is ClientOperationOutcome.Verified)
        assertEquals(1, attempts)
        assertEquals(listOf("torrent-get", "torrent-get", "queue-move-top", "torrent-get"),
            wire.calls.map { it.getString("method") })
        val ids = wire.calls[2].getJSONObject("arguments").getJSONArray("ids")
        assertEquals(1, ids.length())
        assertEquals(b, ids.getString(0))
    }

    @Test fun changedRosterAndMissingBoundaryNeverSendAMove() = runBlocking {
        val wire = Wire(before(), roster(row(a, 0), row(b, 1, id = 1000), row(c, 2)))
        val client = client(wire)
        val reviewed = client.queueRoster()
        assertTrue(client.moveInStoppedQueue(b, reviewed, QueueOrderMove.FRONT) is ClientOperationOutcome.Refused)
        assertTrue(withContext(ClientOperationWriteBoundary { fail("No dispatch") }) {
            client.moveInStoppedQueue(b, reviewed, QueueOrderMove.FRONT)
        } is ClientOperationOutcome.Refused)
        assertEquals(listOf("torrent-get", "torrent-get"), wire.calls.map { it.getString("method") })
    }

    @Test fun runningQueueMovesWhileActivityChangesButNotWhenAJobIsStoppedOrReplaced() = runBlocking {
        fun live(first: Int, second: Int, moved: Boolean = false, id: Int = 7) = roster(
            row(a, if (moved) 1 else 0, first), row(b, if (moved) 0 else 1, second), row(c, 2, id = id))
        val wire = Wire(live(4, 3), live(6, 3), """{"result":"success"}""", live(3, 4, moved = true))
        val client = client(wire)
        val review = client.queueRoster()
        assertFalse(review.allStopped)
        assertEquals(2, review.notStopped)
        assertTrue(withContext(ClientOperationWriteBoundary {}) {
            client.moveInStoppedQueue(b, review, QueueOrderMove.FRONT)
        } is ClientOperationOutcome.Verified)
        for (changed in listOf(live(0, 3), live(4, 3, id = 8), live(4, 3, moved = true))) {
            val stale = Wire(live(4, 3), changed)
            val other = client(stale)
            val reviewed = other.queueRoster()
            assertTrue(withContext(ClientOperationWriteBoundary { fail("No dispatch") }) {
                other.moveInStoppedQueue(b, reviewed, QueueOrderMove.FRONT)
            } is ClientOperationOutcome.Refused)
        }
    }

    @Test fun rejectsAmbiguousRostersAndAPlaceTheJobAlreadyHas() = runBlocking {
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
            client.moveInStoppedQueue(b, active, QueueOrderMove.BACK)
        } is ClientOperationOutcome.Refused)
        assertEquals(1, wire.calls.size)
    }

    @Test fun lostReplyIsNeverReplayedAndAckAloneIsNeverVerified() = runBlocking {
        val noAck = Wire(before(), before(), null)
        val client = client(noAck)
        val reviewed = client.queueRoster()
        assertTrue(withContext(ClientOperationWriteBoundary {}) {
            client.moveInStoppedQueue(b, reviewed, QueueOrderMove.FRONT)
        } is ClientOperationOutcome.Uncertain)
        assertEquals(1, noAck.calls.count { it.getString("method") == "queue-move-top" })

        val noOrder = Wire(before(), before(), """{"result":"success"}""", before())
        val other = client(noOrder)
        val otherReview = other.queueRoster()
        assertTrue(withContext(ClientOperationWriteBoundary {}) {
            other.moveInStoppedQueue(b, otherReview, QueueOrderMove.FRONT)
        } is ClientOperationOutcome.Pending)
        assertEquals(1, noOrder.calls.count { it.getString("method") == "queue-move-top" })
    }
}
