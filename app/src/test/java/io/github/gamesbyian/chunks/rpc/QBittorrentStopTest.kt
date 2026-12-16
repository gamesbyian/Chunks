package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class QBittorrentStopTest {
    @Test fun oneStopRequiresTheReviewedDefinitionAndFreshRegistrationBeforeAndAfterDispatch() = runBlocking {
        val request = TorrentMetainfoBuilder.Request("sample.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("sample.bin"), 32768) { ByteArray(32768).inputStream() }
        ), pieceLength = 16384, hybrid = true)
        val bytes = TorrentMetainfoBuilder.buildForShare(request, v2Only = false).torrent
        val id = TorrentMetainfoReader.inspectV2(bytes).identity
        val expected = QBittorrentReportedIdentity(requireNotNull(id.v2).take(40), id, 42L, "/jobs")
        for (scenario in listOf("ok", "stale", "lost", "replaced", "folder", "version", "queue", "corrupt", "revoked", "queue-change", "locked")) {
            var writes = 0
            var boundaries = 0
            var reads = 0
            var settings = 0
            var exports = 0
            val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok(if (scenario == "version") "v5.0.0" else "v5.1.0")
                        "app/preferences" -> ok("""{"queueing_enabled":${scenario == "queue" || ++settings == 2 && scenario == "queue-change"},
                            "max_active_downloads":2,"max_active_uploads":3,"max_active_torrents":4}""")
                        "torrents/info" -> {
                            reads++
                            val replaced = scenario == "stale" && reads == 2 || scenario == "replaced" && writes > 0
                            val row = JSONObject().put("hash", expected.locator).put("infohash_v1", id.v1)
                                .put("infohash_v2", id.v2).put("added_on", if (replaced) 43 else 42)
                                .put("save_path", if (scenario == "folder") "/other" else expected.place)
                                .put("state", if (writes == 0) "stalledDL" else "stoppedDL")
                            ok(JSONArray().put(row).toString())
                        }
                        "torrents/export" -> {
                            exports++
                            assertEquals("hash=${expected.locator}", call.url.rawQuery)
                            ok("").copy(raw = if (scenario == "corrupt") byteArrayOf(1) else bytes)
                        }
                        "torrents/stop" -> {
                            assertEquals("POST", call.method)
                            assertEquals("hashes=${expected.locator}", requireNotNull(call.body).decodeToString())
                            assertEquals(1, boundaries)
                            writes++
                            if (scenario == "lost") throw IOException("lost")
                            ok("")
                        }
                        else -> error("Unexpected request")
                    }
                })
            val principal = io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(
                io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT, "https://example.invalid/", "alice")
            assertTrue(client.ownsProfile(principal.value))
            assertFalse(client.ownsProfile("a".repeat(64)))
            val outcome = try {
                withContext(RemoteWriteOwnerFence { scenario != "locked" || settings == 0 } + ClientOperationWriteBoundary {
                    if (scenario == "revoked") throw ClientRefusedException("revoked")
                    boundaries++
                }) { client.stopReported(expected) }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                assertEquals("locked", scenario)
                assertEquals(0, exports)
                assertEquals(0, writes)
                continue
            }
            assertEquals(expected.receiptHash, outcome.hash)
            when (scenario) {
                "ok" -> assertTrue(outcome is ClientOperationOutcome.Verified)
                "lost", "replaced" -> assertTrue(scenario, outcome is ClientOperationOutcome.Uncertain)
                else -> assertTrue(scenario, outcome is ClientOperationOutcome.Refused)
            }
            assertEquals(scenario, if (scenario in setOf("ok", "lost", "replaced")) 1 else 0, writes)
        }
    }
}
