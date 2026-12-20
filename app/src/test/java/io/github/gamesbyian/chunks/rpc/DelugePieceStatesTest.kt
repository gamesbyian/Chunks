package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DelugePieceStatesTest {
    private val hash = "c7".repeat(20)
    private val host = "exclusive-fixture"

    private fun report(state: String, pieces: List<Int>?, bytes: Int) = JSONObject()
        .put("hash", hash).put("state", state).put("num_pieces", 5).put("piece_length", 16_384)
        .put("total_size", 67_536).put("time_added", 1700000000).put("download_location", "/test/partial")
        .put("pieces", pieces?.let(::JSONArray) ?: JSONObject.NULL).put("total_done", bytes)

    @Test fun checkedPiecesInProgressAndAvailablePeersStayDistinct() {
        val row = report("Downloading", listOf(3, 2, 1, 1, 0), 16_900)
        val map = requireNotNull(DelugePieceStates.read(row, hash)?.map(row))
        assertEquals(listOf(1, 0, 0, 0, 0), map.ranges.map { it.downloaded })
        assertEquals(listOf(0, 1, 0, 0, 0), map.ranges.map { it.inProgress })
        assertEquals(listOf(0, 0, 1, 1, 0), map.ranges.map { it.availableNotDownloaded })
        assertEquals(listOf(0, 0, 0, 0, 1), map.ranges.map { it.notDownloaded - it.availableNotDownloaded })
        assertTrue(runCatching { ReportedPieceMap.group(1) { 3 } }.isFailure)
    }

    @Test fun stoppedShortTailIsCheckedAndAnOmittedOrUncorroboratedMapStaysUnavailable() {
        val paused = report("Paused", listOf(3, 0, 0, 0, 3), 18_384)
        val reading = requireNotNull(DelugePieceStates.read(paused, hash))
        assertEquals(listOf(1, 0, 0, 0, 1), reading.map(paused)?.ranges?.map { it.downloaded })
        assertNull(reading.map(report("Paused", null, 67_536)))
        assertNull(reading.map(report("Paused", listOf(3, 0, 0, 0, 3), 32_768)))
        assertNull(reading.map(report("Paused", listOf(3, 2, 0, 0, 3), 18_384)))
        assertNull(reading.map(report("Paused", listOf(3, 4, 0, 0, 3), 18_384)))
        assertNull(reading.map(report("Paused", listOf(3, 0, 0, 3), 18_384)))
        assertNull(DelugePieceStates.read(paused, "b".repeat(40)))
    }

    @Test fun onlyTheAuthenticatedExactV1RegistrationSuppliesAReport() = runBlocking {
        val valid = Wire()
        assertEquals(1, client(valid).readPieceMap(hash, DelugePieceStates.VERSION)?.ranges?.sumOf { it.downloaded })
        assertEquals(listOf("core.get_torrent_status", "core.get_magnet_uri", "core.get_torrent_status", "core.get_torrent_status"),
            valid.calls.filter { it.startsWith("core.") })
        val changedHost = Wire(hostChanged = true)
        val interrupted = runCatching { client(changedHost).readPieceMap(hash, DelugePieceStates.VERSION) }
        assertTrue(interrupted.exceptionOrNull() is IOException)
        val changedRegistration = Wire(registrationChanged = true)
        assertNull(client(changedRegistration).readPieceMap(hash, DelugePieceStates.VERSION))
        val hybrid = Wire(hybrid = true)
        assertNull(client(hybrid).readPieceMap(hash, DelugePieceStates.VERSION))
        assertEquals(1, hybrid.calls.count { it == "core.get_torrent_status" })
        val shared = Wire(sharedHost = true)
        assertNull(client(shared).readPieceMap(hash, DelugePieceStates.VERSION))
        assertFalse(shared.calls.any { it.startsWith("core.") })
    }

    @Test fun olderBuildSupportsLiveAndPausedWithExactVersion(): Unit = runBlocking {
        val version = "2.1.2.dev0"
        val valid = client(Wire(version = version, paused = true)).readPieceMap(hash, version)
        assertEquals(listOf(1, 0, 0, 0, 1), valid?.ranges?.map { it.downloaded })
        val active = requireNotNull(client(Wire(version = version)).readPieceMap(hash, version))
        assertEquals(listOf(0, 1, 0, 0, 0), active.ranges.map { it.inProgress })
        assertEquals(listOf(0, 0, 1, 1, 0), active.ranges.map { it.availableNotDownloaded })
        assertNull(client(Wire(version = version, registrationChanged = true)).readPieceMap(hash, version))
        assertNull(client(Wire(version = version, hybrid = true)).readPieceMap(hash, version))
        assertNull(client(Wire(paused = true)).readPieceMap(hash, version))
    }

    private fun client(wire: Wire) = DelugeClient(RemoteCredentials("https://piece-observation.invalid/json", "", "fixture-key"),
        host, wire)

    private inner class Wire(
        val hostChanged: Boolean = false, val registrationChanged: Boolean = false, val hybrid: Boolean = false,
        val sharedHost: Boolean = false, val version: String = DelugePieceStates.VERSION, val paused: Boolean = false
    ) : DelugeReadOnlyRpc.Wire {
        val calls = mutableListOf<String>()
        private var statusReads = 0

        override suspend fun exchange(request: DelugeReadOnlyRpc.Request): DelugeReadOnlyRpc.Response {
            val rpc = JSONObject(request.body.toString(Charsets.UTF_8))
            val id = rpc.getInt("id")
            val method = rpc.getString("method")
            val args = rpc.getJSONArray("params")
            calls += method
            fun result(value: Any) = DelugeReadOnlyRpc.Response(200,
                JSONObject().put("id", id).put("error", JSONObject.NULL).put("result", value).toString())
            return when (method) {
                "auth.login" -> DelugeReadOnlyRpc.Response(200, """{"id":1,"error":null,"result":true}""",
                    mapOf("Set-Cookie" to listOf("_session_id=piece-fixture; Path=/")))
                "web.get_hosts" -> result(JSONArray().put(JSONArray(listOf(host, "127.0.0.1", 58946, "fixture"))).apply {
                    if (sharedHost) put(JSONArray(listOf("other", "127.0.0.1", 58947, "other fixture")))
                })
                "web.get_host_status" -> result(JSONArray(listOf(host,
                    if (hostChanged && statusReads >= 3) "Online" else "Connected", version)))
                "daemon.get_method_list" -> result(JSONArray(listOf("core.get_magnet_uri", "core.get_torrent_status")))
                "core.get_magnet_uri" -> {
                    assertEquals(hash, args.getString(0))
                    val prefix = "magnet:?xt=urn:btih:$hash"
                    result(if (hybrid) "$prefix&xt=urn:btmh:1220${"d".repeat(64)}" else prefix)
                }
                "core.get_torrent_status" -> {
                    assertEquals(hash, args.getString(0))
                    assertTrue(request.searchBounded)
                    val fields = args.getJSONArray(1)
                    assertEquals(listOf(false, true, false)[statusReads], (0 until fields.length()).any { fields.getString(it) == "pieces" })
                    statusReads++
                    val row = if (paused) report("Paused", listOf(3, 0, 0, 0, 3), 18_384)
                        else report("Downloading", listOf(3, 2, 1, 1, 0), 16_901)
                    result(row.apply {
                        if (registrationChanged && statusReads == 3) put("time_added", 1700000005)
                    })
                }
                else -> error("Unexpected diagnostic RPC")
            }
        }
    }
}
