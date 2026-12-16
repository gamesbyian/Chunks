package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.*
import kotlinx.coroutines.runBlocking
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class QBittorrentMagnetTest {
    private val v2 = "bc".repeat(32)
    private val v1 = "ad".repeat(20)
    private val pure = "magnet:?xt=urn:btmh:1220$v2"
    private val hybrid = "$pure&xt=urn:btih:$v1&dn=a%20b&tr=https%3A%2F%2Fexample.invalid%2Fa"
    private val endpoint = "https://example.invalid/"
    @Test fun offlineReviewChecksEveryTopicAndOnlySendsTheMagnetsTrackers() {
        for (paired in listOf(false, true)) {
            val input = TorrentMetainfoBuilder.Request("sample.bin", listOf(
                TorrentMetainfoBuilder.Entry(listOf("sample.bin"), 32768) { ByteArray(32768).inputStream() }
            ), trackerTiers = listOf(listOf("https://ignored.invalid/secret")), pieceLength = 16384, hybrid = paired)
            val document = TorrentMetainfoBuilder.buildForShare(input, v2Only = !paired).torrent
            val before = document.copyOf()
            val id = TorrentMetainfoReader.inspectV2(document).identity
            val topic = "magnet:?xt=urn:btmh:1220${id.v2}"
            val uri = topic + (id.v1?.let { "&xt=urn:btih:$it" } ?: "") + "&tr=https%3A%2F%2Fallowed.invalid%2Fa"
            val checked = requireNotNull(QBittorrentMagnet.matchPublicDocument(uri, document))
            assertEquals(id, TorrentMetainfoReader.inspectV2(checked).identity)
            assertTrue(checked.decodeToString().contains("https://allowed.invalid/a"))
            assertFalse(checked.decodeToString().contains("ignored.invalid"))
            assertArrayEquals(before, document)
            assertNull(QBittorrentMagnet.matchPublicDocument("$topic&xt=urn:btih:$v1", document))
            assertNull(QBittorrentMagnet.matchPublicDocument(pure, document))
            assertNull(QBittorrentMagnet.matchPublicDocument("$uri&so=0", document))
            val hidden = TorrentMetainfoBuilder.buildForShare(input.copy(private = true), v2Only = !paired).torrent
            val secret = TorrentMetainfoReader.inspectV2(hidden).identity
            assertNull(QBittorrentMagnet.matchPublicDocument("magnet:?xt=urn:btmh:1220${secret.v2}", hidden))
        }
    }

    @Test fun aDocumentNeedsAnExactStoppedExportAndNormalFilesEvenDuringRecovery() = runBlocking {
        val bytes = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("sample.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("sample.bin"), 32768) { ByteArray(32768).inputStream() }
        ), pieceLength = 16384), v2Only = true).torrent
        val id = TorrentMetainfoReader.inspectV2(bytes).identity
        val locator = requireNotNull(id.v2).take(40)
        val owner = RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, endpoint, "alice")
        val claims = """"infohash_v1":"","infohash_v2":"${id.v2}","total_size":32768,"save_path":"/data","download_path":"""""
        for (scenario in listOf("ok", "temp", "extra", "lost", "wrongPath", "skip", "noMetadata")) {
            val original = if (scenario == "extra") bytes.dropLast(1).toByteArray() +
                "8:rtorrentdee".toByteArray() else bytes.copyOf()
            val source = UniversalAddSource.protocolDefinition(original, id)
            original.fill(0)
            val intent = UniversalAddIntent(source, UniversalAddTarget.ProtocolClient(owner),
                UniversalAddPlace.RemoteCustom("/data"), startWhenAdded = false, allowArtwork = true)
            val coordinator = UniversalAddCoordinator()
            val ticket = requireNotNull(UniversalAddAdmission.authorize(coordinator, intent,
                EnvironmentCapabilities.unprobed(owner), EnvironmentAvailability.LIVE,
                acquireMutationGate = { true }, submittedAtEpochMillis = 1000L).ticket)
            var writes = 0
            var exports = 0
            val client = QBittorrentClient(RemoteCredentials(endpoint, "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok("v5.1.0")
                        "app/preferences" -> ok("""{"temp_path_enabled":${scenario == "temp"}}""")
                        "torrents/info" -> {
                            val path = if (scenario == "wrongPath") "/other" else "/data"
                            if (writes == 0) ok("[]") else ok("""[{"hash":"$locator",$claims,"state":"stoppedDL",
                                "size":32768,"content_path":"$path/sample.bin","added_on":42}]""")
                        }
                        "torrents/properties" -> ok("""{$claims,"pieces_num":2,"piece_size":16384}""")
                        "torrents/export" -> {
                            exports++
                            if (scenario == "noMetadata") QBittorrentReadOnlyRpc.Response(409, "")
                            else ok("").copy(raw = bytes)
                        }
                        "torrents/files" -> ok("""[{"index":0,"name":"sample.bin","size":32768,
                            "piece_range":[0,1],"priority":${if (scenario == "skip") 0 else 1}}]""")
                        "torrents/add" -> {
                            val body = requireNotNull(call.body).toString(Charsets.ISO_8859_1)
                            assertTrue(body.contains(bytes.toString(Charsets.ISO_8859_1)))
                            assertTrue(body.contains("name=\"stopped\"\r\n\r\ntrue"))
                            writes++
                            if (scenario == "lost") throw IOException("lost")
                            ok("Ok.")
                        }
                        else -> error("Unexpected call")
                    }
                })
            UniversalAddLifecycle.run(coordinator, ticket, QBittorrentMagnetExecutor(client, intent, { true }) { true })
            if (scenario == "ok") {
                assertEquals(UniversalAddCoordinator.Phase.VERIFIED, coordinator.phase)
                assertEquals(2, exports)
            } else if (scenario in setOf("temp", "extra")) {
                assertNull(coordinator.retainedTicket)
            } else {
                val observer = ProtocolAddObserver(client)
                val prior = exports
                assertNull(UniversalAddLifecycle.recheck(coordinator, observer))
                assertEquals(prior, exports)
                val read = withContext(RemoteWriteOwnerFence { true }) { UniversalAddLifecycle.recheck(coordinator, observer) }
                if (scenario == "lost") assertEquals(UniversalAddCoordinator.Readback.EXACT_SESSION_CONFIRMED, read)
                else assertNull(read)
            }
            assertEquals(scenario, if (scenario in setOf("temp", "extra")) 0 else 1, writes)
        }
    }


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
        for (scenario in listOf("resolved", "pendingPair", "lookup", "enriched", "unready", "queue", "trackers", "feed", "lookup53", "ok", "appearing", "disappeared", "lostChecking", "lost", "duplicate", "alias", "refused", "forbidden", "postAuth", "folder", "start", "owner",
                "revoked", "artwork", "default", "changed", "wrongReply")) {
            val lookup = scenario in setOf("lookup", "enriched", "unready", "queue", "trackers", "feed", "lookup53")
            val target = if (scenario == "owner") EnvironmentId("other") else owner
            val link = if (scenario in setOf("resolved", "pendingPair", "enriched")) pure else hybrid
            val intent = UniversalAddIntent(UniversalAddSource.protocolMagnet(link, requireNotNull(QBittorrentMagnet.parse(link)), stopOnMetadata = lookup),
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
                        "app/version" -> ok(if (lookup && scenario != "lookup53") "v5.1.0" else "v5.3.1")
                        "app/preferences" -> ok("""{"queueing_enabled":${scenario == "queue"},"add_trackers_enabled":${scenario == "trackers"},"add_trackers_from_url_enabled":${scenario == "feed"},"temp_path_enabled":false}""")
                        "app/defaultSavePath" -> ok(if (scenario == "default") "/data " else "/data")
                        "torrents/info" -> {
                            assertNull(call.url.query)
                            reads++
                            if (scenario == "postAuth" && writes > 0) return@Wire QBittorrentReadOnlyRpc.Response(403, "")
                            if (scenario == "revoked" && reads == 4) current = false
                            val state = if (scenario == "appearing" && reads == 6 || scenario == "lostChecking" && reads in 5..6) "checkingResumeData" else "stoppedDL"
                            val folder = if (scenario == "folder") "/elsewhere" else "/data"
                            val added = if (scenario == "changed" && reads == 6) 43 else 42
                            when {
                                scenario == "appearing" && reads == 5 -> ok("[]")
                                scenario == "disappeared" && reads == 6 -> ok("[]")
                                scenario == "lostChecking" && reads == 7 -> ok("[]")
                                scenario == "alias" -> ok("""[{"hash":"$v1","state":"stoppedDL"}]""")
                                writes == 0 && scenario != "duplicate" -> ok("[]")
                                else -> ok("""[{"hash":"${v2.take(40)}","infohash_v1":"$v1","infohash_v2":"$v2",
                                    "state":"$state","save_path":"$folder","added_on":$added,"size":123,"completed":0,"total_size":${if (scenario in setOf("resolved", "lookup", "lookup53", "enriched")) 123 else -1}}]""")
                            }
                        }
                        "torrents/add" -> {
                            assertEquals("POST", call.method)
                            val form = requireNotNull(call.body).decodeToString()
                            assertEquals(link, java.net.URLDecoder.decode(form.substringBefore('&').removePrefix("urls="), "UTF-8"))
                            if (lookup) assertTrue(form.endsWith("&savepath=%2Fdata&autoTMM=false&stopped=false&stopCondition=MetadataReceived"))
                            else assertTrue(form.endsWith("&savepath=%2Fdata&autoTMM=false&stopped=true&paused=true"))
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
                "resolved" -> {
                    assertEquals(UniversalAddCoordinator.Phase.READBACK_REQUIRED, coordinator.phase)
                    assertEquals(UniversalAddCoordinator.Readback.EXACT_SESSION_CONFIRMED,
                        UniversalAddLifecycle.recheck(coordinator, ProtocolAddObserver(client)))
                    assertEquals(id, coordinator.receiptIdentity)
                    assertEquals(UniversalAddCoordinator.Phase.SESSION_CONFIRMED, coordinator.phase)
                    val changed = UniversalAddCoordinator.ExactSessionObservation(owner, v2, System.currentTimeMillis() + 1000,
                        registered = true, reviewedPlaceVerified = true, started = false, newRegistrationVerified = false,
                        verifiedV2Identity = TorrentIdentity(null, v2))
                    assertEquals(UniversalAddCoordinator.Readback.OBSERVED_UNVERIFIED,
                        coordinator.reconcileExactSession(ticket, changed))
                }
                "pendingPair", "unready" -> {
                    assertEquals(UniversalAddCoordinator.Phase.READBACK_REQUIRED, coordinator.phase)
                    assertNull(UniversalAddLifecycle.recheck(coordinator, ProtocolAddObserver(client)))
                }
                "lookup", "lookup53", "enriched", "ok", "appearing" -> {
                    assertEquals(UniversalAddCoordinator.Phase.VERIFIED, coordinator.phase)
                    assertEquals(id, coordinator.receiptIdentity)
                    assertEquals(v2, ticket.intent.source.expectedInfoHash)
                }
                "lost", "changed", "wrongReply", "disappeared", "lostChecking" -> {
                    assertEquals(UniversalAddCoordinator.Phase.READBACK_REQUIRED, coordinator.phase)
                    assertEquals(scenario, UniversalAddCoordinator.Readback.EXACT_SESSION_CONFIRMED,
                        UniversalAddLifecycle.recheck(coordinator, ProtocolAddObserver(client)))
                }
                "folder", "postAuth" -> assertTrue(coordinator.phase in UniversalAddLifecycle.UNRESOLVED)
                else -> assertNull(scenario, coordinator.retainedTicket)
            }
            assertEquals(scenario, if (scenario in setOf("resolved", "pendingPair", "lookup", "lookup53", "enriched", "unready", "ok", "appearing", "disappeared", "lostChecking", "lost", "refused", "forbidden", "postAuth", "folder", "changed", "wrongReply")) 1 else 0, writes)
        }
    }
}
