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
    @Test fun existingDataMustGoFromEmptyToStoppedWithAllPiecesAndNoDownloads() = runBlocking {
        val bytes = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("sample.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("sample.bin"), 32768) { ByteArray(32768).inputStream() }
        ), pieceLength = 16384), v2Only = true).torrent
        val id = TorrentMetainfoReader.inspectV2(bytes).identity
        val job = QBittorrentReportedIdentity(requireNotNull(id.v2).take(40), id, 42L, "/jobs")
        val claims = """"infohash_v1":"","infohash_v2":"${id.v2}","total_size":32768,"save_path":"/jobs","download_path":"""""
        for (scenario in listOf("ok", "piece", "progress", "download", "moved", "lost", "missing", "auto",
            "share", "script", "late", "journal", "backup", "rename")) {
            var writes = 0
            var prefs = false
            val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    val done = writes > 0
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok("v5.3.1")
                        "app/preferences" -> {
                            prefs = true
                            ok("""{"queueing_enabled":false,"temp_path_enabled":false,"incomplete_files_ext":false,
                                "preallocate_all":false,"autorun_enabled":${scenario == "script"},"mail_notification_enabled":false,
                                "torrent_files_finished_backup_dir_enabled":${scenario == "backup"},"torrent_files_backup_enabled":false,
                                "use_category_paths_in_manual_mode":false,"max_ratio_enabled":false,
                                "max_seeding_time_enabled":false,"max_inactive_seeding_time_enabled":false}""")
                        }
                        "torrents/info" -> {
                            val path = if (done && scenario == "moved") "other" else "sample.bin"
                            ok("""[{"hash":"${job.locator}",$claims,"added_on":${if (prefs && scenario == "late") 43 else 42},
                                "state":"${if (done) "stoppedUP" else "stoppedDL"}","size":32768,
                                "completed":${if (done) 32768 else 0},"amount_left":${if (done) 0 else 32768},
                                "content_path":"/jobs/$path","downloaded":${if (done && scenario == "download") 1 else 0},
                                "auto_tmm":${scenario == "auto"},"force_start":false,"max_ratio":-1,
                                "max_seeding_time":-1,"max_inactive_seeding_time":-1,"ratio_limit":-2,
                                "seeding_time_limit":${if (scenario == "share") 0 else -2},"inactive_seeding_time_limit":-2}]""")
                        }
                        "torrents/properties" -> ok("""{$claims,"pieces_num":2,"piece_size":16384}""")
                        "torrents/export" -> ok("").copy(raw = bytes)
                        "torrents/files" -> ok("""[{"index":0,"name":"${if (prefs && scenario == "rename") "other" else "sample.bin"}","size":32768,"piece_range":[0,1],
                            "priority":1,"progress":${if (done && scenario != "progress") 1 else 0}}]""")
                        "torrents/pieceStates" -> ok(when {
                            done -> if (scenario == "piece") "[2,1]" else "[2,2]"
                            scenario == "missing" -> "[0]"
                            else -> "[0,0]"
                        })
                        "torrents/recheck" -> {
                            assertEquals("hashes=${job.locator}", requireNotNull(call.body).decodeToString())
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
                val outcome = client.checkExistingData(job)
                assertTrue(scenario, when (scenario) {
                    "ok" -> outcome is ClientOperationOutcome.Verified
                    "piece", "progress", "download", "moved" -> outcome is ClientOperationOutcome.Pending
                    "lost" -> outcome is ClientOperationOutcome.Uncertain
                    else -> outcome is ClientOperationOutcome.Refused
                })
                assertEquals(if (outcome is ClientOperationOutcome.Refused) 0 else 1, writes)
            }
        }
    }

    @Test fun sequentialToggleIsStoppedExactAndNeverReplayed() = runBlocking {
        val hash = "a".repeat(40)
        // The same journey for a hybrid job, addressed by its shortened v2 hash and bound to its registration.
        val v2 = "c".repeat(64)
        for (reported in listOf(false, true)) for (firstLast in listOf(false, true)) for (case in listOf("legacy", "legacyRunning", "enable", "disable", "running", "forced", "conflict", "hybrid", "duplicate", "unsupported",
            "stale", "otherChanged", "replacement", "changedLimit", "lost", "ignored", "late", "journal")) {
            var calls = 0
            var writes = 0
            val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok(when (case) {
                            "unsupported" -> "v5.2.0"
                            "legacy", "legacyRunning" -> "v4.6.3"
                            "enable" -> "v5.1.0"
                            else -> "v5.3.1"
                        })
                        "torrents/info" -> {
                            calls++
                            val changed = case == "stale" && calls > 1 || writes > 0 && case != "ignored" &&
                                !(case == "late" && calls == 4)
                            val setting = (case == "disable") != changed
                            val conflict = case == "conflict" || case == "otherChanged" && calls > 1
                            val row = JSONObject().put("hash", if (reported) v2.take(40) else hash).put("infohash_v1", hash)
                                .put("infohash_v2", if (reported) (if (case == "hybrid") v2.dropLast(1) + "d" else v2) else if (case == "hybrid") hash + "b".repeat(24) else "")
                                .put("added_on", if (case == "replacement" && calls > 1) 43 else 42)
                                .put("total_size", 32768).put("save_path", "/jobs").put("amount_left", 32768)
                                .put("state", when (case) {
                                    "legacy" -> "pausedDL"
                                    "running", "legacyRunning" -> "downloading"
                                    else -> "stoppedDL"
                                })
                                .put("force_start", case == "forced").put("f_l_piece_prio", if (firstLast) setting else conflict)
                                .put("seq_dl", if (firstLast) conflict else setting).put("dl_limit", 0)
                                .put("up_limit", if (case == "changedLimit" && calls > 1) 1024 else 0)
                            ok(if (case == "duplicate") "[$row,$row]" else "[$row]")
                        }
                        "torrents/toggleSequentialDownload", "torrents/toggleFirstLastPiecePrio" -> {
                            assertEquals(firstLast, call.url.path.endsWith("toggleFirstLastPiecePrio"))
                            assertEquals("hashes=${if (reported) v2.take(40) else hash}", requireNotNull(call.body).decodeToString())
                            writes++
                            if (case == "lost") throw IOException("reply lost")
                            ok("")
                        }
                        else -> error("Unexpected request")
                    }
                })
            val job = QBittorrentReportedIdentity(v2.take(40), io.github.gamesbyian.chunks.model.TorrentIdentity(hash, v2), 42L, "/jobs")
            suspend fun load() = if (reported) client.reviewReportedSequence(job, firstLast) else client.reviewV1Sequence(hash, firstLast)
            assertNull(load())
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {
                if (case == "journal") throw ClientRefusedException("journal")
            }) {
                val review = load()
                if (case in setOf("legacyRunning", "running", "forced", "conflict", "hybrid", "duplicate", "unsupported")) assertNull(review)
                else {
                    val result = requireNotNull(review).toggle()
                    assertEquals(if (reported) job.receiptHash else hash, result.hash)
                    when (case) {
                        "legacy", "enable", "disable" -> assertTrue(result is ClientOperationOutcome.Verified)
                        "ignored", "late" -> assertTrue(result is ClientOperationOutcome.Pending)
                        "lost" -> assertTrue(result is ClientOperationOutcome.Uncertain)
                        else -> assertTrue(case, result is ClientOperationOutcome.Refused)
                    }
                    assertTrue(review.toggle() is ClientOperationOutcome.Refused)
                }
            }
            assertEquals(case, if (case in setOf("legacy", "enable", "disable", "ignored", "late", "lost")) 1 else 0, writes)
        }
    }

    @Test fun v1LimitRequiresExplicitUniqueOwnerAndFreshRate() = runBlocking {
        val hash = "a".repeat(40)
        for (direction in QBittorrentClient.CapDirection.entries)
        for (scenario in listOf("legacy", "running", "set", "clear", "missing", "hybrid", "duplicate", "changed", "stale", "journal", "ignored")) {
            var writes = 0
            var reads = 0
            val target = if (scenario == "clear") 0L else 24576L
            val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok(if (scenario in listOf("legacy", "running")) "v4.6.3" else "v5.1.0")
                        "torrents/info" -> {
                            val added = if (scenario == "changed" && reads == 2) 43 else 42
                            val row = JSONObject().put("hash", hash).put("added_on", added)
                                .put("total_size", 32768).put("save_path", "/jobs")
                                .put("state", if (scenario == "running") "downloading" else "pausedDL").put("force_start", false)
                            if (scenario != "missing") row.put("infohash_v1", hash)
                                .put("infohash_v2", if (scenario == "hybrid") hash + "b".repeat(24) else "")
                            ok(if (scenario == "duplicate") "[$row,$row]" else "[$row]")
                        }
                        direction.readPath -> {
                            reads++
                            val value = when {
                                writes > 0 && scenario != "ignored" -> target
                                scenario == "stale" && reads == 2 -> 123L
                                scenario == "clear" -> 24576L
                                else -> 0L
                            }
                            ok("""{"$hash":$value}""")
                        }
                        direction.writePath -> {
                            assertEquals("hashes=$hash&limit=${if (target == 0L) -1L else target}",
                                requireNotNull(call.body).decodeToString())
                            writes++
                            ok("")
                        }
                        else -> error("Unexpected request")
                    }
                })
            assertNull(client.reviewV1Cap(hash, direction))
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {
                if (scenario == "journal") throw ClientRefusedException("journal")
            }) {
                val review = client.reviewV1Cap(hash, direction)
                if (scenario in setOf("missing", "hybrid", "duplicate")) assertNull(review)
                else {
                    val result = requireNotNull(review).apply(target)
                    when (scenario) {
                        "legacy", "running", "set", "clear" -> assertTrue(result is ClientOperationOutcome.Verified)
                        "ignored" -> assertTrue(result is ClientOperationOutcome.Pending)
                        else -> assertTrue(scenario, result is ClientOperationOutcome.Refused)
                    }
                    assertTrue(review.apply(target) is ClientOperationOutcome.Refused)
                }
            }
            assertEquals(scenario, if (scenario in setOf("legacy", "running", "set", "clear", "ignored")) 1 else 0, writes)
        }
    }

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
        for (scenario in listOf("ok", "lost", "ignored", "stale", "changed", "relogin", "journal", "wrongKey", "started", "document", "running", "changed-files")) {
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
                            val state = if (scenario in setOf("running", "changed-files") || scenario == "started" && reads == 2) "stalledDL" else "stoppedDL"
                            ok("""[{"hash":"${job.locator}","infohash_v1":"","infohash_v2":"${id.v2}",
                                "state":"$state","size":32768,"total_size":32768,"content_path":"/jobs/sample.bin",
                                "save_path":"/jobs","download_path":"","added_on":$added}]""")
                        }
                        "torrents/export" -> ok("").copy(raw = bytes)
                        "torrents/properties" -> ok("""{"infohash_v1":"","infohash_v2":"${id.v2}","total_size":32768,"save_path":"/jobs","download_path":"","pieces_num":2,"piece_size":16384}""")
                        "torrents/files" -> ok("""[{"index":0,"name":"sample.bin","size":32768,"piece_range":[0,1],"priority":${if (scenario == "changed-files" && reads > 0) 6 else 1}}]""")
                        readPath -> {
                            reads++
                            val value = when {
                                scenario == "stale" && reads == 2 -> 123
                                scenario in setOf("ok", "document", "running") && writes > 0 -> 24576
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
                val document = if (scenario in setOf("document", "started", "running", "changed-files")) QBittorrentClient.RunDocument.check(job, bytes) else null
                val review = requireNotNull(client.reviewReportedCap(job, direction, document))
                assertEquals(0L, review.current)
                val result = review.apply(24576)
                when (scenario) {
                    "ok", "document", "running" -> assertTrue(result is ClientOperationOutcome.Verified)
                    "lost" -> assertTrue(result is ClientOperationOutcome.Uncertain)
                    "ignored" -> assertTrue(result is ClientOperationOutcome.Pending)
                    else -> assertTrue(scenario, result is ClientOperationOutcome.Refused)
                }
                assertTrue(review.apply(24576) is ClientOperationOutcome.Refused)
            }
            assertEquals(scenario, if (scenario in setOf("ok", "lost", "ignored", "document", "running")) 1 else 0, writes)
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
        for (scenario in listOf("ok", "queue", "path", "swap", "last", "started", "unwanted",
            "resume", "late-progress", "late-skipped", "late-count", "partial-edit", "zero-conflict", "late-zero", "all-complete",
            "seed", "unfinished", "short", "lost-piece", "redownload")) {
            val seed = scenario in setOf("seed", "unfinished", "short", "lost-piece", "redownload")
            val partial = scenario in setOf("resume", "late-progress", "late-skipped", "late-count", "partial-edit", "all-complete")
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
                            ok("""{"queueing_enabled":${prefs >= 3 && scenario == "queue"},"max_active_downloads":${if (scenario == "queue") 0 else 3},
                                "max_active_uploads":3,"max_active_torrents":5,"temp_path_enabled":false,
                                "incomplete_files_ext":false,"preallocate_all":false,"use_unwanted_folder":${scenario == "unwanted"}}""")
                        }
                        "torrents/info" -> {
                            val state = when {
                                seed && writes == 0 -> "stoppedUP"
                                seed && scenario != "redownload" -> "stalledUP"
                                writes > 0 -> "downloading"
                                else -> "stoppedDL"
                            }
                            val path = if (scenario == "path" && late) "other" else "two"
                            val completed = if (seed && scenario != "short") 16384 else if (!partial) 0 else if (late && scenario == "late-count") 9000 else 8192
                            val downloaded = if (seed) 16384 else if (partial) 8192 else if (scenario == "started") 1 else 0
                            ok("""[{"hash":"$key",$claims,"added_on":42,"state":"$state","size":16384,
                                "content_path":"/jobs/$path","download_path":"","completed":$completed,"downloaded":$downloaded,
                                "force_start":false,"priority":1,"name":"two"}]""")
                        }
                        "torrents/properties" -> ok("""{$claims,"pieces_num":2,"piece_size":16384}""")
                        "torrents/files" -> {
                            val skip = if (late && scenario == "swap") 1 else 0
                            val progress = when {
                                seed && (scenario == "unfinished" || scenario == "lost-piece" && late) -> 0.5
                                seed || scenario == "all-complete" -> 1.0
                                scenario == "zero-conflict" || late && scenario == "late-zero" -> 0.25
                                !partial -> 0.0
                                late && scenario == "late-progress" -> 0.75
                                else -> 0.5
                            }
                            val sibling = if (late && scenario == "late-skipped") 0.25 else 0.0
                            ok("""[{"index":0,"name":"two/a.bin","size":16384,"piece_range":[0,0],"progress":$progress,"priority":${1-skip}},
                                {"index":1,"name":"two/b.bin","size":16384,"piece_range":[1,1],"progress":$sibling,"priority":$skip}]""")
                        }
                        "torrents/start" -> { writes++; ok("") }
                        else -> error("Unexpected request")
                    }
                })
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                val loaded = client.reviewReportedPriorities(job, doc)
                if (scenario in setOf("all-complete", "unfinished", "short")) {
                    assertNull(loaded)
                    assertEquals(0, writes)
                    return@withContext
                }
                val review = requireNotNull(loaded)
                if (partial || seed) {
                    assertFalse(review.canSelect)
                    assertEquals(if (seed) 16384L else 8192L, review.completedBytes)
                }
                when (scenario) {
                    "partial-edit" -> assertTrue(review.set(1, WantedPriority.NORMAL) is ClientOperationOutcome.Refused)
                    "started", "unwanted", "zero-conflict" -> {
                        assertNull(review.startSelected)
                        assertFalse(review.canSelect)
                    }
                    "last" -> assertTrue(review.set(0, WantedPriority.SKIP) is ClientOperationOutcome.Refused)
                    else -> {
                        val start = requireNotNull(review.startSelected)
                        val outcome = start()
                        assertEquals(scenario, scenario in setOf("ok", "resume", "seed"), outcome is ClientOperationOutcome.Verified)
                        assertTrue(start() is ClientOperationOutcome.Refused)
                    }
                }
                assertEquals(scenario, if (scenario in setOf("ok", "resume", "seed", "redownload")) 1 else 0, writes)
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
        for (scenario in listOf("ok", "older", "changed", "lost", "skipped", "metadata", "wrong-path", "changed-folder", "queue", "queue-full", "waiting", "relogin")) {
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
                        "app/preferences" -> ok("""{"queueing_enabled":${scenario == "waiting" || scenario in setOf("queue", "queue-full") && files == 2},
                            "max_active_downloads":${if (scenario == "queue-full") 1 else 2},"max_active_uploads":3,"max_active_torrents":4}""")
                        "torrents/info" -> {
                            if (scenario == "relogin" && !expired && call.url.rawQuery != null) {
                                expired = true
                                return@Wire QBittorrentReadOnlyRpc.Response(403, "")
                            }
                            val state = if (writes == 0) "stoppedDL" else if (scenario == "waiting") "queuedDL" else "stalledDL"
                            // The whole queue is read without a filter. One other download is running there.
                            val other = if (call.url.query.orEmpty().startsWith("limit=")) """,{"hash":"${"d".repeat(40)}","state":"downloading",
                                "force_start":false,"priority":1,"added_on":41,"name":"other"}""" else ""
                            val ready = scenario != "metadata" || files != 1
                            val added = if (scenario == "changed" && files == 2) 43 else 42
                            val path = if (scenario == "changed-folder" && files == 1) "/other" else "/jobs"
                            ok("""[{"hash":"${job.locator}",$claims,"state":"$state","size":32768,
                                "has_metadata":$ready,"content_path":"$path/sample.bin","added_on":$added,
                                "force_start":false,"priority":2,"name":"sample"}$other]""")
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
                "ok", "older", "queue" -> assertTrue("$scenario $outcome", outcome is ClientOperationOutcome.Verified)
                "waiting" -> assertEquals("Waiting in the client's queue", (outcome as ClientOperationOutcome.Pending).reason)
                "queue-full" -> assertEquals(QBittorrentClient.QUEUE_FULL, (outcome as ClientOperationOutcome.Refused).reason)
                "lost" -> assertTrue(outcome is ClientOperationOutcome.Uncertain)
                else -> assertTrue(scenario, outcome is ClientOperationOutcome.Refused)
            }
            assertEquals(scenario, if (scenario in setOf("ok", "older", "lost", "queue", "waiting")) 1 else 0, writes)
        }
    }

    @Test fun oneStopRequiresTheReviewedDefinitionAndFreshRegistrationBeforeAndAfterDispatch() = runBlocking {
        val request = TorrentMetainfoBuilder.Request("sample.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("sample.bin"), 32768) { ByteArray(32768).inputStream() }
        ), pieceLength = 16384, hybrid = true)
        val bytes = TorrentMetainfoBuilder.buildForShare(request, v2Only = false).torrent
        val id = TorrentMetainfoReader.inspectV2(bytes).identity
        val expected = QBittorrentReportedIdentity(requireNotNull(id.v2).take(40), id, 42L, "/jobs")
        for (scenario in listOf("metadata", "arrived", "payload", "forced", "late", "ok", "stale", "lost", "replaced", "folder", "version", "queue", "waiting", "corrupt", "revoked", "locked")) {
            val lookup = scenario in setOf("metadata", "arrived", "payload", "forced", "late")
            var writes = 0
            var boundaries = 0
            var reads = 0
            var exports = 0
            val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok(if (scenario == "version") "v5.0.0" else "v5.1.0")
                        "app/preferences" -> ok("""{"queueing_enabled":${scenario == "queue"},
                            "max_active_downloads":2,"max_active_uploads":3,"max_active_torrents":4}""")
                        "torrents/info" -> {
                            reads++
                            val replaced = scenario == "stale" && reads == 2 || scenario == "replaced" && writes > 0
                            val row = JSONObject().put("hash", expected.locator).put("infohash_v1", id.v1)
                                .put("infohash_v2", id.v2).put("added_on", if (replaced) 43 else 42)
                                .put("save_path", if (scenario == "folder") "/other" else expected.place)
                                .put("state", if (writes > 0) "stoppedDL" else if (scenario == "waiting") "queuedDL" else "stalledDL")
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
                withContext(RemoteWriteOwnerFence { scenario != "locked" || reads == 0 } + ClientOperationWriteBoundary {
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
                assertTrue(client.reportedMembership(v2, lookup = true))
                assertTrue(runCatching { client.reportedMembership(v2) }.exceptionOrNull() is IOException)
                val otherPair = io.github.gamesbyian.chunks.model.TorrentIdentity("c".repeat(40), v2)
                assertTrue(runCatching { client.reportedMembership(otherPair.encode(), lookup = true) }.exceptionOrNull() is IOException)
            }
            if (lookup) assertEquals(0, exports)
            when (scenario) {
                // A Stop needs no free place, so the client's queue may be on.
                "metadata", "ok", "queue", "waiting" -> assertTrue(outcome is ClientOperationOutcome.Verified)
                "late", "lost", "replaced" -> assertTrue(scenario, outcome is ClientOperationOutcome.Uncertain)
                else -> assertTrue(scenario, outcome is ClientOperationOutcome.Refused)
            }
            assertEquals(scenario, if (scenario in setOf("ok", "metadata", "late", "lost", "replaced", "queue", "waiting")) 1 else 0, writes)
        }
    }

    /** O130: a stopped magnet without metadata starts once, and the metadata may complete a hybrid's identity right after. */
    @Test fun aStoppedMagnetStartsOnlyWhileItIsStillStoppedWithoutMetadata() = runBlocking {
        val v2 = "a".repeat(64)
        val id = io.github.gamesbyian.chunks.model.TorrentIdentity(null, v2)
        val expected = QBittorrentReportedIdentity(v2.take(40), id, 42L, "/jobs")
        for (scenario in listOf("ok", "hybrid", "running", "arrived", "full", "lost", "revoked")) {
            var writes = 0
            val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"),
                QBittorrentReadOnlyRpc.Wire { call ->
                    fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                    when (call.url.path.substringAfter("/api/v2/")) {
                        "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                            mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                        "app/version" -> ok("v5.1.0")
                        "app/preferences" -> ok("""{"queueing_enabled":${scenario == "full"},
                            "max_active_downloads":0,"max_active_uploads":0,"max_active_torrents":0}""")
                        "torrents/info" -> {
                            val known = scenario == "hybrid" && writes > 0
                            ok(JSONArray().put(JSONObject().put("hash", expected.locator)
                                .put("infohash_v1", if (known) "b".repeat(40) else "").put("infohash_v2", v2)
                                .put("added_on", 42).put("save_path", "/jobs")
                                .put("state", if (known) "downloading" else if (writes > 0 || scenario == "running") "metaDL" else "stoppedDL")
                                .put("total_size", if (known) 16 else -1).put("size", 0).put("completed", 0).put("downloaded", 0)
                                .put("has_metadata", known || scenario == "arrived")).toString())
                        }
                        "torrents/start" -> {
                            assertEquals("hashes=${expected.locator}", requireNotNull(call.body).decodeToString())
                            writes++
                            if (scenario == "lost") throw IOException("lost")
                            ok("")
                        }
                        else -> error("Unexpected request ${call.url.path}")
                    }
                })
            val outcome = withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {
                if (scenario == "revoked") throw ClientRefusedException("revoked")
            }) { client.setReportedStarted(expected, start = true, metadataOnly = true) }
            when (scenario) {
                "ok", "hybrid" -> assertTrue("$scenario $outcome", outcome is ClientOperationOutcome.Verified)
                "lost" -> assertTrue(outcome is ClientOperationOutcome.Uncertain)
                else -> assertTrue("$scenario $outcome", outcome is ClientOperationOutcome.Refused)
            }
            assertEquals(scenario, if (scenario in setOf("ok", "hybrid", "lost")) 1 else 0, writes)
        }
    }
}
