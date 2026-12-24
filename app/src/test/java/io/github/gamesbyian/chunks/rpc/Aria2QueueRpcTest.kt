package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Aria2QueueRpcTest {
    @Test fun placementUsesTheOriginalUnfilteredQueueInBothDirections() {
        for (size in 2..18) for (from in 1..size) for (anchor in 1..size) for (after in listOf(false, true)) {
            val before = (1..size).toList()
            val target = io.github.gamesbyian.chunks.relativeQueueRank(from, anchor, size, after)
            if (from == anchor) {
                assertEquals(null, target)
                continue
            }
            val expected = before.filterNot { it == from }.flatMap {
                when {
                    it != anchor -> listOf(it)
                    after -> listOf(anchor, from)
                    else -> listOf(from, anchor)
                }
            }
            assertEquals(if (expected == before) null else expected.indexOf(from) + 1, target)
        }
        assertEquals(null, io.github.gamesbyian.chunks.relativeQueueRank(1, 9, 8, true))
    }

    @Test fun checkedAdjacentMoveKeepsTheHeldOtherDownloadInTheCompleteOrder() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val review = client.reviewQueue()
        assertTrue(review.roster.mayChange)
        assertEquals(4, review.roster.rows.size)
        assertEquals(null, review.roster.rows.first().torrent)
        val selected = review.roster.rows.last()
        var writes = 0
        val result = withContext(ClientOperationWriteBoundary { writes++ }) {
            client.moveInWaitingQueue(review, selected, Aria2QueueMove.EARLIER)
        }
        assertTrue(result is ClientOperationOutcome.Verified)
        assertEquals(1, writes)
        assertEquals(listOf(selected.gid to 2), fixture.requests)
        assertEquals(listOf(1, 2, 4, 3).map { Fixture.gid(it) }, client.reviewQueue().roster.rows.map { it.gid })
    }

    @Test fun staleGidAndOtherClientReviewRefuseBeforeTheWriteBoundary() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val review = client.reviewQueue()
        val selected = review.roster.rows.last()
        assertTrue(client.moveInWaitingQueue(review, selected, Aria2QueueMove.FRONT) is ClientOperationOutcome.Refused)
        withContext(ClientOperationWriteBoundary { error("Stale GID must not reach the write boundary") }) {
            assertTrue(fixture.client().moveInWaitingQueue(review, selected, Aria2QueueMove.FRONT) is ClientOperationOutcome.Refused)
            fixture.changedSelected = true
            assertTrue(client.moveInWaitingQueue(review, selected, Aria2QueueMove.FRONT) is ClientOperationOutcome.Refused)
        }
        assertTrue(fixture.requests.isEmpty())
    }

    @Test fun stableActiveSeedsAndDownloadsStayOutsideOneWaitingMove(): Unit = runBlocking {
        for (scenario in listOf("stable", "partial", "overlap", "restart", "replacement", "after")) {
            val fixture = Fixture(active = 1).apply {
                seed = if (scenario == "overlap") 2 else 7
                partial = scenario == "partial"
                driftAfterMove = scenario == "after"
            }
            val client = fixture.client()
            val review = client.reviewQueue()
            if (scenario == "restart") fixture.session = "b".repeat(40)
            if (scenario == "replacement") fixture.seed = 9
            var boundaries = 0
            val outcome = withContext(ClientOperationWriteBoundary { boundaries++ }) {
                client.moveInWaitingQueue(review, review.roster.rows.last(), 2)
            }
            when (scenario) {
                "stable", "partial" -> assertTrue(scenario, outcome is ClientOperationOutcome.Verified)
                "after" -> assertTrue(outcome is ClientOperationOutcome.Pending)
                else -> assertTrue(outcome is ClientOperationOutcome.Refused)
            }
            assertEquals(if (scenario in listOf("stable", "partial", "after")) 1 else 0, boundaries)
            assertEquals(boundaries, fixture.requests.size)
        }
    }

    @Test fun unconfirmedActiveJobsAndIncompleteMembershipPreventWrites() = runBlocking {
        for (fixture in listOf(Fixture(active = 1))) {
            val client = fixture.client()
            val review = client.reviewQueue()
            val result = withContext(ClientOperationWriteBoundary { error("Ineligible queue must not dispatch") }) {
                client.moveInWaitingQueue(review, review.roster.rows.last(), Aria2QueueMove.EARLIER)
            }
            assertTrue(result is ClientOperationOutcome.Refused)
            assertTrue(fixture.requests.isEmpty())
        }
        val short = Fixture(falsifyCount = true).client()
        assertTrue(runCatching { short.reviewQueue() }.exceptionOrNull() is IOException)
    }

    @Test fun aWaitingJobNeedNotBePausedBeforeAMove() = runBlocking {
        val fixture = Fixture(bystanderPaused = false)
        val client = fixture.client()
        val review = client.reviewQueue()
        assertTrue(review.roster.startsByItself)
        val result = withContext(ClientOperationWriteBoundary {}) {
            client.moveInWaitingQueue(review, review.roster.rows.last(), Aria2QueueMove.EARLIER)
        }
        assertTrue("$result", result is ClientOperationOutcome.Verified)
        assertEquals(1, fixture.requests.size)
    }

    @Test fun lostAcknowledgementOrBystanderDriftIsNeverBlindlyRepeated() = runBlocking {
        for (loseReply in listOf(false, true)) {
            val fixture = Fixture(loseReply = loseReply, bystanderDrift = !loseReply)
            val client = fixture.client()
            val review = client.reviewQueue()
            val selected = review.roster.rows.last()
            val result = withContext(ClientOperationWriteBoundary {}) {
                client.moveInWaitingQueue(review, selected, Aria2QueueMove.FRONT)
            }
            if (loseReply) assertTrue(result is ClientOperationOutcome.Uncertain)
            else assertTrue(result is ClientOperationOutcome.Pending)
            assertEquals(listOf(selected.gid to 0), fixture.requests)
        }
    }

    @Test fun numberedMoveUsesOneAbsoluteWriteAndKeepsOtherJobsInOrder() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val review = client.reviewQueue()
        val selected = review.roster.rows.last()
        var writes = 0
        withContext(ClientOperationWriteBoundary { writes++ }) {
            for (invalid in listOf(-1, 0, 4, 5, Int.MAX_VALUE)) {
                assertTrue(client.moveInWaitingQueue(review, selected, invalid) is ClientOperationOutcome.Refused)
            }
            assertTrue(client.moveInWaitingQueue(review, selected, 2) is ClientOperationOutcome.Verified)
            assertTrue(client.moveInWaitingQueue(review, selected, 3) is ClientOperationOutcome.Refused)
        }
        assertEquals(1, writes)
        assertEquals(listOf(selected.gid to 1), fixture.requests)
        assertEquals(listOf(1, 4, 2, 3).map { Fixture.gid(it) }, client.reviewQueue().roster.rows.map { it.gid })
    }

    @Test fun queueSearchKeepsAbsolutePositionsAcrossPages() {
        val labels = (1..18).map { if (it == 2 || it == 17) "Item ABC" else "Other" }
        assertEquals(listOf(2, 17), io.github.gamesbyian.chunks.queuePositions(labels, " abc "))
        assertTrue(io.github.gamesbyian.chunks.queuePositions(labels, "missing").isEmpty())
    }

    private class Fixture(val active: Int = 0, val bystanderPaused: Boolean = true, val falsifyCount: Boolean = false,
        val loseReply: Boolean = false, val bystanderDrift: Boolean = false) {
        private val order = mutableListOf(1, 2, 3, 4)
        val requests = mutableListOf<Pair<String, Int>>()
        var changedSelected = false
        var seed = 0
        var session = "a".repeat(40)
        var partial = false
        var driftAfterMove = false

        fun client() = Aria2Rpc("https://example.invalid/jsonrpc", "ephemeral", Aria2Rpc.Wire { _, bytes ->
            val request = JSONObject(bytes.decodeToString())
            val params = request.getJSONArray("params")
            val body = JSONObject().put("id", request.getString("id")).put("jsonrpc", "2.0")
            val method = request.getString("method")
            if (params.length() == 0) {
                assertEquals("aria2.getVersion", method)
                body.put("error", JSONObject().put("code", 1).put("message", "Unauthorized"))
            } else {
                assertEquals("token:ephemeral", params.getString(0))
                val result: Any = when (method) {
                    "aria2.getVersion" -> JSONObject("""{"version":"1.37.0","enabledFeatures":["BitTorrent"]}""")
                    "aria2.getGlobalStat" -> JSONObject().put("numActive", "$active")
                        .put("numWaiting", if (falsifyCount) "5" else "4").put("numStopped", "0")
                    "aria2.getSessionInfo" -> JSONObject().put("sessionId", session)
                    "aria2.tellActive" -> JSONArray().apply {
                        if (seed != 0) put(row(if (driftAfterMove && requests.isNotEmpty()) 8 else seed)
                            .put("status", "active").put("seeder", "true")
                            .put("completedLength", if (partial) "99" else "100")
                            .put("uploadLength", requests.size.toString()))
                    }
                    "aria2.tellWaiting" -> JSONArray(order.map(::row))
                    "aria2.tellStatus" -> row(params.getString(1).toInt()).apply {
                        if (changedSelected) put("infoHash", "f".repeat(40))
                    }
                    "aria2.changePosition" -> {
                        assertEquals("POS_SET", params.getString(3))
                        val selected = params.getString(1)
                        val target = params.getInt(2)
                        requests += selected to target
                        val item = selected.toInt()
                        order.remove(item)
                        order.add(target, item)
                        if (loseReply) throw IOException("Fixture lost write reply")
                        target
                    }
                    else -> error("Unreviewed fixture request")
                }
                body.put("result", result)
            }
            Aria2Rpc.Reply(200, body.toString())
        })

        private fun row(index: Int) = JSONObject().apply {
            put("gid", gid(index)).put("status", if (index == 1 && !bystanderPaused) "waiting" else "paused")
            put("dir", "/fixture/safe").put("totalLength", "100").put("completedLength", "0")
            put("downloadSpeed", "0").put("uploadSpeed", "0")
            put("uploadLength", if (index == 1 && bystanderDrift && requests.isNotEmpty()) "1" else "0")
            if (index > 1) {
                put("infoHash", index.toString().repeat(40))
                put("bittorrent", JSONObject().put("info", JSONObject().put("name", "Fixture $index")))
            }
        }

        companion object {
            fun gid(index: Int) = index.toString().padStart(16, '0')
        }
    }
}
