package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BiglyBtReadOnlyRpcTest {
    @Test fun exactEngineIdentityAndPartialRowsKeepReportedValuesSeparate() = runBlocking {
        val calls = mutableListOf<String>()
        val first = row("A".repeat(40), 10)
        val partial = row("E".repeat(40), 11, partial = true)
        val snapshot = adapter(calls, inventory = """{"torrents":[$first,$partial]}""").inspect()
        assertEquals("4.2.0.0", snapshot.engineVersion)
        assertEquals("1.3.3", snapshot.webUiVersion)
        val (full, pending) = snapshot.jobs
        assertEquals("A".repeat(40), full.reportedHash)
        assertEquals("Café  Sample", full.name)
        assertEquals("/fixture/Exact Place", full.reportedDirectory)
        assertEquals(1024L, full.totalBytes)
        assertEquals(512L, full.selectedBytes)
        assertEquals(256L, full.selectedCompletedBytes)
        assertFalse(pending.metadataKnown)
        assertNull(pending.reportedDirectory)
        assertNull(pending.totalBytes)
        assertNull(pending.selectedCompletedBytes)
        assertEquals(0L, pending.downloadBytesPerSecond)
        assertEquals(listOf("session-get", "session-get", "session-get", "torrent-get"), calls)
    }

    @Test fun monitoringSeesPrivateAndErroredJobsAndCanOnlyList() = runBlocking {
        fun job(n: Int, left: Int, status: Int, error: Int) = JSONObject(row("%040x".format(n), n))
            .put("sizeWhenDone", 1024).put("leftUntilDone", left).put("status", status).put("error", error).put("isPrivate", true)
        val jobs = listOf(job(1, 0, 6, 0), job(2, 256, 4, 0), job(3, 0, 6, 3), job(4, 0, 2, 0),
            JSONObject(row("E".repeat(40), 5, partial = true)).put("error", 0))
        val client = io.github.gamesbyian.chunks.BiglyMonitorClient(adapter(mutableListOf(), inventory = """{"torrents":$jobs}"""))
        val listed = client.torrents()
        assertEquals("a job without metadata is left out", listOf(ClientRunState.SEEDING, ClientRunState.DOWNLOADING,
            ClientRunState.ERROR, ClientRunState.CHECKING), listed.map { it.runState })
        assertEquals("%040x".format(1), listed.single {
            io.github.gamesbyian.chunks.media.CompletionHandoff.finished(it, client.kind) }.hash)
        assertNull("totals BiglyBT did not report stay unknown", client.trafficTotals())
        assertTrue(runCatching { client.setStarted(listed.first().hash, false) }.exceptionOrNull() is ClientRefusedException)
        val unknown = job(6, 0, 6, 9)
        assertRefused { io.github.gamesbyian.chunks.BiglyMonitorClient(
            adapter(mutableListOf(), inventory = """{"torrents":[$unknown]}""")).torrents() }
    }

    @Test fun refusesTransmissionLookalikesAndMixedOrAmbiguousInventory() = runBlocking {
        val versionCalls = mutableListOf<String>()
        assertRefused {
            adapter(versionCalls, version = VERSION.replace("biglybt-version", "az-version")).inspect()
        }
        assertTrue(versionCalls.all { it == "session-get" })

        val a = row("a".repeat(40), 1)
        val bad = listOf(
            """{"torrents":[$a,${row("A".repeat(40), 3)}]}""",
            """{"torrents":[$a,${row("B".repeat(40), 1)}]}""",
            """{"torrents":[${a.replace("\"id\":1", "\"id\":99,\"id\":1")}]}""",
            """{"torrents":[${a.replace("\"leftUntilDone\":256", "\"leftUntilDone\":1025")}]}"""
        )
        bad.forEach { invalid -> assertRefused { adapter(mutableListOf(), inventory = invalid).inspect() } }
    }

    @Test fun catalogRequiresStablePublicV1EvidenceForEveryRegistration() = runBlocking {
        val hash = "a".repeat(40)
        val link = "magnet:?xt=urn:btih:$hash&dn=Caf%C3%A9&tr=https%3A%2F%2Fprivate.invalid"
        val valid = JSONObject(row(hash, 10)).put("isPrivate", false).put("addedDate", 1234)
            .put("error", 0).put("magnetLink", link)
        fun roster(other: JSONObject) = """{"torrents":[$valid,$other]}"""
        val calls = mutableListOf<String>()
        val client = adapter(calls, inventory = """{"torrents":[$valid]}""",
            catalog = { tag -> """{"torrents":[${JSONObject(valid.toString()).put("rateDownload", tag)}]}""" })
        assertNull(client.inspect().jobs.single().catalogIdentity)
        calls.clear()
        val job = client.transfers().jobs.single()
        assertEquals(hash, job.catalogIdentity?.v1)
        assertEquals(22L, job.downloadBytesPerSecond)
        assertFalse(job.toString().contains("private.invalid"))
        assertEquals(listOf("session-get", "session-get", "session-get", "torrent-get", "torrent-get"), calls)
        val second = "b".repeat(40)
        val topic = link.replace(hash, second)
        fun other() = JSONObject(valid.toString()).put("hashString", second).put("id", 11).put("magnetLink", topic)
        val extra = "xt=urn:btmh:1220" + second + "c".repeat(24)
        listOf(other().put("isPrivate", true), other().put("metadataPercentComplete", 0),
            other().put("addedDate", 0), other().put("error", -1), other().put("magnetLink", link),
            other().put("magnetLink", "$topic&$extra"), other().put("magnetLink", "$topic;$extra"),
            other().put("magnetLink", "$topic&%78t=extra"), other().put("magnetLink", "$topic%0"))
            .forEach { bad -> assertRefused { adapter(mutableListOf(), inventory = roster(bad)).transfers() } }
        assertRefused {
            adapter(mutableListOf(), catalog = { tag -> roster(other().put("addedDate", tag)) }).transfers()
        }
    }

    @Test fun aWholeInventoryKeepsPrivateJobsAndLeavesOutWhatBiglyBtDoesNotShowToBeV1() = runBlocking {
        val hashes = listOf("a", "b", "c", "d", "e").map { it.repeat(40) }
        fun magnet(hash: String, more: String = "") = "magnet:?xt=urn:btih:$hash&dn=Job$more&tr=https%3A%2F%2Fprivate.invalid"
        val jobs = listOf(JSONObject(row(hashes[0].uppercase(), 1)).put("magnetLink", magnet(hashes[0])),
            JSONObject(row(hashes[1], 2)).put("isPrivate", true).put("magnetLink", magnet(hashes[1])),
            JSONObject(row(hashes[2], 3)).put("magnetLink", magnet(hashes[2], "&xt=urn:btmh:1220" + "f".repeat(64))),
            JSONObject(row(hashes[3], 4, partial = true)).put("magnetLink", magnet(hashes[3])),
            JSONObject(row(hashes[4], 5)))
        val calls = mutableListOf<String>()
        val roster = io.github.gamesbyian.chunks.snapshots.InventoryRoster.of(adapter(calls, inventory = """{"torrents":$jobs}"""))
        val capture = io.github.gamesbyian.chunks.snapshots.captureListedInventory(roster, null, java.time.Instant.EPOCH, { true })
        assertEquals(hashes.take(2), capture.manifest.items.map { it.infoHashV1 })
        assertEquals(hashes.drop(2).toSet(), capture.omitted.map { it.identity }.toSet())
        val bytes = capture.toArchive()
        val opened = io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1.decode(bytes)
        assertEquals(capture.manifest, opened.manifest)
        assertEquals(0, opened.restorableCount)
        assertFalse("private.invalid" in io.github.gamesbyian.chunks.snapshots.SnapshotArchiveV1.decode(bytes).manifestJson.decodeToString())
        assertTrue(calls.all { it == "session-get" || it == "torrent-get" })
    }

    @Test fun catalogReportsRecheckRegistrationTimeAndTopicOnBothSelectedReads() = runBlocking {
        val hash = "a".repeat(40)
        val topic = "magnet:?xt=urn:btih:$hash&dn=example"
        val valid = JSONObject(row(hash, 10)).put("isPrivate", false).put("addedDate", 1234)
            .put("error", 0).put("magnetLink", topic)
        for (changed in listOf(JSONObject(valid.toString()).put("isPrivate", true),
            JSONObject(valid.toString()).put("addedDate", 1235),
            JSONObject(valid.toString()).put("magnetLink", "$topic&xt=urn:btmh:1220" + "b".repeat(64)))) {
            val rpc = adapter(mutableListOf(), inventory = """{"torrents":[$valid]}""",
                files = { tag -> fileRoster(if (tag == 3) valid.toString() else changed.toString()) },
                selected = { tag -> pieceRoster(if (tag == 5) valid.toString() else changed.toString(), "AA==") })
            val snapshot = rpc.transfers()
            val reports = rpc.Reports(snapshot)
            assertRefused { reports.files(snapshot.jobs.single()) }
            assertRefused { reports.pieces(snapshot.jobs.single()) }
        }
    }

    @Test fun onlyACompleteNativeRosterCanSupplyQueuePositions() = runBlocking {
        val first = row("A".repeat(40), 10).replace("\"id\":10", "\"id\":10,\"queuePosition\":2")
        val pending = row("E".repeat(40), 11, partial = true).replace("\"id\":11", "\"id\":11,\"queuePosition\":1")
        val good = adapter(mutableListOf(), inventory = """{"torrents":[$first,$pending]}""").inspect()
        assertEquals(listOf(2, 1), good.jobs.map { it.queuePosition })
        val ambiguous = pending.replace("\"queuePosition\":1", "\"queuePosition\":2")
        val checked = adapter(mutableListOf(), inventory = """{"torrents":[$first,$ambiguous]}""").inspect()
        assertEquals(good.jobs.map { it.reportedHash }, checked.jobs.map { it.reportedHash })
        assertTrue(checked.jobs.all { it.queuePosition == null })
    }

    @Test fun optionalReportedPriorityMustBeStableAcrossBothFileReads() = runBlocking {
        val source = row("A".repeat(40), 10)
        fun roster(priority: Int) = JSONObject(fileRoster(source)).apply {
            getJSONArray("torrents").getJSONObject(0).getJSONArray("fileStats")
                .getJSONObject(0).put("priority", priority)
        }.toString()
        for (level in listOf(-1, 0, 1, 7)) {
            val client = adapter(mutableListOf(), inventory = """{"torrents":[$source]}""", files = { roster(level) })
            val expected = mapOf(-1 to ClientFilePriority.LOW, 0 to ClientFilePriority.NORMAL, 1 to ClientFilePriority.HIGH)
            assertEquals(expected[level], client.inspectFiles(client.inspect().jobs.single()).first().priority)
        }
        val changed = adapter(mutableListOf(), inventory = """{"torrents":[$source]}""",
            files = { roster(if (it == 3) 1 else 0) })
        assertRefused { changed.inspectFiles(changed.inspect().jobs.single()) }
    }

    @Test fun fileReviewConfirmsTheExactRowAndIndependentlyReadsBackTheMapping() = runBlocking {
        val calls = mutableListOf<String>()
        val hash = "A".repeat(40)
        val source = row(hash, 10)
        val initial = fileRoster(source)
        val latest = initial.replace("\"bytesCompleted\":32", "\"bytesCompleted\":64")
        val client = adapter(calls, inventory = """{"torrents":[$source]}""",
            files = { tag -> if (tag == 3) initial else latest })
        val chosen = client.inspect().jobs.single()
        val files = client.inspectFiles(chosen)
        assertEquals(listOf(
            BiglyBtRpc.FileFact("Folder/Café.bin", 512, 64, true),
            BiglyBtRpc.FileFact("Folder/skipped.bin", 512, 0, false)
        ), files)
        assertEquals(3, calls.count { it == "torrent-get" })
    }

    @Test fun fileReviewRefusesReplacedRowsAndChangedOrContradictoryFileFacts() = runBlocking {
        val source = row("A".repeat(40), 10)
        val valid = fileRoster(source)
        val changed = listOf(
            valid.replace("\"id\":10", "\"id\":11"),
            valid.replace("Café.bin", "Different.bin"),
            JSONObject(valid).apply {
                getJSONArray("torrents").getJSONObject(0).getJSONArray("fileStats")
                    .getJSONObject(0).put("bytesCompleted", 256)
            }.toString(),
            valid.replace("\"length\":512", "\"length\":511")
        )
        for (invalid in changed) {
            val client = adapter(mutableListOf(), inventory = """{"torrents":[$source]}""",
                files = { tag -> if (tag == 3) valid else invalid })
            assertRefused { client.inspectFiles(client.inspect().jobs.single()) }
        }
    }

    @Test fun leastSignificantBitsCarryThroughTheShortFinalPage() = runBlocking {
        val source = row("A".repeat(40), 10).replace("1024", "1181648")
        val client = adapter(mutableListOf(), inventory = """{"torrents":[$source]}""",
            selected = { pieceRoster(source, "///////////7AQ==", 73, 16384) })
        val pieces = client.inspectPieces(client.inspect().jobs.single())
        assertEquals(72, pieces.present)
        assertEquals(1, pieces.nextGapPage(0))
        assertEquals(listOf(67), pieces.positions(1, false))
        assertEquals(listOf(65, 66, 68, 69, 70, 71, 72, 73), pieces.positions(1, true))
        val count = ReportedPieceMap.MAX_PIECES
        val packed = ByteArray(count / 8) { 0xff.toByte() }.apply { this[lastIndex] = 0x7f }
        val max = ReportedPieceLayout.fromLowBits(count, 16384, packed)
        packed.fill(0)
        assertEquals(count - 1, max.present)
        assertEquals(max.lastPage, max.nextGapPage(0))
        assertEquals(listOf(count), max.positions(max.lastPage, false))
    }

    @Test fun pieceReviewReadsTheExactJobAndKeepsMissingPresenceDistinctFromZero() = runBlocking {
        val source = row("A".repeat(40), 10)
        val calls = mutableListOf<String>()
        val inventory = """{"torrents":[$source]}"""
        val client = adapter(calls, inventory = inventory,
            selected = { tag -> pieceRoster(source, if (tag == 5) "AA==" else "BQ==") })
        val exact = client.inspectPieces(client.inspect().jobs.single())
        assertEquals(4, exact.total)
        assertEquals(256L, exact.nominalPieceBytes)
        assertEquals(2, exact.present)
        assertEquals(listOf(1, 3), exact.positions(0, true))
        assertEquals(listOf(2, 4), exact.positions(0, false))
        assertEquals(3, calls.count { it == "torrent-get" })
        val stopped = adapter(mutableListOf(), inventory = inventory, selected = { pieceRoster(source, "") })
        val unavailable = stopped.inspectPieces(stopped.inspect().jobs.single())
        assertEquals(4, unavailable.total)
        assertEquals(256L, unavailable.nominalPieceBytes)
        assertEquals(null, unavailable.present)
        val empty = adapter(mutableListOf(), inventory = inventory, selected = { pieceRoster(source, "AA==") })
        assertEquals(0, empty.inspectPieces(empty.inspect().jobs.single()).present)
    }

    @Test fun pieceReviewRefusesInvalidPaddingLayoutAndChangedIdentity() = runBlocking {
        val source = row("A".repeat(40), 10)
        val inventory = """{"torrents":[$source]}"""
        val valid = pieceRoster(source, "BQ==")
        val invalid = listOf(pieceRoster(source, "gA=="), pieceRoster(source, "BQ"),
            pieceRoster(source, "BQ==", count = 3), pieceRoster(source, "AQ==", count = 2, size = 512),
            pieceRoster(source.replace("\"id\":10", "\"id\":11"), "BQ=="))
        for (readback in invalid) {
            val client = adapter(mutableListOf(), inventory = inventory,
                selected = { tag -> if (tag == 5) valid else readback })
            assertRefused { client.inspectPieces(client.inspect().jobs.single()) }
        }
    }

    @Test fun stopsAtAnonymousSuccessOrRedirectAndKeepsNoCrossOriginCredentials() = runBlocking {
        for (status in listOf(200, 302)) {
            var requests = 0
            val client = BiglyBtRpc(credentials, TransmissionReadOnlyRpc.Wire { request ->
                requests++
                assertNull(request.authorization)
                assertNull(request.csrfSession)
                TransmissionReadOnlyRpc.Response(status, mapOf("Location" to listOf("https://other.invalid/")), "")
            })
            assertRefused { client.inspect() }
            assertEquals(1, requests)
        }
    }

    @Test fun actualPinnedWebUiReturnsExactAndMetadataPendingRoster() = runBlocking {
        val endpoint = System.getenv("CHUNKS_BIGLY_DISPOSABLE_ENDPOINT").orEmpty()
        assumeTrue(endpoint.startsWith("http://127.0.0.1:"))
        val valid = RemoteCredentials(endpoint, "chunks-fixture",
            requireNotNull(System.getenv("CHUNKS_BIGLY_DISPOSABLE_PASSWORD")))
        assertRefused {
            BiglyBtRpc(valid.copy(password = "wrong-disposable-credential")).inspect()
        }
        val snapshot = BiglyBtRpc(valid).inspect()
        assertEquals(listOf("1.3.3", "4.2.0.0"), listOf(snapshot.webUiVersion, snapshot.engineVersion))
        assertEquals(3, snapshot.jobs.size)
        assertEquals(setOf(25600L, 25856L), snapshot.jobs.filter { it.metadataKnown }.map { it.totalBytes }.toSet())
        val pending = snapshot.jobs.single { !it.metadataKnown }
        assertEquals("E".repeat(40), pending.reportedHash)
        assertEquals(listOf(1, 2, 3), snapshot.jobs.mapNotNull { it.queuePosition }.sorted())
        assertNull(pending.totalBytes)
        assertNull(pending.reportedDirectory)
        val next = BiglyBtRpc(valid).inspect()
        assertEquals(snapshot.jobs.toSet(), next.jobs.toSet())
        println("CHUNKS_BIGLY_INVENTORY: authenticated exact and metadata-pending jobs; partial directory withheld")
    }

    private suspend fun assertRefused(action: suspend () -> Unit) {
        try {
            action()
            fail("Expected an authenticated inventory refusal")
        } catch (_: IOException) { }
    }

    private fun adapter(
        calls: MutableList<String>,
        version: String = VERSION,
        inventory: String = """{"torrents":[]}""",
        catalog: ((Int) -> String)? = null,
        files: ((Int) -> String)? = null,
        selected: ((Int) -> String)? = null
    ): BiglyBtRpc = BiglyBtRpc(credentials, TransmissionReadOnlyRpc.Wire { request ->
        assertEquals(credentials.endpoint, request.endpoint.toString())
        assertTrue(request.searchBounded)
        val json = JSONObject(request.body.toString(Charsets.UTF_8))
        val method = json.getString("method")
        calls += method
        assertTrue(method in setOf("session-get", "torrent-get", "session-stats"))
        val tag = json.getInt("tag")
        when {
            request.authorization == null -> reply(401, fields = mapOf("WWW-Authenticate" to listOf("Basic realm=\"fixture\"")))
            request.csrfSession == null -> reply(409, fields = mapOf("X-Transmission-Session-Id" to listOf("fixture-session")))
            else -> {
                assertTrue(requireNotNull(request.authorization).startsWith("Basic "))
                assertEquals("fixture-session", request.csrfSession)
                val result = when {
                    method == "session-get" -> version
                    tag in 3..6 -> {
                        val ids = json.getJSONObject("arguments").getJSONArray("ids")
                        assertEquals(1, ids.length())
                        assertEquals(10, ids.getInt(0))
                        requireNotNull(if (tag <= 4) files else selected)(tag)
                    }
                    tag == 21 || tag == 22 -> catalog?.invoke(tag) ?: inventory
                    else -> inventory
                }
                reply(200, """{"tag":$tag,"result":"success","arguments":$result}""")
            }
        }
    })

    private fun pieceRoster(row: String, bits: String, count: Int = 4, size: Int = 256): String {
        val selected = JSONObject(row).put("pieces", bits).put("pieceCount", count).put("pieceSize", size)
        return """{"torrents":[$selected]}"""
    }

    private fun fileRoster(row: String): String {
        val withFiles = JSONObject(row).apply {
            put("files", org.json.JSONArray("""[
                {"name":"Folder/Café.bin","length":512,"bytesCompleted":32},
                {"name":"Folder/skipped.bin","length":512,"bytesCompleted":0}]"""))
            put("fileStats", org.json.JSONArray("""[
                {"bytesCompleted":32,"wanted":true},{"bytesCompleted":0,"wanted":false}]"""))
        }
        return """{"torrents":[$withFiles]}"""
    }

    private fun row(hash: String, id: Int, partial: Boolean = false) = if (partial)
        """{"hashString":"$hash","id":$id,"name":"Metadata pending","downloadDir":"/fixture/private/internal",
            "status":3,"metadataPercentComplete":0.0,"totalSize":-1,"sizeWhenDone":-1,"leftUntilDone":-1,"rateDownload":0}"""
    else """{"hashString":"$hash","id":$id,"name":"Café  Sample","downloadDir":"/fixture/Exact Place",
            "status":0,"metadataPercentComplete":1.0,"totalSize":1024,"sizeWhenDone":512,"leftUntilDone":256}"""

    private fun reply(status: Int, body: String = "", fields: Map<String, List<String>> = emptyMap()) =
        TransmissionReadOnlyRpc.Response(status, fields, body)

    private companion object {
        const val VERSION = """{"biglybt-version":"4.2.0.0","version":"1.3.3","rpc-version":17,"az-rpc-version":8}"""
        val credentials = RemoteCredentials("https://example.invalid/transmission/rpc", "fixture", "disposable")
    }
}
