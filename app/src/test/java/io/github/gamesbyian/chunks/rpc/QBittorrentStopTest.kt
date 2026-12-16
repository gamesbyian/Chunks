package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.QBittorrentClient.WantedPriority
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class QBittorrentStopTest {
    @Test fun bothLimitsRequireExactRegistrationCapAndSingleDispatch() = runBlocking {
        val bytes = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("sample.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("sample.bin"), 32768) { ByteArray(32768).inputStream() }
        ), pieceLength = 16384), v2Only = true).torrent
        val id = TorrentMetainfoReader.inspectV2(bytes).identity
        val job = QBittorrentReportedIdentity(requireNotNull(id.v2).take(40), id, 42L, "/jobs")
        for ((direction, readPath, writePath) in listOf(
            Triple(QBittorrentClient.CapDirection.DOWNLOAD, "torrents/downloadLimit", "torrents/setDownloadLimit"),
            Triple(QBittorrentClient.CapDirection.UPLOAD, "torrents/uploadLimit", "torrents/setUploadLimit")
        ))
        for (scenario in listOf("ok", "lost", "ignored", "stale", "changed", "relogin", "journal", "wrongKey", "started", "document")) {
            var writes = 0
            var reads = 0
            val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok("v5.3.1")
                        "torrents/info" -> {
                            val added = if (scenario == "changed" && reads == 2) 43 else 42
                            val state = if (scenario == "started" && reads == 2) "stalledDL" else "stoppedDL"
                            ok("""[{"hash":"${job.locator}","infohash_v1":"","infohash_v2":"${id.v2}",
                                "state":"$state","size":32768,"total_size":32768,"content_path":"/jobs/sample.bin",
                                "save_path":"/jobs","download_path":"","added_on":$added}]""")
                        }
                        "torrents/export" -> ok("").copy(raw = bytes)
                        "torrents/properties" -> ok("""{"infohash_v1":"","infohash_v2":"${id.v2}","total_size":32768,"save_path":"/jobs","download_path":"","pieces_num":2,"piece_size":16384}""")
                        "torrents/files" -> ok("""[{"index":0,"name":"sample.bin","size":32768,"piece_range":[0,1],"priority":1}]""")
                        readPath -> {
                            reads++
                            val value = when {
                                scenario == "stale" && reads == 2 -> 123
                                scenario in setOf("ok", "document") && writes > 0 -> 24576
                                else -> -1
                            }
                            val key = if (scenario == "wrongKey" && reads == 2) "a".repeat(40) else job.locator
                            if (scenario == "relogin" && reads == 2) QBittorrentReadOnlyRpc.Response(403, "")
                            else ok("""{"$key":$value}""")
                        }
                        writePath -> {
                            assertEquals("hashes=${job.locator}&limit=24576", requireNotNull(call.body).decodeToString())
                            writes++
                            if (scenario == "lost") throw IOException("lost")
                            ok("")
                        }
                        else -> error("Unexpected request")
                    }
                })
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {
                if (scenario == "journal") throw ClientRefusedException("journal")
            }) {
                val document = if (scenario in setOf("document", "started")) QBittorrentClient.RunDocument.check(job, bytes) else null
                val review = requireNotNull(client.reviewReportedCap(job, direction, document))
                assertEquals(0L, review.current)
                val result = review.apply(24576)
                when (scenario) {
                    "ok", "document" -> assertTrue(result is ClientOperationOutcome.Verified)
                    "lost" -> assertTrue(result is ClientOperationOutcome.Uncertain)
                    "ignored" -> assertTrue(result is ClientOperationOutcome.Pending)
                    else -> assertTrue(scenario, result is ClientOperationOutcome.Refused)
                }
                assertTrue(review.apply(24576) is ClientOperationOutcome.Refused)
            }
            assertEquals(scenario, if (scenario in setOf("ok", "lost", "ignored", "document")) 1 else 0, writes)
        }
    }

    @Test fun priorityChangeRechecksTheEntireStoppedRosterAndConsumesOneReview() = runBlocking {
        val bytes = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("sample.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("sample.bin"), 32768) { ByteArray(32768).inputStream() }
        ), pieceLength = 16384), v2Only = true).torrent
        val id = TorrentMetainfoReader.inspectV2(bytes).identity
        val job = QBittorrentReportedIdentity(requireNotNull(id.v2).take(40), id, 42L, "/jobs")
        val claims = """"infohash_v1":"","infohash_v2":"${id.v2}","total_size":32768,"save_path":"/jobs","download_path":"""""
        for (offline in listOf(false, true)) for (scenario in listOf("ok", "lost", "ignored", "stale", "maximum", "wrongHigh", "unknown", "journal", "running", "relogin")) {
            var writes = 0
            var reads = 0
            var expired = false
            val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok("v5.1.0")
                        "torrents/info" -> {
                            if (scenario == "relogin" && reads == 2 && !expired) {
                                expired = true
                                return@Wire QBittorrentReadOnlyRpc.Response(403, "")
                            }
                            val state = if (scenario == "running" && reads >= 4) "stalledDL" else "stoppedDL"
                            ok("""[{"hash":"${job.locator}",$claims,"state":"$state","size":32768,
                                "content_path":"/jobs/sample.bin","added_on":42}]""")
                        }
                        "torrents/properties" -> ok("""{$claims,"pieces_num":2,"piece_size":16384}""")
                        "torrents/export" -> ok("").copy(raw = bytes).also { assertFalse(offline) }
                        "torrents/files" -> {
                            reads++
                            val level = when {
                                scenario == "unknown" -> 3
                                scenario in setOf("maximum", "wrongHigh") -> if (writes == 0 || scenario == "wrongHigh") 6 else 7
                                scenario == "stale" && reads > 2 -> 6
                                scenario == "ok" && writes > 0 -> 6
                                else -> 1
                            }
                            ok("""[{"index":0,"name":"sample.bin","size":32768,"piece_range":[0,1],"priority":$level}]""")
                        }
                        "torrents/filePrio" -> {
                            assertEquals(4, reads)
                            assertEquals("POST", call.method)
                            assertEquals("hash=${job.locator}&id=0&priority=${if (scenario in setOf("maximum", "wrongHigh")) 7 else 6}", requireNotNull(call.body).decodeToString())
                            writes++
                            if (scenario == "lost") throw IOException("lost")
                            ok("")
                        }
                        else -> error("Unexpected request")
                    }
                })
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {
                if (scenario == "journal") throw ClientRefusedException("journal")
            }) {
                val review = client.reviewReportedPriorities(job, if (offline) QBittorrentClient.RunDocument.check(job, bytes) else null)
                if (scenario == "unknown") assertNull(review)
                else {
                    val max = scenario in setOf("maximum", "wrongHigh")
                    val target = if (max) WantedPriority.MAXIMUM else WantedPriority.HIGH
                    assertEquals(if (max) WantedPriority.HIGH else WantedPriority.NORMAL, requireNotNull(review).priority(0))
                    assertTrue(review.set(0, review.priority(0)) is ClientOperationOutcome.Refused)
                    val result = review.set(0, target)
                    when (scenario) {
                        "ok", "maximum" -> assertTrue(result is ClientOperationOutcome.Verified)
                        "lost" -> assertTrue(result is ClientOperationOutcome.Uncertain)
                        "ignored", "wrongHigh" -> assertTrue(result is ClientOperationOutcome.Pending)
                        else -> assertTrue(scenario, result is ClientOperationOutcome.Refused)
                    }
                    assertTrue(review.set(0, WantedPriority.NORMAL) is ClientOperationOutcome.Refused)
                }
            }
            assertEquals(scenario, if (scenario in setOf("ok", "lost", "ignored", "maximum", "wrongHigh")) 1 else 0, writes)
        }
    }

    @Test fun selectedStartRechecksQueueDestinationAndEqualSizeFileSwapAtDispatch() = runBlocking {
        val bytes = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("two", listOf(
            TorrentMetainfoBuilder.Entry(listOf("a.bin"), 16384) { ByteArray(16384) { 1 }.inputStream() },
            TorrentMetainfoBuilder.Entry(listOf("b.bin"), 16384) { ByteArray(16384) { 2 }.inputStream() }
        ), pieceLength = 16384), v2Only = true).torrent
        val id = TorrentMetainfoReader.inspectV2(bytes).identity
        val key = requireNotNull(id.v2).take(40)
        val job = QBittorrentReportedIdentity(key, id, 42L, "/jobs")
        val doc = QBittorrentClient.RunDocument.check(job, bytes)
        val claims = """"infohash_v1":"","infohash_v2":"${id.v2}","total_size":32768,"save_path":"/jobs""""
        for (scenario in listOf("ok", "queue", "path", "swap", "last", "started", "unwanted")) {
            var prefs = 0
            var writes = 0
            val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    val late = prefs >= 4
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok("v5.3.1")
                        "app/preferences" -> {
                            prefs++
                            ok("""{"queueing_enabled":${prefs >= 4 && scenario == "queue"},"max_active_downloads":3,
                                "max_active_uploads":3,"max_active_torrents":5,"temp_path_enabled":false,
                                "incomplete_files_ext":false,"preallocate_all":false,"use_unwanted_folder":${scenario == "unwanted"}}""")
                        }
                        "torrents/info" -> {
                            val state = if (writes > 0) "downloading" else "stoppedDL"
                            val path = if (scenario == "path" && late) "other" else "two"
                            ok("""[{"hash":"$key",$claims,"added_on":42,"state":"$state","size":16384,
                                "content_path":"/jobs/$path","download_path":"","completed":0,"downloaded":${if (scenario == "started") 1 else 0}}]""")
                        }
                        "torrents/properties" -> ok("""{$claims,"pieces_num":2,"piece_size":16384}""")
                        "torrents/files" -> {
                            val skip = if (late && scenario == "swap") 1 else 0
                            ok("""[{"index":0,"name":"two/a.bin","size":16384,"piece_range":[0,0],"priority":${1-skip}},
                                {"index":1,"name":"two/b.bin","size":16384,"piece_range":[1,1],"priority":$skip}]""")
                        }
                        "torrents/start" -> { writes++; ok("") }
                        else -> error("Unexpected request")
                    }
                })
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                val review = requireNotNull(client.reviewReportedPriorities(job, doc))
                when (scenario) {
                    "started", "unwanted" -> assertNull(review.startSelected)
                    "last" -> assertTrue(review.set(0, WantedPriority.SKIP) is ClientOperationOutcome.Refused)
                    else -> {
                        val start = requireNotNull(review.startSelected)
                        val outcome = start()
                        assertEquals(scenario, scenario == "ok", outcome is ClientOperationOutcome.Verified)
                        assertTrue(start() is ClientOperationOutcome.Refused)
                    }
                }
                assertEquals(scenario, if (scenario == "ok") 1 else 0, writes)
            }
        }
    }

    @Test fun startRequiresTwoCompleteDefinitionsAndEveryWantedFile() = runBlocking {
        val source = TorrentMetainfoBuilder.Request("sample.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("sample.bin"), 32768) { ByteArray(32768).inputStream() }
        ), pieceLength = 16384)
        val bytes = TorrentMetainfoBuilder.buildForShare(source, v2Only = true).torrent
        val id = TorrentMetainfoReader.inspectV2(bytes).identity
        val job = QBittorrentReportedIdentity(requireNotNull(id.v2).take(40), id, 42L, "/jobs")
        assertThrows(IllegalArgumentException::class.java) {
            QBittorrentClient.RunDocument.check(job, bytes.copyOf(bytes.size - 1))
        }
        val other = job.copy(identity = io.github.gamesbyian.chunks.model.TorrentIdentity("af".repeat(20), id.v2))
        assertThrows(IllegalArgumentException::class.java) { QBittorrentClient.RunDocument.check(other, bytes) }
        for (offline in listOf(false, true))
        for (scenario in listOf("ok", "older", "changed", "lost", "skipped", "metadata", "wrong-path", "changed-folder", "queue", "relogin")) {
            var writes = 0
            var expired = false
            var files = 0
            var exports = 0
            val version = if (scenario == "older") "v5.1.0" else "v5.3.1"
            val claims = """"infohash_v1":"","infohash_v2":"${id.v2}","total_size":32768,"save_path":"/jobs","download_path":"""""
            val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok(version)
                        "app/preferences" -> ok("""{"queueing_enabled":${scenario == "queue" && files == 2},
                            "max_active_downloads":2,"max_active_uploads":3,"max_active_torrents":4}""")
                        "torrents/info" -> {
                            if (scenario == "relogin" && !expired && call.url.rawQuery != null) {
                                expired = true
                                return@Wire QBittorrentReadOnlyRpc.Response(403, "")
                            }
                            val state = if (writes == 0) "stoppedDL" else "stalledDL"
                            val ready = scenario != "metadata" || files != 1
                            val added = if (scenario == "changed" && files == 2) 43 else 42
                            val path = if (scenario == "changed-folder" && files == 1) "/other" else "/jobs"
                            ok("""[{"hash":"${job.locator}",$claims,"state":"$state","size":32768,
                                "has_metadata":$ready,"content_path":"$path/sample.bin","added_on":$added}]""")
                        }
                        "torrents/properties" -> ok("""{$claims,"pieces_num":2,"piece_size":16384}""")
                        "torrents/export" -> { exports++; ok("").copy(raw = bytes) }
                        "torrents/files" -> {
                            files++
                            val name = if (scenario == "wrong-path" && files == 2) "other" else "sample.bin"
                            val priority = if (scenario == "skipped" && files == 2) 0 else 1
                            ok("""[{"index":0,"name":"$name","size":32768,"piece_range":[0,1],"priority":$priority}]""")
                        }
                        "torrents/start" -> {
                            assertEquals(if (offline) 0 else 2, exports)
                            assertEquals(2, files)
                            assertEquals("POST", call.method)
                            assertEquals("hashes=${job.locator}", requireNotNull(call.body).decodeToString())
                            writes++
                            if (scenario == "lost") throw IOException("lost")
                            ok("")
                        }
                        else -> error("Unexpected request")
                    }
                })
            val outcome = withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                client.setReportedStarted(job, start = true, document = if (offline) QBittorrentClient.RunDocument.check(job, bytes) else null)
            }
            if (scenario == "relogin") {
                assertTrue(expired)
                assertEquals(0, exports)
            }
            when (scenario) {
                "ok", "older" -> assertTrue(scenario, outcome is ClientOperationOutcome.Verified)
                "lost" -> assertTrue(outcome is ClientOperationOutcome.Uncertain)
                else -> assertTrue(scenario, outcome is ClientOperationOutcome.Refused)
            }
            assertEquals(scenario, if (scenario in setOf("ok", "older", "lost")) 1 else 0, writes)
        }
    }

    @Test fun oneStopRequiresTheReviewedDefinitionAndFreshRegistrationBeforeAndAfterDispatch() = runBlocking {
        val request = TorrentMetainfoBuilder.Request("sample.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("sample.bin"), 32768) { ByteArray(32768).inputStream() }
        ), pieceLength = 16384, hybrid = true)
        val bytes = TorrentMetainfoBuilder.buildForShare(request, v2Only = false).torrent
        val id = TorrentMetainfoReader.inspectV2(bytes).identity
        val expected = QBittorrentReportedIdentity(requireNotNull(id.v2).take(40), id, 42L, "/jobs")
        for (scenario in listOf("metadata", "arrived", "payload", "forced", "late", "ok", "stale", "lost", "replaced", "folder", "version", "queue", "corrupt", "revoked", "queue-change", "locked")) {
            val lookup = scenario in setOf("metadata", "arrived", "payload", "forced", "late")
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
                            if (lookup) {
                                row.put("state", when {
                                    writes > 0 -> "stoppedDL"
                                    scenario == "forced" -> "forcedMetaDL"
                                    else -> "metaDL"
                                }).put("total_size", -1).put("size", 0).put("completed", 0)
                                    .put("downloaded", if (scenario == "payload") 1 else 0)
                                    .put("has_metadata", scenario == "late" && writes > 0 || scenario == "arrived" && reads == 3)
                            }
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
                }) { client.setReportedStarted(expected, start = false, metadataOnly = lookup) }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                assertEquals("locked", scenario)
                assertEquals(0, exports)
                assertEquals(0, writes)
                continue
            }
            assertEquals(expected.receiptHash, outcome.hash)
            if (scenario == "late") {
                val v2 = requireNotNull(id.v2)
                assertTrue(client.reportedMembership(v2, metadataStop = true))
                assertTrue(runCatching { client.reportedMembership(v2) }.exceptionOrNull() is IOException)
                val otherPair = io.github.gamesbyian.chunks.model.TorrentIdentity("c".repeat(40), v2)
                assertTrue(runCatching { client.reportedMembership(otherPair.encode(), metadataStop = true) }.exceptionOrNull() is IOException)
            }
            if (lookup) assertEquals(0, exports)
            when (scenario) {
                "metadata", "ok" -> assertTrue(outcome is ClientOperationOutcome.Verified)
                "late", "lost", "replaced" -> assertTrue(scenario, outcome is ClientOperationOutcome.Uncertain)
                else -> assertTrue(scenario, outcome is ClientOperationOutcome.Refused)
            }
            assertEquals(scenario, if (scenario in setOf("ok", "metadata", "late", "lost", "replaced")) 1 else 0, writes)
        }
    }
}
