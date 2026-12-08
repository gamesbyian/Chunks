package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Aria2ReadOnlyRpcTest {
    private val endpoint = "https://example.invalid/jsonrpc"
    private val secret = "fixture-test-secret"
    private val gid = "a123000000000001"
    private val hash = "1234567890".repeat(4)

    private fun job(gid: String, state: String, torrent: Boolean): JSONObject =
        JSONObject().put("gid", gid).put("status", state).apply {
            if (torrent) {
                put("infoHash", hash)
                put("bittorrent", JSONObject().put("info", JSONObject().put("name", "Fixture café"))
                    .put("announceList", JSONArray(listOf("https://example.invalid/tracker-key"))))
                put("seeder", "false")
                put("dir", "/fixture")
                put("totalLength", "32768")
                put("completedLength", "0")
                put("uploadLength", "0")
                put("downloadSpeed", "0")
                put("uploadSpeed", "0")
            }
        }

    private class Fixture(
        private val torrent: JSONObject,
        private val other: JSONObject,
        private val authorizeAnonymous: Boolean = false,
        private val afterCount: String = "2",
        private val otherFirst: Boolean = false,
        private val waitingReadback: List<JSONObject>? = null
    ) {
        val methods = mutableListOf<String>()
        val ids = mutableSetOf<String>()
        var statsReads = 0
        private var waitingReads = 0
        val wire = Aria2ReadOnlyRpc.Wire { _, bytes ->
            val request = JSONObject(bytes.decodeToString())
            val id = request.getString("id")
            assertTrue(ids.add(id))
            assertEquals("2.0", request.getString("jsonrpc"))
            val method = request.getString("method")
            methods += method
            val params = request.getJSONArray("params")
            val reply = JSONObject().put("jsonrpc", "2.0").put("id", id)
            val hasToken = params.opt(0) == "token:fixture-test-secret"
            if (!hasToken && !authorizeAnonymous) {
                assertEquals("aria2.getVersion", method)
                assertEquals(0, params.length())
                Aria2ReadOnlyRpc.Reply(400, reply.put("error", JSONObject().put("code", 1)
                    .put("message", "Unauthorized")).toString())
            } else {
                val result = when (method) {
                    "aria2.getVersion" -> JSONObject().put("version", "1.37.0")
                        .put("enabledFeatures", JSONArray(listOf("BitTorrent")))
                    "aria2.getGlobalStat" -> JSONObject().put("numActive", "0").put("numStopped", "0")
                        .put("numWaiting", if (statsReads++ == 0) "2" else afterCount)
                    "aria2.tellActive", "aria2.tellStopped" -> JSONArray()
                    "aria2.tellWaiting" -> {
                        assertEquals(0, params.getInt(1))
                        assertEquals(513, params.getInt(2))
                        assertFalse(params.getJSONArray(3).toString().contains("files"))
                        val first = if (otherFirst) listOf(other, torrent) else listOf(torrent, other)
                        JSONArray(if (waitingReads++ == 0) first else waitingReadback ?: first)
                    }
                    else -> error("The reader issued a write")
                }
                Aria2ReadOnlyRpc.Reply(200, reply.put("result", result).toString())
            }
        }
    }

    @Test fun authenticatedReadPreservesTorrentIdentityAndCountsOtherDownloads(): Unit = runBlocking {
        val fixture = Fixture(job(gid, "paused", true), job("b123000000000001", "waiting", false))
        val snapshot = Aria2ReadOnlyRpc(endpoint, secret, fixture.wire).inspect()
        val torrent = snapshot.torrents.single()
        assertEquals(gid, torrent.gid)
        assertEquals(hash, torrent.infoHash)
        assertEquals("Fixture café", torrent.name)
        assertEquals("/fixture", torrent.reportedDirectory)
        assertEquals(Aria2ReadOnlyRpc.State.PAUSED, torrent.state)
        assertEquals(32768L, torrent.totalBytes ?: -1L)
        assertFalse(torrent.toString().contains("Fixture"))
        assertEquals(1, snapshot.nonTorrentCount)
        assertEquals(2, snapshot.waitingCount)
        assertEquals(1, torrent.waitingPosition)
        assertEquals(listOf("aria2.getVersion", "aria2.getVersion", "aria2.getGlobalStat",
            "aria2.tellActive", "aria2.tellWaiting", "aria2.tellStopped", "aria2.getGlobalStat", "aria2.tellWaiting"), fixture.methods)
    }

    @Test fun waitingPositionIncludesOtherDownloadsInNativeOrder(): Unit = runBlocking {
        val fixture = Fixture(job(gid, "paused", true), job("b123000000000001", "paused", false), otherFirst = true)
        val snapshot = Aria2ReadOnlyRpc(endpoint, secret, fixture.wire).inspect()
        assertEquals(2, snapshot.waitingCount)
        assertEquals(2, snapshot.torrents.single().waitingPosition)
        assertEquals(1, snapshot.nonTorrentCount)
    }

    @Test fun rejectsAnOpenEndpointMixedIdentityAndChangingCounts(): Unit = runBlocking {
        val torrent = job(gid, "paused", true)
        val ordinary = job("b123000000000001", "waiting", false)
        for (fixture in listOf(
            Fixture(torrent, ordinary, authorizeAnonymous = true),
            Fixture(torrent, job(gid, "waiting", false)),
            Fixture(torrent, ordinary, afterCount = "1"),
            Fixture(torrent, job("c123000000000001", "paused", true)),
            Fixture(job(gid, "paused", true).put("completedLength", 0), ordinary)
        )) {
            try {
                Aria2ReadOnlyRpc(endpoint, secret, fixture.wire).inspect()
                fail("Malformed, ambiguous or unauthorized inventory must not be published")
            } catch (_: IOException) { }
        }
    }

    @Test fun rejectsSameCountReorderOrReplacementBeforeReportingPositions(): Unit = runBlocking {
        val torrent = job(gid, "paused", true)
        val ordinary = job("b123000000000001", "waiting", false)
        val replacement = job(gid, "paused", true).put("infoHash", "cb".repeat(20))
        for (readback in listOf(listOf(ordinary, torrent), listOf(replacement, ordinary))) {
            val fixture = Fixture(torrent, ordinary, waitingReadback = readback)
            val error = runCatching { Aria2ReadOnlyRpc(endpoint, secret, fixture.wire).inspect() }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(2, fixture.statsReads)
        }
    }

    @Test fun unallocatedPausedRegistrationKeepsTotalUnknown(): Unit = runBlocking {
        val pending = job(gid, "paused", true).put("totalLength", "0")
        val fixture = Fixture(pending, job("b123000000000001", "waiting", false))
        val observed = Aria2ReadOnlyRpc(endpoint, secret, fixture.wire).inspect().torrents.single()
        assertNull(observed.totalBytes)
        assertEquals(0L, observed.completedBytes)
    }

    @Test fun validatesEndpointBeforeSendingCredentials() {
        for (address in listOf("http://example.invalid/jsonrpc", "http://localhost/jsonrpc",
            "https://a:secret@example.invalid/jsonrpc", "https://example.invalid/jsonrpc?token=secret",
            "https://example.invalid/jsonrpc#detail", "https://example.invalid/other")) {
            try {
                Aria2ReadOnlyRpc(address, secret, Aria2ReadOnlyRpc.Wire { _, _ -> error("Unexpected access") })
                fail("Unreviewed endpoint accepted")
            } catch (_: IllegalArgumentException) { }
        }
    }
}
