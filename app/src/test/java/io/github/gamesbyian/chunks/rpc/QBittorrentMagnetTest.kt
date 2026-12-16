package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class QBittorrentMagnetTest {
    private val v2 = "bc".repeat(32)
    private val v1 = "ad".repeat(20)
    private val pure = "magnet:?xt=urn:btmh:1220$v2"
    private val hybrid = "$pure&xt=urn:btih:$v1&dn=a%20b&tr=https%3A%2F%2Fexample.invalid%2Fa"
    private val endpoint = "https://example.invalid/"

    @Test fun noExtraSourcesSelectionsLinesOrChangedFolderEncoding() {
        assertEquals(TorrentIdentity(null, v2), QBittorrentMagnet.parse(pure))
        assertEquals(TorrentIdentity(v1, v2), QBittorrentMagnet.parse(hybrid))
        for (extra in listOf("&so=1", "&xs=https://example.invalid", "&dn=x%0Amagnet:?", "&xt=urn:btmh:1220$v2"))
            assertNull(QBittorrentMagnet.parse(pure + extra))
        for (path in listOf("/d ", "/a/../b", "/d\uD800")) assertFalse(QBittorrentMagnet.validFolder(path))
    }

    @Test fun fullTopicsBindAdmissionRegistrationAndReadOnlyRecovery() = runBlocking {
        val owner = RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, endpoint, "alice")
        val id = requireNotNull(QBittorrentMagnet.parse(hybrid))
        for (scenario in listOf("ok", "lost", "duplicate", "alias", "refused", "forbidden", "postAuth", "folder", "start", "owner",
                "revoked", "artwork", "default", "changed", "wrongReply")) {
            val target = if (scenario == "owner") EnvironmentId("other") else owner
            val intent = UniversalAddIntent(UniversalAddSource.protocolMagnet(hybrid, id),
                UniversalAddTarget.ProtocolClient(target), UniversalAddPlace.RemoteDefault("/data"),
                startWhenAdded = scenario == "start", allowArtwork = false)
            val coordinator = UniversalAddCoordinator()
            val ticket = requireNotNull(UniversalAddAdmission.authorize(coordinator, intent,
                EnvironmentCapabilities.unprobed(target), EnvironmentAvailability.LIVE,
                acquireMutationGate = { true }, submittedAtEpochMillis = 1000L).ticket)
            var writes = 0
            var current = true
            var reads = 0
            val client = QBittorrentClient(RemoteCredentials(endpoint, "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok("v5.3.1")
                        "app/defaultSavePath" -> ok(if (scenario == "default") "/data " else "/data")
                        "torrents/info" -> {
                            assertNull(call.url.query)
                            reads++
                            if (scenario == "postAuth" && writes > 0) return@Wire QBittorrentReadOnlyRpc.Response(403, "")
                            if (scenario == "revoked" && reads == 4) current = false
                            val folder = if (scenario == "folder") "/elsewhere" else "/data"
                            val added = if (scenario == "changed" && reads == 6) 43 else 42
                            when {
                                scenario == "alias" -> ok("""[{"hash":"$v1","state":"stoppedDL"}]""")
                                writes == 0 && scenario != "duplicate" -> ok("[]")
                                else -> ok("""[{"hash":"${v2.take(40)}","infohash_v1":"$v1","infohash_v2":"$v2",
                                    "state":"stoppedDL","save_path":"$folder","added_on":$added,"total_size":-1}]""")
                            }
                        }
                        "torrents/add" -> {
                            assertEquals("POST", call.method)
                            val form = requireNotNull(call.body).decodeToString()
                            assertEquals(hybrid, java.net.URLDecoder.decode(form.substringBefore('&').removePrefix("urls="), "UTF-8"))
                            assertTrue(form.endsWith("&savepath=%2Fdata&autoTMM=false&stopped=true&paused=true"))
                            writes++
                            when (scenario) {
                                "lost" -> throw IOException("lost")
                                "refused" -> ok("Fails.")
                                "forbidden" -> QBittorrentReadOnlyRpc.Response(403, "")
                                "wrongReply" -> ok("""{"added_torrent_ids":["$v1"],"failure_count":0,"pending_count":0,"success_count":1}""")
                                else -> ok("Ok.")
                            }
                        }
                        else -> error("Unexpected call")
                    }
                })
            val executor = QBittorrentMagnetExecutor(client, intent, { current }) { scenario != "artwork" }
            val result = runCatching { UniversalAddLifecycle.run(coordinator, ticket, executor) }
            if (scenario != "revoked") result.getOrThrow()
            when (scenario) {
                "ok" -> {
                    assertEquals(UniversalAddCoordinator.Phase.VERIFIED, coordinator.phase)
                    assertEquals(id, coordinator.receiptIdentity)
                    assertEquals(v2, ticket.intent.source.expectedInfoHash)
                }
                "lost", "changed", "wrongReply" -> {
                    assertEquals(UniversalAddCoordinator.Phase.READBACK_REQUIRED, coordinator.phase)
                    assertEquals(UniversalAddCoordinator.Readback.EXACT_SESSION_CONFIRMED,
                        UniversalAddLifecycle.recheck(coordinator, ProtocolAddObserver(client)))
                }
                "folder", "postAuth" -> assertTrue(coordinator.phase in UniversalAddLifecycle.UNRESOLVED)
                else -> assertNull(scenario, coordinator.retainedTicket)
            }
            assertEquals(scenario, if (scenario in setOf("ok", "lost", "refused", "forbidden", "postAuth", "folder", "changed", "wrongReply")) 1 else 0, writes)
        }
    }
}
