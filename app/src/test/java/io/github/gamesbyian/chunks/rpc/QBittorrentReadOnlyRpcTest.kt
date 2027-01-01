package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Wire-level fixtures. Live authentication and shared UI are separate acceptance tiers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QBittorrentReadOnlyRpcTest {
    private val root = "https://seedbox.example/clients/secondary/"
    private val hash = "a".repeat(40)
    private val sid = "safeSessionIdentifier0123456789"

    private fun loginOk() = QBittorrentReadOnlyRpc.Response(
        200, "Ok.", mapOf("Set-Cookie" to listOf("SID=$sid; path=/; HttpOnly"))
    )
    private fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
    private fun row(hash: String) = """
        {"hash":"$hash","name":"Sample","state":"stalledDL","size":100,
         "total_size":200,"completed":40,"dlspeed":8,"upspeed":4,
         "save_path":"/srv/seedbox"}
    """.trimIndent()

    private class Scripted(vararg responses: QBittorrentReadOnlyRpc.Response) : QBittorrentReadOnlyRpc.Wire {
        val calls = mutableListOf<QBittorrentReadOnlyRpc.Request>()
        private val pending = ArrayDeque(responses.toList())
        override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response {
            calls += request
            return pending.removeFirst()
        }
    }

    private fun client(script: Scripted, url: String = root) =
        QBittorrentReadOnlyRpc(RemoteCredentials(url, "alice", "top-secret+password"), script)

    private fun pieceIdentity(registeredAt: Long = 42, v1: String = hash, v2: String = "", state: String = "stoppedDL") = ok("""
        [{"hash":"$hash","infohash_v1":"$v1","infohash_v2":"$v2","added_on":$registeredAt,
        "state":"$state","total_size":49152,"save_path":"/private/probe"}]
    """.trimIndent())

    @Test fun ratioAndAddedDateReachTheTransferRowAndOddValuesStayUnknown() = runBlocking {
        var finished: Long? = null
        suspend fun observed(extra: String) = io.github.gamesbyian.chunks.model.RemoteProtocolObservations.qbittorrent(io.github.gamesbyian.chunks.model.EnvironmentId("exact-profile"),
            client(Scripted(loginOk(), ok("v5.0.0"), ok("2.11"), ok("[" + row(hash).trim().dropLast(1) + extra + "]"))).inspect().also { finished = it.torrents.single().finishedAtEpochMillis }).single()
        val known = observed(""","ratio":0.5,"added_on":1700000000,"completion_on":1700000600}""")
        assertEquals(500L, known.ratioThousandths)
        assertEquals("Selected size less completed", 60L, known.remainingWantedBytes)
        assertEquals(1_700_000_000_000L, known.addedAtEpochMillis)
        assertEquals(1_700_000_600_000L, finished)
        assertEquals("an incomplete transfer is not finished", null, known.finishedAtEpochMillis)
        for (extra in listOf("}", ""","ratio":9999,"added_on":-1,"completion_on":-1}""", ""","ratio":-1,"added_on":"x"}""")) {
            assertEquals(null, observed(extra).ratioThousandths)
            assertEquals(null, observed(extra).addedAtEpochMillis)
            assertEquals(null, finished)
        }
    }

    @Test fun bep52InventoryRepeatsTheRegistrationReadAndNeverUsesTheLocatorAsV1() = runBlocking {
        val suffix = hash + "b".repeat(24)
        val first = "c".repeat(40)
        fun listed(v1: String, v2: String) = row(hash).dropLast(1) +
            ""","added_on":42,"infohash_v1":"$v1","infohash_v2":"$v2"}"""
        for (topic in listOf("", first)) {
            val original = listed(topic, suffix)
            val script = Scripted(loginOk(), ok("v5.3.1"), ok("2.16"), ok("[$original]"),
                ok("[" + original.replace("\"completed\":40", "\"completed\":45") + "]"))
            val snapshot = client(script).inspect()
            val registration = requireNotNull(snapshot.torrents.single().reported)
            assertEquals(topic.ifEmpty { null }, registration.identity.v1)
            assertEquals(suffix, registration.identity.v2)
            assertEquals(hash, registration.locator)
            assertEquals(42L, registration.addedSeconds)
            assertEquals(listOf("POST", "GET", "GET", "GET", "GET"), script.calls.map { it.method })
            assertTrue(script.calls.takeLast(2).all { it.url.path.endsWith("/torrents/info") })
            val environment = io.github.gamesbyian.chunks.model.EnvironmentId("qb-one")
            val observed = io.github.gamesbyian.chunks.model.RemoteProtocolObservations.qbittorrent(environment, snapshot).single()
            assertEquals(registration, observed.qbittorrentRegistration)
            assertEquals(registration.identity, observed.key.identity)
            assertEquals(suffix, observed.key.infoHash)
            assertNotEquals(io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(environment, hash), observed.key)
            assertEquals(observed.key, io.github.gamesbyian.chunks.model.UnifiedTransferKey.restore(
                environment, observed.key.storedIdentity()))
        }
    }

    @Test fun exactFullRegistrationStillValidatesEveryBystanderIdentity() = runBlocking {
        val identity = TorrentIdentity("b".repeat(40), hash + "c".repeat(24))
        val exact = pieceIdentity(v1 = requireNotNull(identity.v1), v2 = requireNotNull(identity.v2))
            .body.removeSurrounding("[", "]")
        val unrelated = List(1024) { row(it.toString(16).padStart(40, '0')) }
        fun response(rows: List<String>) = ok(rows.joinToString(",", "[", "]"))
        val valid = response(unrelated + exact)
        val script = Scripted(loginOk(), valid, valid)
        val credentials = RemoteCredentials(root, "alice", "disposable")
        val adapter = QBittorrentClient(credentials, script)
        assertEquals(identity, adapter.reportedMagnet(identity)?.reportedBep52?.identity)
        assertEquals(listOf("POST", "GET", "GET"), script.calls.map { it.method })
        assertTrue(script.calls.drop(1).all { it.url.query == null })

        for (bystander in listOf(row("invalid"), unrelated.first(), row(requireNotNull(identity.v1)))) {
            val bad = Scripted(loginOk(), response(unrelated + exact + bystander))
            try {
                QBittorrentClient(credentials, bad).reportedMagnet(identity)
                fail("The full scan must refuse an invalid or overlapping locator")
            } catch (_: IOException) { }
        }
    }

    @Test fun incompleteChangedOrOverlappingBep52ReportsDoNotPublishAnInventory() = runBlocking {
        val second = hash + "b".repeat(24)
        val first = "c".repeat(40)
        val body = row(hash).dropLast(1) +
            ""","added_on":42,"infohash_v1":"$first","infohash_v2":"$second"}"""
        for (after in listOf(body.replace(second, hash + "c".repeat(24)), body.replace(first, ""), body.replace("42", "43"),
            body.replace("/srv", "/other"), body.replace(second, hash), body.replace(second, "c".repeat(64)),
            body.replace("infohash_v1", "unknown"), body + "," + row(first), body + "," + row(hash),
            body.dropLast(1) + ""","infohash_v2":""}""", row(hash), "")) {
            val script = Scripted(loginOk(), ok("v5.3.1"), ok("2.16"), ok("[$body]"), ok("[$after]"))
            try {
                client(script).inspect()
                fail("Ambiguous registration")
            } catch (_: IOException) { }
            assertTrue(script.calls.drop(1).all { it.method == "GET" })
        }
    }

    @Test fun v1CommandPreflightCannotAdoptAReportedHybridByPrefix() = runBlocking {
        val registration = pieceIdentity(v1 = "b".repeat(40), v2 = hash + "c".repeat(24))
        val script = Scripted(loginOk(), registration)
        val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        try {
            adapter.torrent(hash)
            fail("A locator was treated as an exact v1 read")
        } catch (_: IOException) { }
        assertEquals(listOf("POST", "GET"), script.calls.map { it.method })
    }

    @Test fun newlyVisibleV1AfterAnEmptyFilterStillNeedsAnIndependentExactRead() = runBlocking {
        val script = Scripted(loginOk(), ok("[]"), pieceIdentity(), pieceIdentity())
        val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        try {
            adapter.torrent(hash)
            fail("An inconsistent read cannot prove absence or presence")
        } catch (_: QBittorrentClient.RegistrationAppeared) { }
        assertEquals(listOf("POST", "GET", "GET"), script.calls.map { it.method })
        assertNull(script.calls.last().url.query)
        assertEquals(hash, requireNotNull(adapter.torrent(hash)).hash)
        assertEquals("hashes=$hash", script.calls.last().url.query)
    }

    @Test fun emptyV1FilterCannotProveAHybridAbsentOrSettleItsReceipt() = runBlocking {
        val first = "b".repeat(40)
        val script = Scripted(loginOk(), ok("[]"), pieceIdentity(v1 = first, v2 = hash + "d".repeat(24)))
        val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        try {
            adapter.torrent(first)
            fail("The hybrid v1 topic was treated as absent")
        } catch (_: QBittorrentClient.RegistrationAppeared) {
            fail("A hybrid must never count as an arriving v1 job")
        } catch (_: IOException) { }
        assertEquals(listOf("POST", "GET", "GET"), script.calls.map { it.method })
        assertNull(script.calls.last().url.query)
        val empty = Scripted(loginOk(), ok("[]"), ok("[]"))
        assertNull(QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), empty).torrent(first))
    }

    @Test fun contradictoryMetadataCannotEnableSeedingOrExposeHintTrackers() = runBlocking {
        for (claim in listOf("\"state\":\"metaDL\"", "\"total_size\":-1", "\"total_size\":\"42\"")) {
            val row = ok("""[{"hash":"$hash","has_metadata":true,"private":false,$claim}]""")
            val wire = Scripted(loginOk(), row)
            val facts = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), wire).seedingFacts(hash)
            assertEquals(true, facts?.metadataPending)
            assertNull(facts?.publicTrackerUrls)
            assertEquals(2, wire.calls.size)
        }
    }

    @Test fun pendingMagnetIgnoresPublicHintAndUnavailableTrackersDoNotFreezeAPolicy() = runBlocking {
        val pending = ok("""[{"hash":"$hash","state":"metaDL","private":false,
            "magnet_uri":"magnet:?xt=urn:btih:$hash&tr=https://tracker.invalid/key"}]""")
        val script = Scripted(loginOk(), ok(""), pending)
        val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        assertEquals("magnet:?xt=urn:btih:$hash", (adapter.transferSource(hash) as ClientAddSource.Magnet).uri)
        for ((name, expected) in listOf("My file & more" to "&dn=My+file+%26+more", hash to "")) {
            val named = Scripted(loginOk(), ok(""), ok("""[{"hash":"$hash","name":"$name","state":"metaDL","private":false}]"""))
            assertEquals("magnet:?xt=urn:btih:$hash$expected", (QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), named)
                .transferSource(hash) as ClientAddSource.Magnet).uri)
        }
        for (flag in listOf("true", "0")) {
            val hidden = Scripted(loginOk(), ok(""), ok("""[{"hash":"$hash","private":$flag,"state":"metaDL"}]"""))
            assertNull(QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), hidden).transferSource(hash))
        }
        for (reply in listOf("invalid", "[{}]", "[null]")) {
            val row = ok("""[{"hash":"$hash","private":false}]""")
            val unavailable = Scripted(loginOk(), row, ok(reply), row)
            assertNull(QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), unavailable).seedingFacts(hash))
        }
    }

    @Test fun v2LocatorsCannotSupplyPolicyCountersOrHashOnlyMagnetFallback() = runBlocking {
        for (first in listOf("", "c".repeat(40))) {
            val locator = ok("""[{"hash":"$hash","infohash_v1":"$first","infohash_v2":"${hash + "b".repeat(24)}",
                "added_on":42,"save_path":"/fixture","private":null,"uploaded":20}]""")
            val script = Scripted(loginOk(), locator, ok(""), locator)
            val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
            assertNull(adapter.seedingFacts(hash))
            assertNull(adapter.transferSource(hash))
            assertEquals(listOf("login", "info", "export", "info"), script.calls.map { it.url.path.substringAfterLast('/') })
        }
    }

    @Test fun trackerFactsRequireTheSameV1RegistrationAndPrivacyAfterReadingUrls() = runBlocking {
        fun facts(added: Int = 42, privateJob: Boolean = false, folder: String = "/fixture") =
            ok("""[{"hash":"$hash","infohash_v1":"$hash","infohash_v2":"","added_on":$added,
                "save_path":"$folder","private":$privateJob,"uploaded":20}]""")
        val trackers = ok("""[{"url":"https://tracker.invalid/announce"}]""")
        for (privateJob in listOf(false, true)) {
            val before = facts(privateJob = privateJob)
            for (after in listOf(before, facts(43, privateJob), facts(privateJob = !privateJob),
                facts(42, privateJob, "/different"), pieceIdentity(v1 = "", v2 = hash + "b".repeat(24)))) {
                val script = Scripted(loginOk(), before, trackers, after)
                val seen = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script).seedingFacts(hash)
                if (before !== after) assertNull(seen)
                else {
                    assertEquals(20L, requireNotNull(seen).uploadedBytes)
                    assertEquals(if (privateJob) null else listOf("https://tracker.invalid/announce"), seen.publicTrackerUrls)
                    assertEquals(if (privateJob) listOf("tracker.invalid") else null, seen.privateTrackerHosts)
                }
                assertEquals(listOf("login", "info", "trackers", "info"), script.calls.map { it.url.path.substringAfterLast('/') })
            }
        }
    }

    @Test fun pendingRegistrationCannotReceiveV1CapsOrFileGroupsEvenAfterAnEarlierRead() = runBlocking {
        for (metadata in listOf(""""total_size":-1""", """"total_size":0,"has_metadata":true""",
            """"total_size":31,"has_metadata":false""", """"total_size":31,"state":"metaDL"""",
            """"has_metadata":true""", """"total_size":"31"""")) {
            val pending = ok("""[{"hash":"$hash","added_on":42,"save_path":"/private/probe",$metadata}]""")
            val script = Scripted(loginOk(), pieceIdentity(), pending, pending)
            val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
            assertEquals(hash, adapter.torrents().single().hash)
            try {
                adapter.setUploadCapBytesPerSecond(hash, 1024L)
                fail("Unexpected cap")
            } catch (_: ClientRefusedException) { }
            try {
                adapter.setFilePriorities(hash, mapOf(0 to ClientFilePriority.HIGH))
                fail("Unexpected file write")
            } catch (_: ClientRefusedException) { }
            assertEquals(listOf("POST", "GET", "GET", "GET"), script.calls.map { it.method })
        }
    }

    @Test fun replacementBetweenPriorityGroupsLeavesOnlyOnePossibleWrite() = runBlocking {
        val script = Scripted(loginOk(), pieceIdentity(), ok(""), pieceIdentity(43))
        val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        try {
            adapter.setFilePriorities(hash, mapOf(0 to ClientFilePriority.HIGH, 1 to ClientFilePriority.NORMAL))
            fail("Cannot continue across registrations")
        } catch (_: ClientWriteUncertainException) { }
        assertEquals(listOf("login", "info", "filePrio", "info"), script.calls.map { it.url.path.substringAfterLast('/') })
    }

    @Test fun reportedV2CannotReceiveAFileGroupOrPolicyCap() = runBlocking {
        val registration = pieceIdentity(v1 = "", v2 = hash + "e".repeat(24))
        val script = Scripted(loginOk(), registration, registration)
        val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        try {
            adapter.setUploadCapBytesPerSecond(hash, 1024L)
            fail("A locator cannot take a v1 policy cap")
        } catch (_: ClientRefusedException) { }
        try {
            adapter.setFilePriorities(hash, mapOf(0 to ClientFilePriority.HIGH))
            fail("A locator cannot take a v1 file priority")
        } catch (_: ClientRefusedException) { }
        assertEquals(listOf("POST", "GET", "GET"), script.calls.map { it.method })
    }

    @Test fun legacyMapChecksVersionStateAndFullV1Twice(): Unit = runBlocking {
        val properties = ok("""{"pieces_num":3,"total_size":49152}""")
        val paused = pieceIdentity(state = "pausedDL")
        val version = ok("v4.6.3")
        suspend fun read(script: Scripted) =
            QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script).readPieceMap(hash, "v4.6.3")
        val good = Scripted(loginOk(), paused, version, properties, ok("[2,0,2]"), paused, version, properties)
        assertEquals(listOf(1, 0, 1), requireNotNull(read(good)).ranges.map { it.downloaded })
        for (state in listOf("stalledDL", "downloading")) {
            val active = pieceIdentity(state = state)
            val script = Scripted(loginOk(), active, version, properties, ok("[2,1,2]"), active, version, properties)
            assertEquals(listOf(0, 1, 0), requireNotNull(read(script)).ranges.map { it.inProgress })
            assertNull(read(Scripted(loginOk(), active, version, properties, ok("[2,1,2]"), paused, version, properties)))
        }
        assertNull(read(Scripted(loginOk(), pieceIdentity(state = "forcedDL"))))
        assertNull(read(Scripted(loginOk(), pieceIdentity(v2 = hash + "e".repeat(24), state = "pausedDL"))))
        assertNull(read(Scripted(loginOk(), paused, version, properties, ok("[2,0,2]"), paused, ok("v5.1.0"))))
    }

    @Test fun pieceObservation510RequiresV1OnBothSidesOfTheRead(): Unit = runBlocking {
        val properties = ok("""{"pieces_num":3,"total_size":49152}""")
        val hybrid = pieceIdentity(v2 = hash + "e".repeat(24))
        suspend fun read(script: Scripted) =
            QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script).readPieceMap(hash, "v5.1.0")
        val good = Scripted(loginOk(), pieceIdentity(), properties, ok("[2,0,0]"), pieceIdentity(), properties)
        assertEquals(listOf(1, 0, 0), requireNotNull(read(good)).ranges.map { it.downloaded })
        val unsupported = Scripted(loginOk(), hybrid)
        assertNull(read(unsupported))
        assertEquals(2, unsupported.calls.size)
        val changed = Scripted(loginOk(), pieceIdentity(), properties, ok("[2,0,0]"), hybrid)
        assertNull(read(changed))
        assertEquals(5, changed.calls.size)
    }

    @Test fun pieceObservationUsesOnlyBoundedAuthenticatedExactReads() = runBlocking {
        val properties = ok("""{"pieces_num":3,"total_size":49152}""")
        val script = Scripted(loginOk(), pieceIdentity(), properties, ok("[2,0,2]"), pieceIdentity(), properties)
        val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        val map = requireNotNull(adapter.readPieceMap(hash, "v5.3.1"))
        assertEquals(3, map.pieceCount)
        assertEquals(listOf(1, 0, 1), map.ranges.map { it.downloaded })
        assertEquals(listOf(0, 1, 0), map.ranges.map { it.notDownloaded })
        val reads = script.calls.drop(1)
        assertEquals(listOf("torrents/info", "torrents/properties", "torrents/pieceStates", "torrents/info",
            "torrents/properties"), reads.map { it.url.path.substringAfter("/api/v2/") })
        assertEquals(listOf("hashes=$hash", "hash=$hash", "hash=$hash", "hashes=$hash", "hash=$hash"),
            reads.map { it.url.rawQuery })
        assertTrue(reads.all { it.method == "GET" && it.cookie == "SID=$sid" && it.body == null })
        assertEquals(QBittorrentClient.MAX_PIECE_RESPONSE, reads[2].maxResponseBytes)
    }

    @Test fun stoppedBep52MultiFileReportsRequireStableAlignedPathsRangesAndWantedFiles() = runBlocking {
        for (hybrid in listOf(false, true)) {
            val request = TorrentMetainfoBuilder.Request("two", listOf(
                TorrentMetainfoBuilder.Entry(listOf("a.bin"), 24777) { ByteArray(24777) { 1 }.inputStream() },
                TorrentMetainfoBuilder.Entry(listOf("inner", "b.bin"), 7377) { ByteArray(7377) { 2 }.inputStream() }
            ), pieceLength = 16384, hybrid = hybrid)
            val definition = TorrentMetainfoBuilder.buildForShare(request, v2Only = !hybrid).torrent
            val id = TorrentMetainfoReader.inspectV2(definition).identity
            val key = requireNotNull(id.v2).take(40)
            val claims = """"infohash_v1":"${id.v1.orEmpty()}","infohash_v2":"${id.v2}","total_size":49152,"save_path":"/downloads""""
            val info = """[{"hash":"$key",$claims,"added_on":42,"state":"stoppedUP","size":32154,"content_path":"/downloads/two"}]"""
            val props = """{$claims,"pieces_num":3,"piece_size":16384}"""
            val files = """[{"index":0,"name":"two/a.bin","size":24777,"piece_range":[0,1],"priority":1},
                {"index":1,"name":"two/inner/b.bin","size":7377,"piece_range":[2,2],"priority":1}]"""
            val version = ok("v5.3.1")
            val export = QBittorrentReadOnlyRpc.Response(200, "", raw = definition)
            val listed = QBittorrentReportedIdentity(key, id, 42L, "/downloads")
            /** The definition is the same in every run state, so only the registration, version and bytes decide. */
            fun sharing(version: String, lastVersion: String = version, rows: String = info, last: String = rows,
                        second: ByteArray = definition) = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"),
                Scripted(loginOk(), ok(rows), ok(version), export, ok(rows), ok(lastVersion), export.copy(raw = second), ok(last)))
            fun legacy(pieces: Boolean = false, state: String = "pausedDL", last: String = "v4.6.3"): QBittorrentClient {
                val paused = ok(info.replace("stoppedUP", state))
                val first = listOf(loginOk(), paused, ok(props), ok("v4.6.3"), export, ok(files))
                val middle = if (pieces) listOf(ok("[0,0,0]")) else emptyList()
                val after = listOf(paused, ok(props), ok(last), export, ok(files))
                return QBittorrentClient(RemoteCredentials(root, "alice", "disposable"),
                    Scripted(*(first + middle + after).toTypedArray()))
            }
            assertEquals(id, legacy(true).readPieceMap(key, "v4.6.3", listed)?.definition)
            assertNull(legacy(true).readPieceMap(key, "v4.6.3"))
            assertNull(legacy(true, "pausedUP").readPieceMap(key, "v4.6.3", listed))
            assertNull(legacy(true, last = "v5.1.0").readPieceMap(key, "v4.6.3", listed))
            assertEquals(2, legacy().reportedSearchFiles(listed, "v4.6.3")?.size)
            assertArrayEquals(TorrentMetainfoReader.trackerlessV2Copy(definition, id),
                sharing("v4.6.3", rows = info.replace("stoppedUP", "uploading")).trackerlessShareCopy(listed, "v4.6.3"))
            // 5.1.0 requires the full catalog registration. A bare locator remains v1-only.
            fun earlier(lastVersion: String = "v5.1.0", pieces: Boolean = false): QBittorrentClient {
                val first = listOf(loginOk(), ok(info), ok(props), ok("v5.1.0"), export, ok(files))
                val middle = if (pieces) listOf(ok("[2,2,2]")) else emptyList()
                val last = listOf(ok(info), ok(props), ok(lastVersion), export, ok(files))
                return QBittorrentClient(RemoteCredentials(root, "alice", "disposable"),
                    Scripted(*(first + middle + last).toTypedArray()))
            }
            assertEquals(id, earlier(pieces = true).readPieceMap(key, "v5.1.0", listed)?.definition)
            assertNull(earlier(pieces = true).readPieceMap(key, "v5.1.0"))
            assertNull(earlier("v5.3.1", pieces = true).readPieceMap(key, "v5.1.0", listed))
            assertEquals(2, earlier().reportedSearchFiles(listed, "v5.1.0")?.size)
            val stale = Scripted(loginOk(), ok(info))
            val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), stale)
            assertNull(adapter.reportedSearchFiles(listed.copy(addedSeconds = 43), "v5.1.0"))
            assertEquals(listOf("login", "info"), stale.calls.map { it.url.path.substringAfterLast('/') })
            val expired = Scripted(loginOk(), ok(info), ok("v5.1.0"),
                QBittorrentReadOnlyRpc.Response(403, ""))
            assertNull(QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), expired)
                .trackerlessShareCopy(listed, "v5.1.0"))
            assertEquals("export", expired.calls.last().url.path.substringAfterLast('/'))
            assertArrayEquals(TorrentMetainfoReader.trackerlessV2Copy(definition, id),
                sharing("v5.1.0").trackerlessShareCopy(listed, "v5.1.0"))
            assertNull(sharing("v5.1.0", "v5.3.1").trackerlessShareCopy(listed, "v5.1.0"))
            suspend fun read(last: String, after: String = info,
                             expected: QBittorrentReportedIdentity = listed): ReportedPieceMap? {
                val script = Scripted(loginOk(), ok(info), ok(props), version, export, ok(files), ok("[2,2,2]"),
                    ok(after), ok(props), version, export, ok(last))
                val report = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
                    .readPieceMap(key, "v5.3.1", expected)
                assertTrue(script.calls.drop(1).all { it.method == "GET" && it.body == null })
                return report
            }
            assertNull("another registration", sharing("v5.3.1").trackerlessShareCopy(listed.copy(addedSeconds = 41), "v5.3.1"))
            assertNull("replaced meanwhile", sharing("v5.3.1", last = info.replace("\"added_on\":42", "\"added_on\":43")).trackerlessShareCopy(listed, "v5.3.1"))
            assertNull("another definition", sharing("v5.3.1", second = definition.copyOf(definition.size - 1)).trackerlessShareCopy(listed, "v5.3.1"))
            suspend fun search(last: String, expected: QBittorrentReportedIdentity = listed,
                               api: String = "v5.3.1"): List<ClientFile>? {
                val script = Scripted(loginOk(), ok(info), ok(props), version, export, ok(files),
                    ok(info), ok(props), version, export, ok(last))
                val result = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
                    .reportedSearchFiles(expected, api)
                if (api != "v5.3.1") assertTrue(script.calls.isEmpty())
                assertTrue(script.calls.drop(1).all { it.method == "GET" && it.body == null })
                return result
            }
            assertEquals(listOf(ClientFile(0, "two/a.bin", 24777L, null, ClientFilePriority.NORMAL),
                ClientFile(1, "two/inner/b.bin", 7377L, null, ClientFilePriority.NORMAL)), search(files))
            assertNull(search(files, api = "v5.3.0"))
            assertNull(search(files, listed.copy(addedSeconds = 43)))
            assertNull(search(files.replace("inner/b.bin", "inner/c.bin")))
            assertNull(search(files.replace("[2,2]", "[1,2]")))
            assertNull(search(files.replace("\"priority\":1", "\"priority\":7")))
            val report = requireNotNull(read(files))
            assertEquals(id, report.definition)
            assertNull(read(files, expected = listed.copy(addedSeconds = 43)))
            assertNull(read(files, expected = listed.copy(place = "/other")))
            val digest = requireNotNull(id.v2)
            val changed = digest.dropLast(1) + if (digest.last() == '0') '1' else '0'
            assertNull(read(files, expected = listed.copy(identity = id.copy(v2 = changed))))
            assertEquals(3, report.ranges.sumOf { it.downloaded })
            assertNull(read(files.replace("inner/b.bin", "inner/c.bin")))
            assertNull(read(files.replace("[2,2]", "[1,2]")))
            assertNull(read(files.replace("7377", "7388")))
            assertNull(read(files.replace("\"priority\":1", "\"priority\":0")))
            assertNull(read(files.replace("\"priority\":1", "\"priority\":7")))
            assertNull(read(files, info.replace("32154", "49152")))
            assertNull(read(files, info.replace("49152", "32154")))
        }
    }

    @Test fun pureV2PadIsNeverCountedAsPayloadOrAcceptedWithoutAnExactRoster(): Unit = runBlocking {
        val name = "one.bin"
        val request = TorrentMetainfoBuilder.Request(name, listOf(
            TorrentMetainfoBuilder.Entry(listOf(name), 1024) { ByteArray(1024) { 3 }.inputStream() }
        ), pieceLength = 16384, hybrid = false)
        val original = TorrentMetainfoBuilder.buildForShare(request, v2Only = true).torrent
        val identity = TorrentMetainfoReader.inspectV2(original).identity
        val digest = requireNotNull(identity.v2)
        val hash = digest.take(40)
        val listed = QBittorrentReportedIdentity(hash, identity, 42, "/data")
        val fields = """"infohash_v1":"","infohash_v2":"$digest","total_size":16384,"save_path":"/data","download_path":""""".trim()
        val props = """{$fields,"pieces_num":1,"piece_size":16384}"""
        val bytes = QBittorrentReadOnlyRpc.Response(200, "", raw = original)
        val files = """[{"index":0,"name":"one.bin","size":1024,"piece_range":[0,0],"priority":1}]"""
        for (version in listOf("v4.6.3", "v5.1.0", "v5.1.4", "v5.3.1")) {
            val state = if (version == "v4.6.3") "pausedDL" else "stoppedDL"
            val row = """[{"hash":"$hash",$fields,"added_on":42,"state":"$state","size":1024,"content_path":"/data/one.bin"}]"""
            fun client(map: Boolean, final: String = files, after: String = row): QBittorrentClient {
                val first = listOf(loginOk(), ok(row), ok(props), ok(version), bytes, ok(files))
                val middle = if (map) listOf(ok("[0]")) else emptyList()
                val second = listOf(ok(after), ok(props), ok(version), bytes, ok(final))
                return QBittorrentClient(RemoteCredentials(root, "alice", "disposable"),
                    Scripted(*(first + middle + second).toTypedArray()))
            }
            assertEquals(1024L, client(false).reportedSearchFiles(listed, version)?.single()?.sizeBytes)
            assertEquals(identity, client(true).readPieceMap(hash, version, listed)?.definition)
            assertNull(client(true, files.replace("1024", "16384")).readPieceMap(hash, version, listed))
            assertNull(client(false, after = row.replace("1024", "16384")).reportedSearchFiles(listed, version))
        }
    }

    @Test fun stoppedBep52MapRequiresTheCompleteExportAndBothDigestsAcrossTheRead() = runBlocking {
        for (hybrid in listOf(false, true)) {
            val name = "independent.bin"
            val request = TorrentMetainfoBuilder.Request(name, listOf(
                TorrentMetainfoBuilder.Entry(listOf(name), 32768) { ByteArray(32768) { it.toByte() }.inputStream() }
            ), pieceLength = 16384, hybrid = hybrid)
            val original = TorrentMetainfoBuilder.buildForShare(request, v2Only = !hybrid)
            val id = TorrentMetainfoReader.inspectV2(original.torrent).identity
            val v2 = requireNotNull(id.v2)
            val key = v2.take(40)
            val v1 = id.v1.orEmpty()
            val claims = """"infohash_v1":"$v1","infohash_v2":"$v2""""
            val info = """[{"hash":"$key",$claims,"added_on":42,"state":"stoppedDL",
                "total_size":32768,"save_path":"/downloads","content_path":"/downloads/temp/independent.bin"}]"""
            val props = """{$claims,"pieces_num":2,"piece_size":16384,"total_size":32768}"""
            val version = ok("v5.3.1")
            val bytes = QBittorrentReadOnlyRpc.Response(200, "", raw = original.torrent)
            fun wire(last: List<QBittorrentReadOnlyRpc.Response>) = Scripted(loginOk(), ok(info),
                ok(props), version, bytes, ok("[2,0]"), *last.toTypedArray())
            suspend fun read(script: Scripted) = QBittorrentClient(
                RemoteCredentials(root, "alice", "disposable"), script).readPieceMap(key, "v5.3.1")
            val script = wire(listOf(ok(info), ok(props), version, bytes))
            val report = requireNotNull(read(script))
            assertEquals(id, report.definition)
            assertEquals(listOf(1, 0), report.ranges.map { it.downloaded })
            assertEquals(2, script.calls.count { it.url.path.endsWith("/export") && it.url.rawQuery == "hash=$key" })
            assertTrue(script.calls.drop(1).all { it.method == "GET" && it.body == null })
            val listed = QBittorrentReportedIdentity.roster(org.json.JSONArray(info)).values.single()
            val temp = """"download_path":"/downloads/temp""""
            val row = info.replace("\"added_on\"", "$temp,\"size\":32768,\"added_on\"")
            val properties = props.dropLast(1) + """,$temp,"save_path":"/downloads"}"""
            val files = """[{"index":0,"name":"independent.bin","size":32768,"piece_range":[0,1],"priority":1,"progress":1}]"""
            suspend fun search(lastFiles: String, lastRow: String = row, lastProperties: String = properties): List<ClientFile>? {
                val responses = Scripted(loginOk(), ok(row), ok(properties), version, bytes, ok(files),
                    ok(lastRow), ok(lastProperties), version, bytes, ok(lastFiles))
                val results = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), responses)
                    .reportedSearchFiles(listed, "v5.3.1")
                assertTrue(responses.calls.drop(1).all { it.method == "GET" && it.body == null })
                return results
            }
            val single = requireNotNull(search(files)).single()
            assertEquals("independent.bin", single.path)
            assertEquals(32768L, single.sizeBytes)
            assertNull(single.completedBytes)
            assertNull(search(files.replace("[0,1]", "[1,1]")))
            assertNull(search(files.replace("independent.bin", "changed.bin")))
            assertNull(search(files.replace("\"priority\":1", "\"priority\":0")))
            assertNull(search(files, row.replace("/temp/", "/elsewhere/")))
            assertNull(search(files, lastProperties = properties.replace("/temp", "/elsewhere")))
            val changed = v2.dropLast(1) + if (v2.last() == 'a') "b" else "a"
            val damaged = original.torrent.copyOf().apply { this[lastIndex - 3] = (this[lastIndex - 3].toInt() xor 1).toByte() }
            for (after in listOf(
                listOf(ok(info.replace(v2, changed)), ok(props.replace(v2, changed)), version, bytes),
                listOf(ok(info.replace("stoppedDL", "downloading")), ok(props), version, bytes),
                listOf(ok(info), ok(props.replace("16384", "32768")), version, bytes),
                listOf(ok(info), ok(props), ok("v5.3.0"), bytes),
                listOf(ok(info), ok(props), version, bytes.copy(raw = damaged)),
                listOf(ok(info.replace("/temp/", "/other/")), ok(props), version, bytes),
                listOf(ok(info.replace("42,", "43,")), ok(props), version, bytes)
            )) assertNull(read(wire(after)))
        }
    }

    @Test fun pieceObservationRejectsAmbiguousDefinitionsAndMalformedStates() = runBlocking {
        val properties = ok("""{"pieces_num":3,"total_size":49152}""")
        val cases = listOf(
            listOf(pieceIdentity(v1 = "b".repeat(40))),
            listOf(pieceIdentity(v2 = "b".repeat(64))),
            listOf(pieceIdentity(), ok("""{"pieces_num":${ReportedPieceMap.MAX_PIECES + 1},"total_size":49152}""")),
            listOf(pieceIdentity(), ok("""{"pieces_num":3,"total_size":49151}""")),
            listOf(pieceIdentity(), properties, ok("[2,9,2]")),
            listOf(pieceIdentity(), properties, ok("[2,1.0,2]")),
            listOf(pieceIdentity(), properties, ok("[2,2]")),
            listOf(pieceIdentity(), properties, ok("[2,1,2]"), pieceIdentity(43), properties)
        )
        for (replies in cases) {
            val script = Scripted(loginOk(), *replies.toTypedArray())
            val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
            assertNull(adapter.readPieceMap(hash, "v5.3.1"))
            assertTrue(script.calls.size <= replies.size + 1)
            assertTrue(script.calls.drop(1).all { it.method == "GET" })
        }
        val unsupported = Scripted()
        assertNull(QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), unsupported)
            .readPieceMap(hash, "v5.3.0"))
        assertTrue(unsupported.calls.isEmpty())
    }

    @Test fun effectiveBandwidthUsesOnlyBoundedAuthenticatedAccessors() = runBlocking {
        val script = Scripted(loginOk(), ok("1"), ok("8192\n"), ok("0"), ok("1"), ok("8192"), ok("0"))
        val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        assertEquals(EffectiveBandwidth(true, 8192, 0), adapter.effectiveBandwidth())
        val expected = listOf("speedLimitsMode", "downloadLimit", "uploadLimit")
        val reads = script.calls.drop(1)
        assertEquals(expected + expected, reads.map { it.url.path.substringAfterLast('/') })
        assertTrue(reads.all {
            it.url.toString().startsWith(root + "api/v2/transfer/") && it.url.rawQuery == null &&
                it.method == "GET" && it.body == null && it.cookie == "SID=$sid" && it.maxResponseBytes == 32
        })
    }

    @Test fun effectiveBandwidthRefusesChangingMalformedAndOversizedObservations() = runBlocking {
        val replies = listOf(
            listOf("0", "8192", "0", "1", "1024", "0"),
            listOf("0", "8192", "0", "0", "8192", "1024"),
            listOf("2"), listOf("1", "-1"), listOf("0", "9223372036854775808"),
            listOf("0", " ".repeat(32) + "0"), listOf("1", "8192", "2.5")
        )
        for (bodies in replies) {
            val script = Scripted(loginOk(), *bodies.map(::ok).toTypedArray())
            val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
            assertNull(adapter.effectiveBandwidth())
            assertEquals(bodies.size + 1, script.calls.size)
        }
    }

    private val secretPreferences = """{"proxy_password":"proxy-secret","mail_notification_password":"mail-secret",
        "dyndns_password":"dyndns-secret","scheduler_enabled":false,"dl_limit":72704,"up_limit":44032,
        "alt_dl_limit":19456,"alt_up_limit":0}"""

    private fun effective(mode: String, download: String, upload: String) =
        List(2) { listOf(ok(mode), ok(download), ok(upload)) }.flatten()

    @Test fun configuredBandwidthKeepsOnlyRatesCorroboratedByTheActiveMode() = runBlocking {
        for ((mode, download, upload) in listOf(Triple("0", "72704", "44032"), Triple("1", "19456", "0"))) {
            val script = Scripted(loginOk(), *effective(mode, download, upload).toTypedArray(),
                ok(secretPreferences), *effective(mode, download, upload).toTypedArray())
            val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
            val configured = requireNotNull(adapter.nativeBandwidth())
            assertEquals(NativeBandwidth(NativeBandwidth.Limit(true, 72704, 0), NativeBandwidth.Limit(true, 44032, 0),
                NativeBandwidth.Alternate(mode == "1", 19456, 0, zeroIsUnlimited = true), 1024), configured)
            // The parsed reply's other members, including stored passwords, are not retained.
            assertFalse(configured.toString().contains("secret"))
            val preferences = script.calls.single { it.url.path.endsWith("/app/preferences") }
            assertEquals(QBittorrentClient.PREFERENCES_MAX_BYTES, preferences.maxResponseBytes)
            assertTrue(preferences.method == "GET" && preferences.body == null && preferences.url.rawQuery == null)
            assertEquals(14, script.calls.size)
            assertTrue(script.calls.none { it.method != "GET" && !it.url.path.endsWith("/auth/login") })
        }
    }

    @Test fun configuredBandwidthRefusesUncorroboratedAmbiguousAndMalformedPreferences() = runBlocking {
        val normal = effective("0", "72704", "44032")
        fun prefs(dl: String = "72704", up: String = "44032", altDl: String = "19456", altUp: String = "0") =
            ok("""{"dl_limit":$dl,"up_limit":$up,"alt_dl_limit":$altDl,"alt_up_limit":$altUp}""")
        val cases = listOf(
            normal + prefs(dl = "73728") + normal,                      // active mode disagrees
            normal + prefs() + effective("1", "19456", "0"),            // mode changed across the read
            normal + prefs(dl = "72703") + normal,                      // not whole KiB
            normal + prefs(altUp = "-1") + normal,                      // undocumented encoding
            normal + prefs(altDl = "19456.0") + normal,                 // not an exact integer
            normal + prefs(up = "\"44032\"") + normal,                 // wrong type
            normal + ok("""{"dl_limit":72704,"dl_limit":72704,"up_limit":44032,"alt_dl_limit":19456,"alt_up_limit":0}""") + normal,
            normal + ok("""{"dl_limit":72704,"up_limit":44032,"alt_dl_limit":19456}""") + normal,
            normal + ok("""{"dl_limit":72704,"proxy_password":"proxy-secret"""") + normal,
            normal + ok("[]") + normal,
            normal + ok(" ".repeat(QBittorrentClient.PREFERENCES_MAX_BYTES + 1)) + normal,
        )
        for (replies in cases) {
            val script = Scripted(loginOk(), *replies.toTypedArray())
            val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
            assertNull(adapter.nativeBandwidth())
            assertTrue(script.calls.none { it.method != "GET" && !it.url.path.endsWith("/auth/login") })
        }
    }

    private fun downloadPrefs(pausedKeys: String) = ok("""{"save_path":"/srv/qb","temp_path_enabled":false,
        "temp_path":"/srv/qb/temp",$pausedKeys"preallocate_all":false,"incomplete_files_ext":true}""")

    @Test fun pausedStartUsesTheOneKeyThisVersionReportsAndRefusesAmbiguity() = runBlocking {
        for ((keys, expected) in listOf(""""start_paused_enabled":true,""" to true, """"add_stopped_enabled":false,""" to false)) {
            val script = Scripted(loginOk(), downloadPrefs(keys))
            assertEquals(expected, QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
                .nativeDownloads()?.addPaused)
        }
        for (keys in listOf("", """"start_paused_enabled":true,"add_stopped_enabled":true,""")) {
            val script = Scripted(loginOk(), downloadPrefs(keys))
            assertNull(QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script).nativeDownloads())
        }
    }

    @Test fun queueDefaultUsesOneBooleanAndRequiresAnObservedPreference() = runBlocking {
        fun prefs(on: Boolean) = downloadPrefs(""""add_stopped_enabled":false,"add_to_top_of_queue":$on,""")
        val script = Scripted(loginOk(), prefs(false), prefs(false), ok(""), prefs(true))
        val client = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        val before = requireNotNull(client.nativeDownloads())
        val editor = ClientDownloadsEditor(client, 1, 0)
        assertTrue(editor.apply(before.copy(queueNewFirst = null), DownloadsField.QUEUE_NEW_FIRST, true)
            is SettingEditOutcome.Refused)
        assertTrue(editor.apply(before, DownloadsField.QUEUE_NEW_FIRST, true) is SettingEditOutcome.Verified)
        val write = script.calls.single { it.url.path.endsWith("/app/setPreferences") }
        assertEquals("json=" + java.net.URLEncoder.encode("""{"add_to_top_of_queue":true}""", "UTF-8"),
            String(requireNotNull(write.body)))
    }

    @Test fun downloadDefaultRefusesLateDriftAndNeverResubmitsAfterSessionRejection() = runBlocking {
        val before = downloadPrefs(""""add_stopped_enabled":false,""")
        for (after in listOf(before, downloadPrefs(""""add_stopped_enabled":true,"""),
            downloadPrefs(""""add_stopped_enabled":false,"start_paused_enabled":0,"""))) {
            val script = Scripted(loginOk(), before, after, QBittorrentReadOnlyRpc.Response(403, ""), loginOk(), ok(""))
            val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
            val reviewed = requireNotNull(adapter.nativeDownloads())
            try {
                adapter.setNativeDownloads(reviewed, DownloadsField.ADD_PAUSED, true)
                fail("A changed or expired review must not succeed")
            } catch (_: ClientRefusedException) { }
            assertEquals(if (after === before) 1 else 0, script.calls.count { it.url.path.endsWith("/setPreferences") })
            assertEquals(1, script.calls.count { it.url.path.endsWith("/login") })
        }
    }

    @Test fun aPausedStartWriteTargetsOnlyTheReportedKey() = runBlocking {
        val script = Scripted(loginOk(), downloadPrefs(""""add_stopped_enabled":false,"""), ok(""))
        val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        adapter.setNativeDownloads(NativeDownloads("/srv/qb", NativeDownloads.Directory(false, "/srv/qb/temp"), false, false, true), DownloadsField.ADD_PAUSED, true)
        val write = script.calls.last()
        assertEquals("POST", write.method)
        assertEquals("json=" + java.net.URLEncoder.encode("""{"add_stopped_enabled":true}""", "UTF-8"),
            String(requireNotNull(write.body)))
        val ambiguous = Scripted(loginOk(), downloadPrefs(""))
        val refused = try {
            QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), ambiguous)
                .setNativeDownloads(NativeDownloads("/srv/qb", NativeDownloads.Directory(false, "/srv/qb/temp"), false, false, true), DownloadsField.ADD_PAUSED, true)
            false
        } catch (_: ClientRefusedException) { true }
        assertTrue(refused)
        assertTrue(ambiguous.calls.none { it.method == "POST" && !it.url.path.endsWith("/auth/login") })
    }

    @Test fun searchClassifiesWireAndRosterLimitsWithoutChangingOrdinaryFiles() = runBlocking {
        val rows = """[{"index":0,"name":"a.bin","size":1,"progress":0,"priority":1},{"index":1,"name":"b.bin","size":2,"progress":0,"priority":1}]"""
        val script = Scripted(loginOk(), ok(rows), ok(rows), ok(rows),
            ok(" ".repeat(QBittorrentReadOnlyRpc.MAX_BODY + 1)), ok(rows))
        val adapter = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        assertEquals(2, adapter.searchFiles(hash, 2).size)
        try {
            adapter.searchFiles(hash, 1)
            fail("over-budget roster")
        } catch (_: FileSearchLimitReached) {}
        try {
            adapter.searchFiles(hash, 2)
            fail("over-budget wire body")
        } catch (_: FileSearchLimitReached) {}
        assertEquals(2, adapter.files(hash).size)
        assertEquals(listOf(true, true, true, true, false), script.calls.drop(1).map { it.searchBounded })
        assertEquals(listOf("hash=$hash", "hash=$hash&indexes=1", "hash=$hash", "hash=$hash", "hash=$hash"),
            script.calls.drop(1).map { it.url.rawQuery })
        assertTrue(script.calls.drop(1).all { it.method == "GET" })
    }

    @Test fun searchChecksTheSuccessorEvenWhenTheOmittedFileIsEmpty() = runBlocking {
        val first = """{"index":0,"name":"a.bin","size":1,"progress":0,"priority":1}"""
        val empty = """{"index":1,"name":"empty.bin","size":0,"progress":1,"priority":1}"""
        val boundary = QBittorrentReadOnlyRpc.Response(409, "Index 2 is out of bounds.")
        val truncated = Scripted(loginOk(), ok("[$first]"), ok("[$first]"), ok("[$empty]"))
        val clean = Scripted(loginOk(), ok("[$first,$empty]"), ok("[$empty]"), boundary)
        val otherFailure = Scripted(loginOk(), ok("[$first,$empty]"), ok("[$empty]"),
            QBittorrentReadOnlyRpc.Response(404, "Unknown torrent"))
        fun adapter(script: Scripted) = QBittorrentClient(RemoteCredentials(root, "alice", "disposable"), script)
        try {
            adapter(truncated).searchFiles(hash, 2)
            fail("omitted empty tail admitted")
        } catch (_: IOException) {}
        assertEquals(listOf("a.bin", "empty.bin"), adapter(clean).searchFiles(hash, 2).map { it.path })
        try {
            adapter(otherFailure).searchFiles(hash, 2)
            fail("404 admitted as a roster boundary")
        } catch (_: ClientRefusedException) {}
        assertEquals(listOf("hash=$hash", "hash=$hash&indexes=0", "hash=$hash&indexes=1"),
            truncated.calls.drop(1).map { it.url.rawQuery })
        assertEquals(listOf("hash=$hash", "hash=$hash&indexes=1", "hash=$hash&indexes=2"),
            clean.calls.drop(1).map { it.url.rawQuery })
    }

    @Test fun swarmFieldsAreOptionalAndAnOddValueIsUnknownNotAFailedRead() = runBlocking {
        val good = row(hash).replace("\"save_path\"", "\"num_seeds\":2,\"num_leechs\":3,\"num_complete\":40," +
            "\"num_incomplete\":-1,\"availability\":1.5,\"save_path\"")
        val odd = row("b".repeat(40)).replace("\"save_path\"", "\"num_seeds\":\"two\",\"num_leechs\":1.5," +
            "\"num_complete\":-1,\"availability\":-1,\"save_path\"")
        val inventory = client(Scripted(loginOk(), ok("v5.0.2"), ok("2.9.3"), ok("[$good,$odd," + row("c".repeat(40)) + "]")))
            .inspect().torrents
        val facts = requireNotNull(inventory[0].swarm)
        assertEquals("qBittorrent", facts.source)
        assertEquals("connected = seeds + leechers", 5, facts.connectedPeers)
        assertEquals(2, facts.connectedSeeds)
        assertEquals(40, facts.trackerReportedSeeds)
        assertNull("-1 is unknown, not zero", facts.trackerReportedLeechers)
        assertEquals(1_500, facts.availabilityThousandths)
        assertNull("odd values everywhere: no facts, but the row is still read", inventory[1].swarm)
        assertEquals(40L, inventory[1].completedBytes)
        assertNull("an older qBittorrent without the fields reports nothing", inventory[2].swarm)
    }

    @Test fun oneLoginAndCompleteReadOnlyInventoryStayAtOneVerifiedOrigin() = runBlocking {
        val script = Scripted(loginOk(), ok("v5.0.2"), ok("2.9.3"), ok("[" + row(hash) + "]"))
        val snapshot = client(script).inspect()
        assertEquals("v5.0.2", snapshot.applicationVersion)
        assertEquals("2.9.3", snapshot.webApiVersion)
        assertEquals(hash, snapshot.torrents.single().hash)
        assertEquals(100L, snapshot.torrents.single().selectedSizeBytes)
        assertEquals(200L, snapshot.torrents.single().totalSizeBytes)
        assertEquals(40L, snapshot.torrents.single().completedBytes)
        assertEquals("stalledDL", snapshot.torrents.single().state)
        assertEquals(listOf("auth/login", "app/version", "app/webapiVersion", "torrents/info"),
            script.calls.map { it.url.path.substringAfter("/api/v2/") })
        assertEquals(listOf("POST", "GET", "GET", "GET"), script.calls.map { it.method })
        assertNull(script.calls.first().cookie)
        assertEquals(listOf("SID=$sid", "SID=$sid", "SID=$sid"),
            script.calls.drop(1).map { it.cookie })
        assertTrue(script.calls.all { it.url.host == "seedbox.example" &&
            it.url.path.startsWith("/clients/secondary/api/v2/") &&
            it.origin == "https://seedbox.example" })
        assertTrue(script.calls[0].body!!.toString(Charsets.UTF_8).contains("password=top-secret%2Bpassword"))
        assertFalse(script.calls[0].toString().contains("top-secret"))
        assertFalse(script.calls[1].toString().contains(sid))
        assertNull(script.calls.last().url.rawQuery)
    }

    @Test fun modernPortQualifiedCookieIsRetainedAtExactClientWithoutFallback() = runBlocking {
        val login = QBittorrentReadOnlyRpc.Response(200, "Ok.",
            mapOf("Set-Cookie" to listOf("QBT_SID_8080=" + sid + "; Path=/; HttpOnly")))
        val script = Scripted(login, ok("v5.3.0"), ok("2.14"), ok("[" + row(hash) + "]"))
        val inventory = client(script).inspect()
        assertEquals(1, inventory.torrents.size)
        assertEquals(listOf("QBT_SID_8080=" + sid, "QBT_SID_8080=" + sid, "QBT_SID_8080=" + sid),
            script.calls.drop(1).map { it.cookie })
        assertTrue(script.calls.drop(1).all { it.url.host == "seedbox.example" })
    }

    /** Real qBittorrent 4.6.3 issues base64 SIDs (observed "Me4t...+IQEw..."). */
    @Test fun base64SessionIdFromRealQBittorrentIsAccepted() = runBlocking {
        val real = "Me4t0iZ67a+IQEwSgboYi+L6e6Q7/AeZ"
        val script = Scripted(QBittorrentReadOnlyRpc.Response(200, "Ok.",
            mapOf("Set-Cookie" to listOf("SID=$real; HttpOnly; path=/; SameSite=Strict"))),
            ok("v4.6.3"), ok("2.9.3"), ok("[]"))
        assertTrue(client(script).inspect().torrents.isEmpty())
        assertEquals("SID=$real", script.calls[1].cookie)
    }

    /** Real Seedhost qBittorrent (2026-11-18, run 44218290539) answered login with 204 No Content. */
    @Test fun noContentLoginWithOneSessionCookieIsAccepted() = runBlocking {
        val script = Scripted(QBittorrentReadOnlyRpc.Response(204, "",
            mapOf("Set-Cookie" to listOf("SID=$sid; HttpOnly; path=/"))), ok("v5.1.2"), ok("2.11.4"), ok("[]"))
        assertEquals("v5.1.2", client(script).inspect().applicationVersion)
        // 204 without a session cookie still never authorizes a read.
        val noCookie = Scripted(QBittorrentReadOnlyRpc.Response(204, ""))
        assertThrows(IOException::class.java) { runBlocking { client(noCookie).inspect() } }
        assertEquals(1, noCookie.calls.size)
    }

    @Test fun http200CanBeFailedLoginAndNeverAuthorizeRead() = runBlocking {
        val failed = listOf(
            QBittorrentReadOnlyRpc.Response(200, "Fails."),
            QBittorrentReadOnlyRpc.Response(403, ""),
            QBittorrentReadOnlyRpc.Response(200, "Ok."),
            QBittorrentReadOnlyRpc.Response(200, "Ok.", mapOf("Set-Cookie" to listOf("SID=short"))),
            QBittorrentReadOnlyRpc.Response(200, "Ok.", mapOf("Set-Cookie" to listOf("QBT_SID_bad=" + sid))),
            QBittorrentReadOnlyRpc.Response(200, "Ok.", mapOf("Set-Cookie" to listOf("QBT_SID_8080=" + sid, "SID=" + sid))),
            QBittorrentReadOnlyRpc.Response(200, "Ok.", mapOf("Set-Cookie" to listOf(
                "SID=$sid; path=/", "SID=secondSession01234567890; path=/")))
        )
        for (failure in failed) {
            val script = Scripted(failure)
            try { client(script).inspect(); fail("Unverified login accepted") }
            catch (expected: IOException) { assertEquals(1, script.calls.size) }
        }
    }

    @Test fun redirectsAndExpiredSessionsNeverTriggerCrossAccountOrLoginRetry() = runBlocking {
        val redirect = Scripted(QBittorrentReadOnlyRpc.Response(302, ""))
        try { client(redirect).inspect(); fail("Login redirect accepted") }
        catch (expected: IOException) { assertEquals(1, redirect.calls.size) }
        val expired = Scripted(loginOk(), ok("v5"), QBittorrentReadOnlyRpc.Response(401, ""))
        try { client(expired).inspect(); fail("Expired SID accepted") }
        catch (expected: IOException) {
            assertEquals(3, expired.calls.size)
            assertEquals("GET", expired.calls.last().method)
        }
    }

    @Test fun unknownOptionalCountersStayUnknownAndInventoryIsNeverImplicitlyFiltered() = runBlocking {
        val sparse = """{"hash":"$hash","name":"Pending","state":"metaDL","size":0}"""
        val script = Scripted(loginOk(), ok("v5"), ok("2.9"), ok("[$sparse]"))
        val snapshot = client(script).inspect()
        assertNull(snapshot.torrents.single().completedBytes)
        assertNull(snapshot.torrents.single().totalSizeBytes)
        assertNull(snapshot.torrents.single().reportedSavePath)
        assertEquals("torrents/info", script.calls.last().url.path.substringAfter("/api/v2/"))
        assertNull(script.calls.last().url.rawQuery)
    }

    @Test fun realPendingMagnetWithUnknownTotalSizeDoesNotBlankTheInventory() = runBlocking {
        // Observed on real qBittorrent 4.6.3 for a stopped magnet without metadata.
        val pending = """{"hash":"$hash","name":"$hash","state":"pausedDL","size":0,"total_size":-1,
            "completed":0,"dlspeed":0,"upspeed":0,"save_path":"/srv/seedbox"}"""
        val other = row("b".repeat(40))
        val snapshot = client(Scripted(loginOk(), ok("v5"), ok("2.9"), ok("[$pending,$other]"))).inspect()
        assertEquals(2, snapshot.torrents.size)
        assertNull(snapshot.torrents.first { it.hash == hash }.totalSizeBytes)
        assertEquals(false, snapshot.torrents.first { it.hash == hash }.hasMetadata)
        assertNull(snapshot.torrents.first { it.hash != hash }.hasMetadata)
        // Only the documented -1 means unknown; other negatives still fail closed.
        val script = Scripted(loginOk(), ok("v5"), ok("2.9"),
            ok("""[{"hash":"$hash","name":"x","size":0,"total_size":-2,"state":"pausedDL"}]"""))
        try { client(script).inspect(); fail("Unsafe inventory accepted") } catch (expected: IOException) { }
    }

    @Test fun duplicatesMalformedRowsAndNonNumericCountersFailClosed() = runBlocking {
        val invalid = listOf(
            "[" + row(hash) + "," + row(hash) + "]",
            """{"torrents":[]}""",
            """[{"hash":"invalid","name":"x","size":1,"state":"stalledDL"}]""",
            """[{"hash":"$hash","name":"x","size":-1,"state":"stalledDL"}]""",
            """[{"hash":"$hash","name":"x","size":"500","state":"stalledDL"}]""",
            """[{"hash":"$hash","name":"x","size":1,"state":null}]"""
        )
        for (body in invalid) {
            val script = Scripted(loginOk(), ok("v5"), ok("2.9"), ok(body))
            try { client(script).inspect(); fail("Unsafe inventory accepted") }
            catch (expected: IOException) { assertEquals(4, script.calls.size) }
        }
    }

    @Test fun dangerousEndpointsAreRejectedBeforeSendingCredentials() {
        val urls = listOf(
            "http://public.example/qbittorrent/",
            "https://alice:secret@seedbox.example/qbittorrent/",
            "https://seedbox.example/qbittorrent/?key=secret",
            "https://seedbox.example/qbittorrent/%2Fwrong/",
            "https://seedbox.example/qbittorrent/%252fother/",
            "https://seedbox.example/qbittorrent/../other/",
            "https://seedbox.example/qbittorrent"
        )
        for (url in urls) {
            try { client(Scripted(), url); fail("Unsafe qBittorrent root accepted") }
            catch (expected: IllegalArgumentException) {
                assertFalse(expected.message.orEmpty().contains("secret"))
                assertFalse(expected.message.orEmpty().contains(url))
            }
        }
    }
}
