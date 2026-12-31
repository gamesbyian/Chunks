package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.ProtocolOperationKind
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.applyAria2Admission
import java.io.IOException
import java.math.BigDecimal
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

    internal class Fixture(
        private val torrent: JSONObject,
        private val other: JSONObject,
        private val authorizeAnonymous: Boolean = false,
        private val afterCount: String = "2",
        private val otherFirst: Boolean = false,
        private val waitingReadback: List<JSONObject>? = null,
        private val statusReadback: JSONObject? = null,
        private val fileReply: JSONArray? = null,
        private val expectedStatusFields: Set<String> = setOf("files")
    ) {
        var session = "a".repeat(40)
        var options: JSONObject? = null
        var jobOptions: JSONObject? = JSONObject().put("bt-remove-unselected-file", "false")
        var afterJobRead: (() -> Unit)? = null
        var stopped = JSONArray()
        var active = JSONArray()
        var peerReply: (() -> JSONArray)? = null
        val held = mutableListOf<JSONObject>()
        var lostReply = false
        var removed = false
        var disturbSibling = false
        var allocate: Long? = null
        val writes = mutableListOf<Pair<String, String>>()
        val methods = mutableListOf<String>()
        val ids = mutableSetOf<String>()
        var statsReads = 0
        private var waitingReads = 0
        private var statusReads = 0
        val wire = Aria2Rpc.Wire { _, bytes ->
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
                Aria2Rpc.Reply(400, reply.put("error", JSONObject().put("code", 1)
                    .put("message", "Unauthorized")).toString())
            } else {
                val result = when (method) {
                    "aria2.getGlobalOption" -> requireNotNull(options)
                    "aria2.getOption" -> {
                        assertEquals(2, params.length())
                        assertEquals(torrent.getString("gid"), params.getString(1))
                        JSONObject(requireNotNull(jobOptions).toString()).also { afterJobRead?.invoke() }
                    }
                    "aria2.changeOption" -> {
                        assertEquals(3, params.length())
                        assertEquals(torrent.getString("gid"), params.getString(1))
                        val change = params.getJSONObject(2)
                        assertEquals(1, change.length())
                        val field = change.keys().next()
                        val value = change.get(field) as String
                        writes += field to value
                        requireNotNull(jobOptions).put(field, value)
                        if (disturbSibling) requireNotNull(jobOptions).put("max-upload-limit", "1")
                        if (lostReply) throw IOException("lost reply")
                        "OK"
                    }
                    "aria2.changeGlobalOption" -> {
                        assertEquals(2, params.length())
                        val change = params.getJSONObject(1)
                        assertEquals(1, change.length())
                        val field = change.keys().next()
                        val value = change.get(field) as String
                        writes += field to value
                        requireNotNull(options).put(field, value)
                        if (lostReply) throw IOException("no reply")
                        "OK"
                    }
                    "aria2.getSessionInfo" -> JSONObject().put("sessionId", session)
                    "aria2.getVersion" -> JSONObject().put("version", "1.37.0")
                        .put("enabledFeatures", JSONArray(listOf("BitTorrent")))
                    "aria2.getGlobalStat" -> JSONObject().put("numActive", active.length().toString()).put("numStopped", stopped.length().toString())
                        .put("numWaiting", when {
                            removed || torrent.opt("status") == "active" && allocate != null -> (1 + held.size).toString()
                            held.isNotEmpty() -> (2 + held.size).toString()
                            statsReads++ == 0 -> "2"
                            else -> afterCount
                        })
                    "aria2.tellActive" -> active
                    "aria2.tellStopped" -> stopped
                    "aria2.unpause", "aria2.pause" -> {
                        assertEquals(2, params.length())
                        val gid = params.getString(1)
                        writes += method to gid
                        if (gid != torrent.getString("gid")) {
                            assertEquals("aria2.pause", method)
                            val index = (0 until active.length()).single { active.getJSONObject(it).getString("gid") == gid }
                            held.add(0, (active.remove(index) as JSONObject).put("status", "paused"))
                        } else {
                            torrent.put("status", if (method == "aria2.unpause") "waiting" else "paused")
                            allocate?.let {
                                torrent.put("status", "active").put("totalLength", it.toString())
                                active.put(torrent)
                            }
                        }
                        if (lostReply) throw IOException("lost")
                        if (disturbSibling) other.put("dir", "/changed")
                        params.getString(1)
                    }
                    "aria2.tellWaiting" -> {
                        assertEquals(0, params.getInt(1))
                        assertEquals(513, params.getInt(2))
                        assertFalse(params.getJSONArray(3).toString().contains("files"))
                        val first = if (otherFirst) listOf(other, torrent) else listOf(torrent, other)
                        val remaining = if (removed || torrent.opt("status") == "active" && allocate != null)
                            listOf(other) else if (waitingReads++ == 0) first else waitingReadback ?: first
                        JSONArray(held + remaining)
                    }
                    "aria2.remove" -> {
                        assertEquals(2, params.length())
                        assertEquals(torrent.getString("gid"), params.getString(1))
                        check(!removed)
                        removed = true
                        if (disturbSibling) other.put("dir", "/other")
                        if (lostReply) throw IOException("reply lost")
                        params.getString(1)
                    }
                    "aria2.removeDownloadResult" -> {
                        assertEquals(2, params.length())
                        assertFalse(removed)
                        val gone = (0 until stopped.length()).single { stopped.getJSONObject(it).getString("gid") == params.getString(1) }
                        stopped.remove(gone)
                        if (lostReply) throw IOException("reply lost")
                        "OK"
                    }
                    "aria2.tellStatus" -> {
                        val gid = params.getString(1)
                        val fields = params.getJSONArray(2)
                        assertTrue((0 until fields.length()).map(fields::getString).toSet().containsAll(expectedStatusFields))
                        if (gid == torrent.getString("gid")) {
                            if (statusReads++ == 0) torrent else statusReadback ?: torrent
                        } else (held + List(stopped.length()) { stopped.getJSONObject(it) } + List(active.length()) { active.getJSONObject(it) }).single { it.getString("gid") == gid }
                    }
                    "aria2.getPeers" -> {
                        assertTrue(hasToken)
                        assertEquals(2, params.length())
                        assertEquals(torrent.getString("gid"), params.getString(1))
                        requireNotNull(peerReply).invoke()
                    }
                    "aria2.getFiles" -> {
                        assertEquals(torrent.getString("gid"), params.getString(1))
                        requireNotNull(fileReply)
                    }
                    else -> error("The reader issued a write")
                }
                Aria2Rpc.Reply(200, reply.put("result", result).toString())
            }
        }
    }

    @Test fun activePeerReportsRequireCurrentSessionRegistrationAndValidCounters() = runBlocking {
        for (scenario in listOf("active", "empty", "restart", "replacement", "paused", "malformed", "missing")) {
            val row = job(gid, "active", true)
            val after = JSONObject(row.toString())
            val fixture = Fixture(row, job("b123000000000001", "paused", false),
                statusReadback = after, expectedStatusFields = setOf("gid", "status", "infoHash"))
            fixture.active.put(row)
            fixture.allocate = 0L
            fixture.peerReply = {
                val peer = JSONObject().put("port", "0").put("seeder", "true").put("downloadSpeed", "340")
                    .put("uploadSpeed", "0").put("peerChoking", "false").put("amChoking", "true")
                when (scenario) {
                    "restart" -> fixture.session = "b".repeat(40)
                    "replacement" -> after.put("infoHash", "a".repeat(40))
                    "paused" -> after.put("status", "paused")
                    "malformed" -> peer.put("port", "65536")
                    "missing" -> peer.remove("seeder")
                }
                if (scenario == "empty") JSONArray() else JSONArray().put(peer)
            }
            val registration = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle()
            val selected = registration.snapshot.torrents.single()
            assertTrue(runCatching { registration.peers(selected.copy()) }.isFailure)
            val result = runCatching { registration.peers(selected) }
            when (scenario) {
                "active" -> assertEquals(Aria2Rpc.PeerActivity(1, 1, 1, 1, 0, 0, 1), result.getOrThrow())
                "empty" -> assertEquals(0, result.getOrThrow().connected)
                else -> assertTrue(scenario, result.exceptionOrNull() is IOException)
            }
            assertEquals(1, fixture.methods.count { it == "aria2.getPeers" })
            assertTrue(fixture.writes.isEmpty())
        }
    }

    @Test fun catalogRecoversOnlyStableReciprocalPayloadsAndOffersAnUnreviewedOneOnlyForRemoval() = runBlocking {
        val parentId = "c123000000000001"
        for (scenario in listOf("stable", "missing", "orphan", "chain", "hash", "replacement", "restart", "ordinary")) {
            val child = job(gid, "paused", true).put("following", parentId).put("totalLength", "0")
            val parent = job(parentId, "complete", true).put("followedBy", JSONArray().put(gid))
                .put("completedLength", "641").put("totalLength", "641")
            parent.getJSONObject("bittorrent").remove("info")
            val fixture = Fixture(child, job("b123000000000001", "paused", false))
            fixture.stopped.put(parent)
            when (scenario) {
                "missing" -> child.remove("following")
                "orphan" -> fixture.stopped = JSONArray()
                "chain" -> child.put("followedBy", JSONArray().put(parentId))
                "hash" -> parent.put("infoHash", "f".repeat(40))
                "ordinary" -> {
                    fixture.stopped = JSONArray()
                    child.remove("following")
                }
            }
            val rpc = Aria2Rpc(endpoint, secret, Aria2Rpc.Wire { address, bytes ->
                val reply = fixture.wire.exchange(address, bytes)
                if (fixture.statsReads == 2 && fixture.methods.last() == "aria2.tellWaiting") {
                    if (scenario == "replacement") {
                        child.put("gid", "e123000000000001")
                        parent.put("followedBy", JSONArray().put(child.getString("gid")))
                    }
                    if (scenario == "restart") fixture.session = "b".repeat(40)
                }
                reply
            })
            val result = runCatching { rpc.inspectForCatalog() }
            when (scenario) {
                "stable" -> {
                    val (snapshot, authority) = result.getOrThrow()
                    assertTrue(authority.awaitsReview(authority.snapshot.torrents.single()))
                    assertEquals(setOf(ClientCapability.REMOVE), authority.operations(hash).client.session().capabilities)
                    assertEquals(1, snapshot.nonTorrentCount)
                    val payload = snapshot.torrents.single()
                    assertEquals(gid, payload.gid)
                    assertEquals(hash, payload.infoHash)
                    assertEquals(Aria2Rpc.State.PAUSED, payload.state)
                    assertNull(payload.totalBytes)
                    assertEquals(0L, payload.completedBytes)
                    assertEquals(4, fixture.statsReads)
                }
                // A cleared magnet record leaves its payload as an ordinary job.
                "orphan", "ordinary" -> {
                    val read = result.getOrThrow().registration
                    assertFalse(read.awaitsReview(read.snapshot.torrents.single()))
                    assertTrue(ClientCapability.START_STOP in read.operations(hash).client.session().capabilities)
                }
                else -> assertTrue(scenario, result.exceptionOrNull() is IOException)
            }
            assertTrue(fixture.writes.isEmpty())
        }
    }

    @Test fun ruleCapRechecksBothNativeIdsAndThePayloadTrackerBeforeDispatch() = runBlocking {
        val parentId = "c123000000000001"
        for (scenario in listOf("verified", "parent", "link", "tracker", "restart", "revoked")) {
            val child = job(gid, "paused", true).put("following", parentId)
            child.getJSONObject("bittorrent").put("announceList", JSONArray(listOf(listOf("https://example.org/announce"))))
            val parent = job(parentId, "complete", true).put("followedBy", JSONArray().put(gid))
            parent.getJSONObject("bittorrent").remove("info")
            val status = JSONObject(child.toString())
            val fixture = Fixture(child, job("b123000000000001", "paused", false),
                statusReadback = status, expectedStatusFields = setOf("following", "bittorrent"))
            fixture.stopped.put(parent)
            fixture.options = JSONObject().put("max-overall-download-limit", "0").put("max-overall-upload-limit", "0")
            fixture.jobOptions = JSONObject().put("max-download-limit", "0").put("max-upload-limit", "0").put("bt-max-peers", "55")
            val catalog = Aria2Rpc(endpoint, secret, fixture.wire).inspectForCatalog()
            val caps = catalog.ruleCaps
            val row = caps.snapshot.torrents.single()
            assertEquals("$parentId:$gid", caps.registration(row))
            val before = caps.transferLimits(row)
            when (scenario) {
                "parent" -> {
                    parent.put("gid", "d123000000000001")
                    child.put("following", parent.getString("gid"))
                }
                "link" -> status.remove("following")
                "tracker" -> status.getJSONObject("bittorrent").remove("announceList")
                "restart" -> fixture.session = "b".repeat(40)
            }
            val outcome = kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {
                if (scenario == "revoked") throw ClientRefusedException("Expired")
            }) { caps.setUpload(row, before, 24576) }
            assertEquals(scenario, scenario == "verified", outcome is ClientOperationOutcome.Verified)
            assertEquals(scenario, if (scenario == "verified") listOf("max-upload-limit" to "24576") else emptyList(), fixture.writes)
        }
    }

    @Test fun aWholeInventoryHoldsTorrentsButNotAMagnetWaitingForItsMetadata() = runBlocking {
        val other = job("b123000000000001", "paused", false)
        val fixture = Fixture(job(gid, "paused", true), other)
        val source = io.github.gamesbyian.chunks.snapshots.InventoryRoster.of(Aria2Rpc(endpoint, secret, fixture.wire))
        suspend fun take() = io.github.gamesbyian.chunks.snapshots.captureListedInventory(source, null, java.time.Instant.EPOCH, { true })
        val capture = take()
        assertEquals(2, fixture.methods.count { it == "aria2.tellActive" })
        assertEquals(listOf(hash to "Fixture café"), capture.manifest.items.map { it.infoHashV1 to it.originalName })
        assertEquals(capture.manifest, io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1.decode(capture.toArchive()).manifest)
        val pending = job("d123000000000001", "active", true).put("infoHash", "f".repeat(40)).put("numPieces", "0").put("totalLength", "0")
        pending.getJSONObject("bittorrent").remove("info")
        fixture.active.put(pending)
        val pair = runCatching { take() }
        assertEquals(pair.toString(), listOf("f".repeat(40)), pair.getOrThrow().omitted.map { it.identity })
        assertEquals(listOf(hash), pair.getOrThrow().manifest.items.map { it.infoHashV1 })
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun metadataHandoffIsDiagnosticOnlyAndRequiresReciprocalLinksAndExactHash() = runBlocking {
        for (scenario in listOf("paused", "different hash", "different parent", "ambiguous", "pending")) {
            val parentId = "c123000000000001"
            val child = job(gid, "paused", true).put("following", parentId)
            val parent = job(parentId, "complete", true).put("followedBy", JSONArray().put(gid))
            parent.getJSONObject("bittorrent").remove("info")
            val fixture = Fixture(child, job("b123000000000001", "paused", false),
                expectedStatusFields = setOf("gid", "following", "followedBy", "infoHash"))
            fixture.stopped = JSONArray().put(parent)
            when (scenario) {
                "different hash" -> child.put("infoHash", "f".repeat(40))
                "different parent" -> child.put("following", "d123000000000001")
                "ambiguous" -> parent.getJSONArray("followedBy").put(gid)
                "pending" -> {
                    parent.put("status", "active").remove("followedBy")
                    fixture.stopped = JSONArray()
                    fixture.active = JSONArray().put(parent)
                }
            }
            val rpc = Aria2Rpc(endpoint, secret, fixture.wire)
            val report = runCatching { rpc.inspectWithMetadataReport() }.exceptionOrNull()
            when (scenario) {
                "paused" -> assertTrue(report is Aria2Rpc.MetadataReport && "paused payload" in report.explanation)
                "pending" -> assertTrue(report is Aria2Rpc.MetadataReport && "without torrent metadata" in report.explanation)
                else -> assertTrue(report is Aria2Rpc.MetadataUnavailable)
            }
            assertFalse(report.toString().contains(hash) || report.toString().contains(parentId))
            // A consistent pair never takes the other jobs' controls away. A payload of an unfinished magnet is not one.
            assertEquals(scenario, scenario == "paused", runCatching { rpc.inspectForLifecycle() }.isSuccess)
            assertTrue(fixture.writes.isEmpty())
        }
    }

    @Test fun addRejectsChangedSessionFolderAndUnqualifiedRequestsBeforeDispatch() = runBlocking {
        val source = ClientAddSource.TorrentFile(
            "d4:infod6:lengthi4e4:name1:x12:piece lengthi16384e6:pieces20:12345678901234567890ee".encodeToByteArray())
        val request = ClientAddRequest(source, null, false)
        for (restart in listOf(true, false)) {
            val fixture = Fixture(job(gid, "paused", true), job("b123000000000001", "paused", false))
            fixture.options = JSONObject().put("dir", "/fixture")
            val client = Aria2Rpc(endpoint, secret, fixture.wire).AddClient("aria") { true }
            val ops = ClientOperations(client)
            assertEquals(setOf(ClientCapability.ADD_TORRENT_FILE, ClientCapability.ADD_MAGNET, ClientCapability.ADD_STOPPED,
                ClientCapability.ADD_TO_DIRECTORY, ClientCapability.ADD_WITH_FILE_CHOICES, ClientCapability.START_STOP), ops.session().capabilities)
            assertEquals("/fixture", ops.session().defaultDownloadDirectory)
            for (invalid in listOf(request.copy(directory = "/"),
                    request.copy(directory = "/other/"), request.copy(directory = "/other//dir"),
                    request.copy(directory = "/bad\uD800"), request.copy(directory = "/other "), request.copy(directory = "/other\\dir"),
                    request.copy(source = ClientAddSource.Magnet("magnet:?xt=urn:btih:$hash")))) {
                assertTrue(ops.add(invalid, "/fixture") is ClientOperationOutcome.Refused)
            }
            if (restart) fixture.session = "b".repeat(40) else fixture.options!!.put("dir", "/changed")
            try {
                client.add(request)
                fail("Changed authority must not receive the document")
            } catch (_: IOException) { }
            assertFalse(client.ownsAttempt(source.infoHash))
            assertFalse("aria2.addTorrent" in fixture.methods)
        }
    }

    @Test fun torrentsWithManyFilesAreAcceptedUpToTheReadLimit() {
        fun document(count: Int) = ClientAddSource.TorrentFile(("d4:infod5:filesl" + (1..count).joinToString("") { i ->
            "d6:lengthi1e4:pathl${"f$i".length}:f${i}ee" } + "e4:name1:x12:piece lengthi16384e6:pieces20:12345678901234567890ee").encodeToByteArray())
        assertNull(Aria2Rpc.addRefusal(document(97)))
        assertNull(Aria2Rpc.addRefusal(document(Aria2Rpc.MAX_FILES)))
        assertTrue(Aria2Rpc.addRefusal(document(Aria2Rpc.MAX_FILES + 1)).orEmpty().contains("up to 5000 files"))
        assertEquals(BiglyBtRpc.MAX_FILES, BiglyBtAddPlan.review(document(BiglyBtRpc.MAX_FILES), "/fixture")?.files?.size)
        assertNull(BiglyBtAddPlan.review(document(BiglyBtRpc.MAX_FILES + 1), "/fixture"))
    }

    @Test fun nativeFileChoicesUseOnePausedAddAndVerifyTheCompleteSelection() = runBlocking {
        val source = ClientAddSource.TorrentFile(("d4:infod5:filesl" +
            "d6:lengthi1e4:pathl1:aeed6:lengthi1e4:pathl1:beed6:lengthi1e4:pathl1:ceee" +
            "4:name1:x12:piece lengthi16384e6:pieces20:12345678901234567890ee").encodeToByteArray())
        val paths = source.preview.files.map { it.path }
        assertEquals(listOf("x/a", "x/b", "x/c"), paths)
        for (scenario in listOf("verified", "custom", "ignored-folder", "renamed", "wrong-length", "wrong-index", "ignored", "extra-skip",
            "replacement", "lost", "wrong-path", "out-of-range", "all-skipped", "high", "immediate", "restarted")) {
            val custom = if (scenario in setOf("custom", "ignored-folder")) "/other/Selected folder" else null
            val actual = if (scenario == "custom") requireNotNull(custom) else "/fixture"
            val row = job(gid, "paused", true).put("dir", actual)
            val files = JSONArray()
            val fixture = Fixture(row, job("b123000000000001", "paused", false), fileReply = files)
            fixture.options = JSONObject().put("dir", "/fixture")
            var writes = 0
            val client = Aria2Rpc(endpoint, secret) { url, body ->
                val request = JSONObject(body.decodeToString())
                if (request.getString("method") != "aria2.addTorrent") fixture.wire.exchange(url, body)
                else {
                    writes++
                    val params = request.getJSONArray("params")
                    assertArrayEquals(source.bytes, java.util.Base64.getDecoder().decode(params.getString(1)))
                    assertEquals(0, params.getJSONArray(2).length())
                    val options = params.getJSONObject(3)
                    assertEquals(6, options.length())
                    assertEquals("false", options.opt("bt-remove-unselected-file"))
                    assertEquals("1,3", options.getString("select-file"))
                    assertEquals("true", options.getString("pause"))
                    assertEquals("false", options.getString("rpc-save-upload-metadata"))
                    assertEquals(custom ?: "/fixture", options.getString("dir"))
                    val assigned = options.getString("gid")
                    row.put("gid", if (scenario == "replacement") gid else assigned)
                        .put("infoHash", source.infoHash).put("totalLength", "0")
                    row.getJSONObject("bittorrent").getJSONObject("info").put("name", "x")
                    paths.forEachIndexed { i, path ->
                        files.put(JSONObject().put("index", (i + 1).toString()).put("path", "$actual/$path")
                            .put("length", "1").put("completedLength", "0").put("selected", (i != 1).toString()))
                    }
                    row.put("files", files)
                    when (scenario) {
                        "renamed" -> files.getJSONObject(2).put("path", "/fixture/x/d")
                        "wrong-length" -> files.getJSONObject(0).put("length", "2")
                        "wrong-index" -> files.getJSONObject(2).put("index", "2")
                        "ignored" -> files.getJSONObject(1).put("selected", "true")
                        "extra-skip" -> files.getJSONObject(0).put("selected", "false")
                        "lost" -> throw IOException("reply lost")
                    }
                    Aria2Rpc.Reply(200, JSONObject().put("jsonrpc", "2.0").put("id", request.getString("id"))
                        .put("result", assigned).toString())
                }
            }.AddClient("aria") { true }
            val ops = ClientOperations(client, readbackAttempts = 1, readbackDelayMillis = 0)
            val session = ops.session()
            assertTrue(session.canSelectFilesAtAdd)
            assertFalse(ClientCapability.FILE_PRIORITIES in session.capabilities)
            val skips = when (scenario) {
                "wrong-path" -> mapOf(1 to paths[0])
                "out-of-range" -> mapOf(3 to paths[1])
                "all-skipped" -> paths.indices.associateWith { paths[it] }
                else -> mapOf(1 to paths[1])
            }
            val levels = if (scenario == "high") mapOf(0 to ReviewedFilePriority(paths[0], ClientFilePriority.HIGH))
                else emptyMap()
            val add = ClientAddRequest(source, custom, scenario == "immediate", skips, levels)
            if (scenario == "restarted") fixture.session = "b".repeat(40)
            val outcome = ops.add(add, "/fixture")
            val rejected = scenario in setOf("wrong-path", "out-of-range", "all-skipped", "high", "restarted")
            if (rejected) assertTrue(scenario, outcome is ClientOperationOutcome.Refused)
            else if (scenario == "verified" || scenario == "custom") {
                assertTrue(scenario, outcome is ClientOperationOutcome.Verified)
                assertEquals(listOf(0, 1, 2), client.files(source.infoHash).map { it.index })
            } else if (scenario == "lost") {
                assertTrue(outcome is ClientOperationOutcome.Uncertain)
                assertTrue(ops.add(add, "/fixture") is ClientOperationOutcome.Refused)
            } else assertTrue(scenario, outcome is ClientOperationOutcome.Pending || outcome is ClientOperationOutcome.Uncertain)
            assertEquals(scenario, if (rejected) 0 else 1, writes)
            assertTrue(fixture.writes.isEmpty())
        }
    }

    @Test fun seedingLimitsAreSentWithTheAddAndConfirmedOnTheSameRegistration() = runBlocking {
        val source = ClientAddSource.Magnet("magnet:?xt=urn:btih:$hash&dn=x")
        fun limits(ratio: String?, seconds: Long?, upload: Long?) =
            ClientSeedingLimits(ratio?.let(::BigDecimal), seconds, upload)
        for ((case, limits, expected) in listOf(
            Triple("all", limits("1.50", 7200, 2048), mapOf("seed-ratio" to "1.5", "seed-time" to "120", "max-upload-limit" to "2048")),
            Triple("forever", limits(null, null, null), mapOf("seed-ratio" to "0")),
            Triple("ignored", limits("2", null, null), mapOf("seed-ratio" to "2")),
            Triple("daemon-time", limits("2", null, null), null),
            Triple("daemon-time-replaced", limits("2", 60, null), mapOf("seed-ratio" to "2", "seed-time" to "1")),
            Triple("inexact-ratio", limits("1.005", null, null), null),
            Triple("seconds", limits(null, 90, null), null))) {
            val row = job(gid, "paused", false)
            val fixture = Fixture(row, job("b123000000000001", "paused", false))
            fixture.options = JSONObject().put("dir", "/fixture").apply { if (case.startsWith("daemon-time")) put("seed-time", "5") }
            var sent: JSONObject? = null
            val client = Aria2Rpc(endpoint, secret) { url, body ->
                val call = JSONObject(body.decodeToString())
                if (call.getString("method") != "aria2.addUri") fixture.wire.exchange(url, body)
                else {
                    val options = call.getJSONArray("params").getJSONObject(2)
                    sent = JSONObject(options.toString())
                    row.put("gid", options.getString("gid")).put("infoHash", hash).put("dir", "/chosen")
                        .put("bittorrent", JSONObject()).put("numPieces", "0").put("totalLength", "0")
                        .put("completedLength", "0").put("seeder", "false")
                    fixture.jobOptions = options.apply { if (case == "ignored") put("seed-ratio", "1.0") }
                    Aria2Rpc.Reply(200, JSONObject().put("id", call.getString("id")).put("jsonrpc", "2.0")
                        .put("result", options.getString("gid")).toString())
                }
            }.AddClient("aria") { true }
            val result = ClientOperations(client, 1, 0).add(ClientAddRequest(source, "/chosen", false, seeding = limits))
            assertEquals(case, expected != null && case != "ignored", result is ClientOperationOutcome.Verified)
            if (expected == null) {
                assertTrue(case, result is ClientOperationOutcome.Refused)
                assertNull(case, sent)
            } else {
                val options = requireNotNull(sent)
                assertEquals(case, expected, listOf("seed-ratio", "seed-time", "max-upload-limit")
                    .filter(options::has).associateWith(options::getString))
                assertEquals(options.getString("gid"), client.registration(hash))
            }
        }
    }

    @Test fun magnetsRequireOnePausedParentAndRetainedMetadataOptions() = runBlocking {
        val uri = "magnet:?xt=urn:btih:$hash&dn=spoof&tr=https%3A%2F%2Fexample.invalid"
        val source = ClientAddSource.Magnet(uri)
        val request = ClientAddRequest(source, "/chosen", false)
        for (case in listOf("ok", "lost", "replacement", "folder", "changed", "revoked", "hybrid", "unicode")) {
            val row = job(gid, "paused", false)
            val fixture = Fixture(row, job("b123000000000001", "paused", false))
            fixture.options = JSONObject().put("dir", "/fixture")
            var sends = 0
            val rpc = Aria2Rpc(endpoint, secret) { url, body ->
                val call = JSONObject(body.decodeToString())
                if (call.getString("method") != "aria2.addUri") fixture.wire.exchange(url, body)
                else {
                    sends++
                    val params = call.getJSONArray("params")
                    assertEquals(listOf(uri), List(params.getJSONArray(1).length()) { params.getJSONArray(1).getString(it) })
                    val options = params.getJSONObject(2)
                    assertEquals("true", options.getString("pause"))
                    assertEquals("true", options.getString("pause-metadata"))
                    assertEquals("false", options.getString("bt-load-saved-metadata"))
                    assertEquals("/chosen", options.getString("dir"))
                    val sent = options.getString("gid")
                    row.put("gid", if (case == "replacement") gid else sent).put("infoHash", hash)
                        .put("dir", if (case == "folder") "/other" else "/chosen").put("bittorrent", JSONObject())
                        .put("numPieces", "0").put("totalLength", "0").put("completedLength", "0").put("seeder", "false")
                    fixture.jobOptions = options
                    if (case == "changed") fixture.afterJobRead = { options.put("pause-metadata", "false") }
                    if (case == "lost") throw IOException("Lost")
                    Aria2Rpc.Reply(200, JSONObject().put("id", call.getString("id")).put("jsonrpc", "2.0")
                        .put("result", sent).toString())
                }
            }
            val ops = ClientOperations(rpc.AddClient("aria") { case != "revoked" || fixture.statsReads < 4 }, 1, 0)
            val result = ops.add(when (case) {
                "hybrid" -> request.copy(source = ClientAddSource.Magnet("$uri&xt=urn:btmh:1220${"f".repeat(64)}"))
                "unicode" -> request.copy(source = ClientAddSource.Magnet("$uri\uD800"))
                else -> request
            })
            if (case == "ok") {
                assertTrue(result is ClientOperationOutcome.Verified)
                val (snapshot, grant, caps) = rpc.inspectForCatalog()
                assertEquals(setOf(ClientCapability.REMOVE), grant.operations(hash).client.session().capabilities)
                assertTrue(caps.snapshot === snapshot)
                assertTrue(snapshot.torrents.single().metadataPending)
                assertTrue(ops.add(request) is ClientOperationOutcome.Refused)
            } else assertFalse(case, result is ClientOperationOutcome.Verified)
            assertEquals(case, if (case in setOf("revoked", "hybrid", "unicode")) 0 else 1, sends)
            assertTrue(fixture.writes.isEmpty())
        }
    }

    @Test fun onlyAnExactPausedParentCanReceiveOneSeparateMetadataRequest() = runBlocking {
        for (scenario in listOf("held", "lost", "changed", "busy", "restart", "journal", "folder", "linked", "fresh", "passkey", "override", "stale")) {
            val row = job(gid, "paused", false)
            val sibling = job("b123000000000001", "paused", true).put("infoHash", "d".repeat(40))
            val f = Fixture(row, sibling, expectedStatusFields = setOf("infoHash"))
            f.options = JSONObject().put("dir", "/fixture")
            var sends = 0
            val rpc = Aria2Rpc(endpoint, secret) { address, bytes ->
                val call = JSONObject(bytes.decodeToString())
                val params = call.getJSONArray("params")
                fun answer(value: String) = Aria2Rpc.Reply(200, JSONObject().put("id", call.getString("id"))
                    .put("jsonrpc", "2.0").put("result", value).toString())
                when (call.getString("method")) {
                    "aria2.addUri" -> {
                        val options = params.getJSONObject(2)
                        f.jobOptions = options
                        row.put("gid", options.getString("gid")).put("infoHash", hash).put("dir", "/fixture")
                            .put("bittorrent", JSONObject()).put("seeder", "false").put("totalLength", "0")
                            .put("completedLength", "0").put("numPieces", "0")
                        answer(row.getString("gid"))
                    }
                    "aria2.unpause" -> {
                        sends++
                        val parent = row.getString("gid")
                        assertEquals(parent, params.getString(1))
                        if (scenario == "lost") throw IOException("lost")
                        f.stopped.put(JSONObject(row.toString()).put("status", "complete").put("followedBy", JSONArray().put(gid)))
                        val child = job(gid, "paused", true).put("following", parent)
                        child.keys().forEach { row.put(it, child.get(it)) }
                        if (scenario == "linked") row.put("following", "e".repeat(16))
                        answer(parent)
                    }
                    else -> f.wire.exchange(address, bytes)
                }
            }
            val client = rpc.AddClient("aria") { true }
            val ops = ClientOperations(client, 1, 0)
            val request = ClientAddRequest(ClientAddSource.Magnet("magnet:?xt=urn:btih:$hash"), null, false)
            assertTrue(ops.add(request, "/fixture") is ClientOperationOutcome.Verified)
            val fresh = if (scenario in setOf("fresh", "passkey", "override", "stale")) {
                row.getJSONObject("bittorrent").put("announceList", JSONArray().put(JSONArray().put("https://example.org/secret")))
                f.session = "c".repeat(40)
                val reopened = rpc.AddClient("aria") { true }
                assertFalse(reopened.canResolve(hash))
                requireNotNull(reopened.reviewMetadata(hash, running = false)).also {
                    assertEquals(listOf("example.org"), it.hosts)
                    assertFalse(it.toString().contains("secret"))
                }
            } else null
            when (scenario) {
                "passkey" -> row.getJSONObject("bittorrent").put("announceList", JSONArray().put(JSONArray().put("https://example.org/other")))
                "override" -> f.jobOptions!!.put("bt-tracker", "https://example.org/extra")
                "stale" -> f.session = "e".repeat(40)
                "changed" -> f.jobOptions!!.put("pause-metadata", "false")
                "busy" -> sibling.put("status", "waiting")
                "restart" -> f.session = "b".repeat(40)
                "folder" -> row.put("dir", "/other")
            }
            assertTrue((fresh?.change() ?: client.resolveMetadata(hash)) is ClientOperationOutcome.Refused)
            kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {
                if (scenario == "journal") throw ClientRefusedException("blocked")
            }) {
                val outcome = (fresh?.change() ?: client.resolveMetadata(hash))
                when (scenario) {
                    "held", "fresh" -> assertTrue(outcome is ClientOperationOutcome.Verified)
                    "lost", "linked" -> assertTrue(outcome is ClientOperationOutcome.Uncertain)
                    else -> assertTrue(scenario, outcome is ClientOperationOutcome.Refused)
                }
                assertTrue((fresh?.change() ?: client.resolveMetadata(hash)) is ClientOperationOutcome.Refused)
            }
            assertEquals(if (scenario in setOf("held", "fresh", "lost", "linked")) 1 else 0, sends)
            assertTrue(f.writes.isEmpty())
        }
    }

    /** O010: the limits chosen for a magnet are shown for its payload only as aria2 reports them there. */
    @Test fun aMagnetsSeedingLimitsAreReadFromItsPayload() {
        fun options(ratio: String?, minutes: String?, upload: String) = JSONObject().put("max-upload-limit", upload)
            .apply { ratio?.let { put("seed-ratio", it) }; minutes?.let { put("seed-time", it) } }
        val magnet = options("1.5", "90", "2048")
        val kept = Aria2Rpc.HandoffSeeding.read(magnet, options("1.5", "90", "2048"))
        assertTrue(kept.sameAsMagnet)
        assertEquals("until ratio 1.5, for up to 90 minutes, upload limit 2048 B/s", kept.text)
        val lost = Aria2Rpc.HandoffSeeding.read(magnet, options("0.0", null, "0"))
        assertFalse(lost.sameAsMagnet)
        assertEquals("no ratio limit", lost.text)
        assertEquals("aria2 reports no seeding limit", Aria2Rpc.HandoffSeeding.read(magnet, options(null, null, "0")).text)
    }

    @Test fun magnetLimitRequiresTheSameLinkedPayloadThroughReadback() = runBlocking {
        for (scenario in listOf("ok", "restart", "owner", "parent", "late", "edited", "lost", "after")) {
            val parentId = "c123000000000001"
            val child = job(gid, "paused", true).put("following", parentId)
            val parent = job(parentId, "complete", true).put("followedBy", JSONArray().put(gid))
            parent.getJSONObject("bittorrent").remove("info")
            val f = Fixture(child, job("b123000000000001", "paused", false),
                expectedStatusFields = setOf("gid", "following", "infoHash", "totalLength"))
            f.stopped.put(parent)
            f.jobOptions = JSONObject().put("max-download-limit", "0").put("max-upload-limit", "2")
                .put("bt-max-peers", "55")
            f.options = JSONObject().put("max-overall-download-limit", "100").put("max-overall-upload-limit", "0")
            var current = true
            var sampled = false
            val client = Aria2Rpc(endpoint, secret) { address, bytes ->
                f.wire.exchange(address, bytes).also {
                    if (sampled && f.methods.last() == "aria2.tellStopped")
                        f.jobOptions!!.put("max-download-limit", "8192")
                }
            }.AddClient("aria") { current }
            val held = requireNotNull(client.reviewHeldSelection(hash))
            val before = held.transferLimits()
            when (scenario) {
                "owner" -> current = false
                "restart" -> f.session = "b".repeat(40)
                "parent" -> parent.put("followedBy", JSONArray().put("d123000000000001"))
                "edited" -> f.afterJobRead = { sampled = true }
                "late" -> f.afterJobRead = { child.remove("following") }
                "lost" -> f.lostReply = true
                "after" -> f.afterJobRead = { if (f.writes.isNotEmpty()) child.remove("following") }
            }
            var sent = 0
            kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { sent++ }) {
                val outcome = held.changeLimit(hash, before, Aria2TransferLimit.DOWNLOAD, 65537L)
                when (scenario) {
                    "ok" -> assertTrue(outcome is ClientOperationOutcome.Verified)
                    "lost", "after" -> assertTrue(outcome is ClientOperationOutcome.Uncertain)
                    else -> assertTrue(scenario, outcome is ClientOperationOutcome.Refused)
                }
            }
            assertEquals(scenario, if (scenario in setOf("ok", "after", "lost")) 1 else 0, sent)
            assertEquals(sent, f.writes.size)
            if (sent == 1) assertEquals("max-download-limit" to "65537", f.writes.single())
        }
    }

    @Test fun freshMagnetReviewAllowsOnlyExactPausedSelection() = runBlocking {
        for (scenario in listOf("ok", "ignored", "lost", "moved", "restart", "changed", "parent", "sibling", "owner", "late", "cleanup")) {
            val parentId = "c123000000000001"
            val files = JSONArray()
            for (i in 1..3) files.put(JSONObject().put("index", i.toString()).put("path", "/fixture/$i")
                .put("length", "10").put("completedLength", "0").put("selected", "true"))
            val child = job(gid, "paused", true).put("following", parentId).put("files", files)
            val parent = job(parentId, "complete", true).put("followedBy", JSONArray().put(gid))
            parent.getJSONObject("bittorrent").remove("info")
            val f = Fixture(child, job("b123000000000001", "paused", false), fileReply = files)
            f.stopped.put(parent)
            if (scenario == "cleanup") f.jobOptions!!.put("bt-remove-unselected-file", "true")
            f.lostReply = scenario == "lost"
            var current = true
            val client = Aria2Rpc(endpoint, secret) { address, bytes ->
                if (scenario == "late" && f.methods.count { it == "aria2.tellStatus" } == 6 &&
                    JSONObject(bytes.decodeToString()).getString("method") == "aria2.tellStatus")
                    files.getJSONObject(2).put("selected", "false")
                val reply = f.wire.exchange(address, bytes)
                if (f.methods.last() == "aria2.changeOption" && scenario != "ignored") {
                    files.getJSONObject(1).put("selected", "false")
                    if (scenario == "sibling") files.getJSONObject(2).put("selected", "false")
                }
                reply
            }.AddClient("aria") { current }
            val held = requireNotNull(client.reviewHeldSelection(hash))
            val ops = ClientOperations(held, 1, 0)
            assertEquals(setOf(ClientCapability.FILE_PRIORITIES), ops.session().capabilities)
            val shown = ops.files(hash)
            when (scenario) {
                "moved" -> child.put("dir", "/other")
                "restart" -> f.session = "b".repeat(40)
                "changed" -> files.getJSONObject(2).put("selected", "false")
                "parent" -> {
                    parent.put("gid", "e".repeat(16))
                    child.put("following", "e".repeat(16))
                }
                "owner" -> current = false
            }
            val outcome = kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                ops.setReviewedFilePriorities(hash, shown, mapOf(2 to ClientFilePriority.SKIP))
            }
            when (scenario) {
                "ok" -> assertTrue(outcome is ClientOperationOutcome.Verified)
                "lost" -> assertTrue(outcome is ClientOperationOutcome.Uncertain)
                "ignored", "sibling" -> assertTrue(outcome is ClientOperationOutcome.Pending)
                else -> assertTrue(scenario, outcome is ClientOperationOutcome.Refused)
            }
            if (scenario in setOf("ok", "lost", "ignored", "sibling"))
                assertEquals(listOf("select-file" to "1,3"), f.writes)
            else assertTrue(f.writes.isEmpty())
        }
    }

    @Test fun linkedPayloadChangesOnlyAfterExactFileReviewAndStopsWithoutReusingStart() = runBlocking {
        for (case in listOf("ok", "partial", "regressed", "progress", "skipped", "file-count", "complete", "seed", "no-check", "lost-seed", "changed", "lost", "after", "busy", "journal", "restart",
            "allow-overwrite", "bt-remove-unselected-file", "bt-seed-unverified", "check-integrity", "drift")) {
            val parentId = "c123000000000001"
            val files = JSONArray()
            for (i in 1..2) files.put(JSONObject().put("index", i.toString()).put("path", "/fixture/$i")
                .put("length", "10").put("completedLength", "0").put("selected", (i == 1).toString()))
            val child = job(gid, "paused", true).put("following", parentId).put("files", files)
            val seed = case in setOf("seed", "no-check", "lost-seed")
            val partial = seed || case in setOf("partial", "regressed", "progress", "skipped", "file-count", "complete")
            if (partial) {
                child.put("totalLength", "10").put("completedLength", if (seed || case == "complete") "10" else "4")
                if (seed) child.put("seeder", "true")
                files.getJSONObject(0).put("completedLength", if (seed) "10" else "4")
            }
            val parent = job(parentId, "complete", true).put("followedBy", JSONArray().put(gid))
            parent.getJSONObject("bittorrent").remove("info")
            val sibling = job("b123000000000001", "paused", true).put("infoHash", "d".repeat(40))
            val f = Fixture(child, sibling, fileReply = files)
            f.stopped.put(parent)
            f.jobOptions = JSONObject().put("allow-overwrite", "false").put("bt-remove-unselected-file", "false")
                .put("bt-seed-unverified", "false").put("check-integrity", "true")
            if (seed) f.jobOptions!!.put("bt-hash-check-seed", "true")
            if (case == "no-check") f.afterJobRead = { f.jobOptions!!.put("bt-hash-check-seed", "false") }
            if (case == "drift") f.afterJobRead = { f.jobOptions!!.put("bt-remove-unselected-file", "true") }
            f.allocate = if (partial) 10 else 20
            f.lostReply = case == "lost"
            val client = Aria2Rpc(endpoint, secret) { address, bytes ->
                val method = JSONObject(bytes.decodeToString()).getString("method")
                if (method == "aria2.pause") {
                    f.allocate = null
                    f.active = JSONArray()
                }
                val reply = f.wire.exchange(address, bytes)
                if (case == "lost-seed" && method == "aria2.unpause") child.put("seeder", "false")
                if (case == "regressed" && method == "aria2.unpause")
                    files.getJSONObject(0).put("completedLength", "0")
                if (case == "after" && method == "aria2.unpause") files.getJSONObject(1).put("selected", "true")
                reply
            }.AddClient("aria") { true }
            if (case == "complete") {
                assertNull(client.reviewHeldSelection(hash))
                assertTrue(f.writes.isEmpty())
                continue
            }
            val grant = requireNotNull(client.reviewHeldSelection(hash))
            assertEquals(partial, grant.hasProgress)
            assertEquals(seed, grant.completedSelection)
            if (partial) {
                assertTrue(grant.session().capabilities.isEmpty())
                kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {
                    fail("No selection edit")
                }) {
                    try {
                        grant.setFilePriorities(hash, mapOf(1 to ClientFilePriority.NORMAL, 2 to ClientFilePriority.NORMAL)) { true }
                        fail("Partial selection was editable")
                    } catch (_: ClientRefusedException) { }
                }
            }
            val shown = grant.files(hash)
            when (case) {
                "progress" -> child.put("completedLength", "5")
                "file-count" -> files.getJSONObject(0).put("completedLength", "3")
                "skipped" -> files.getJSONObject(1).put("completedLength", "1")
                "changed" -> files.getJSONObject(1).put("selected", "true")
                "busy" -> sibling.put("status", "waiting")
                "restart" -> f.session = "b".repeat(40)
                "check-integrity" -> f.jobOptions!!.put(case, "false")
                else -> if (f.jobOptions!!.has(case)) f.jobOptions!!.put(case, "true")
            }
            assertTrue(grant.changePayload(shown) is ClientOperationOutcome.Refused)
            kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {
                if (case == "journal") throw ClientRefusedException("journal")
            }) {
                val outcome = grant.changePayload(shown)
                when (case) {
                    "ok", "partial", "seed" -> {
                        assertTrue(outcome is ClientOperationOutcome.Verified)
                        assertTrue(grant.changePayload(shown) is ClientOperationOutcome.Refused)
                        val active = requireNotNull(client.reviewHeldSelection(hash, running = true))
                        assertTrue(active.changePayload(null) is ClientOperationOutcome.Verified)
                        assertEquals(listOf("aria2.unpause" to gid, "aria2.pause" to gid), f.writes)
                    }
                    "lost", "after", "regressed", "lost-seed" -> {
                        assertTrue(outcome is ClientOperationOutcome.Uncertain)
                        assertTrue(grant.changePayload(shown) is ClientOperationOutcome.Refused)
                        assertEquals(listOf("aria2.unpause" to gid), f.writes)
                    }
                    else -> {
                        assertTrue(case, outcome is ClientOperationOutcome.Refused)
                        assertTrue(f.writes.isEmpty())
                    }
                }
            }
        }
    }

    @Test fun metadataPauseNeverFollowsTheChildOrReusesItsReview() = runBlocking {
        for (case in listOf("ok", "restart", "changed", "handoff", "queue", "lost", "options", "journal")) {
            val row = job(gid, "active", true).put("bittorrent", JSONObject()).put("numPieces", "0").put("totalLength", "0")
            val sibling = job("b123000000000001", "paused", true).put("infoHash", "d".repeat(40))
            val f = Fixture(row, sibling)
            f.active.put(row)
            f.allocate = 0
            f.options = JSONObject().put("dir", "/fixture")
            f.jobOptions = JSONObject().put("pause-metadata", "true").put("bt-load-saved-metadata", "false")
                .put("bt-save-metadata", "false").put("rpc-save-upload-metadata", "false").put("bt-metadata-only", "false")
            val client = Aria2Rpc(endpoint, secret) { url, body ->
                if (JSONObject(body.decodeToString()).getString("method") == "aria2.pause") {
                    f.allocate = null
                    f.active = JSONArray()
                    if (case == "handoff") row.put("followedBy", JSONArray().put("f".repeat(16)))
                }
                f.wire.exchange(url, body)
            }.AddClient("aria") { true }
            val grant = requireNotNull(client.reviewMetadata(hash, running = true))
            when (case) {
                "restart" -> f.session = "b".repeat(40)
                "changed" -> row.put("dir", "/other")
                "queue" -> sibling.put("status", "waiting")
                "options" -> f.afterJobRead = { f.jobOptions!!.put("pause-metadata", "false") }
                "lost" -> f.lostReply = true
            }
            assertTrue(grant.change() is ClientOperationOutcome.Refused)
            kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {
                if (case == "journal") throw ClientRefusedException("journal")
            }) {
                val outcome = grant.change()
                when (case) {
                    "ok" -> assertTrue(outcome is ClientOperationOutcome.Verified)
                    "lost", "handoff" -> assertTrue(outcome is ClientOperationOutcome.Uncertain)
                    else -> assertTrue(outcome is ClientOperationOutcome.Refused)
                }
                if (outcome is ClientOperationOutcome.Refused) assertTrue(f.writes.isEmpty())
                else {
                    assertTrue(grant.change() is ClientOperationOutcome.Refused)
                    assertEquals(listOf("aria2.pause" to gid), f.writes)
                }
            }
        }
    }

    @Test fun lostAddReplyBindsGidAndNeverAdoptsAnotherRegistration() = runBlocking {
        val source = ClientAddSource.TorrentFile(
            "d4:infod6:lengthi4e4:name1:x12:piece lengthi16384e6:pieces20:12345678901234567890ee".encodeToByteArray())
        val row = job(gid, "paused", true)
        val fixture = Fixture(row, job("b123000000000001", "paused", false))
        fixture.options = JSONObject().put("dir", "/fixture")
        var sends = 0
        val client = Aria2Rpc(endpoint, secret) { url, body ->
            val request = JSONObject(body.decodeToString())
            if (request.getString("method") != "aria2.addTorrent") fixture.wire.exchange(url, body)
            else {
                sends++
                val params = request.getJSONArray("params")
                assertArrayEquals(source.bytes, java.util.Base64.getDecoder().decode(params.getString(1)))
                assertEquals(0, params.getJSONArray(2).length())
                val options = params.getJSONObject(3)
                assertEquals(4, options.length())
                assertEquals("true", options.getString("pause"))
                assertEquals("false", options.getString("rpc-save-upload-metadata"))
                assertEquals("/fixture", options.getString("dir"))
                assertNotEquals(gid, options.getString("gid"))
                row.put("infoHash", source.infoHash)
                throw IOException("Lost reply")
            }
        }.AddClient("aria") { true }
        val ops = ClientOperations(client, readbackAttempts = 1, readbackDelayMillis = 0)
        val request = ClientAddRequest(source, null, false)
        assertTrue(ops.add(request, "/fixture") is ClientOperationOutcome.Uncertain)
        assertTrue(client.ownsAttempt(source.infoHash))
        assertTrue(ops.add(request, "/fixture") is ClientOperationOutcome.Refused)
        assertEquals(1, sends)
    }

    @Test fun pausedCleanupCanOnlyBeDisabledAfterFreshExplicitRead() = runBlocking {
        val field = Aria2TransferLimit.REMOVE_SKIPPED
        for (case in listOf("ok", "enable", "off", "malformed", "missing", "stale", "waiting", "lost", "sibling")) {
            val row = job(gid, if (case == "waiting") "waiting" else "paused", true)
            val fixture = Fixture(row, job("b123000000000001", "paused", false), expectedStatusFields = emptySet())
            fixture.options = JSONObject().put("max-overall-download-limit", "0").put("max-overall-upload-limit", "0")
            val job = JSONObject().put("max-download-limit", "0").put("max-upload-limit", "0").put("bt-max-peers", "55")
            when (case) {
                "enable", "off" -> job.put(field.key, "false")
                "malformed" -> job.put(field.key, true)
                "missing" -> Unit
                else -> job.put(field.key, "true")
            }
            fixture.jobOptions = job
            val client = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle()
                .operations(hash).client as Aria2LifecycleClient
            val before = client.transferLimits()
            if (case == "stale") job.put(field.key, "false")
            fixture.lostReply = case == "lost"
            fixture.disturbSibling = case == "sibling"
            val result = kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                client.changeLimit(hash, before, field, if (case == "enable") 1L else 0L)
            }
            when (case) {
                "ok" -> assertTrue(result is ClientOperationOutcome.Verified)
                "lost" -> assertTrue(result is ClientOperationOutcome.Uncertain)
                "sibling" -> assertTrue(result is ClientOperationOutcome.Pending)
                else -> assertTrue(case, result is ClientOperationOutcome.Refused)
            }
            assertEquals(if (case in listOf("ok", "lost", "sibling")) listOf(field.key to "false") else emptyList(),
                fixture.writes)
        }
    }

    @Test fun pausedWebSeedLimitsRequireAWantedSourceAndStableCompanions() = runBlocking {
        for (case in listOf("ready", "missing", "skipped", "waiting", "stale", "malformed", "partial", "removed", "badSwitch")) {
            val row = job(gid, if (case == "waiting") "waiting" else "paused", true)
            val uris = JSONArray()
            if (case != "missing") uris.put(JSONObject().put("uri", "https://example.invalid/private-token"))
            row.put("files", JSONArray().put(JSONObject().put("selected", (case != "skipped").toString()).put("uris", uris)))
            val fixture = Fixture(row, job("b123000000000001", "paused", false), expectedStatusFields = emptySet())
            fixture.options = JSONObject().put("max-overall-download-limit", "0").put("max-overall-upload-limit", "0")
            val options = JSONObject().put("max-download-limit", "0").put("max-upload-limit", "0")
                .put("bt-max-peers", "55").put("max-tries", "5").put("retry-wait", "0")
                .put("split", "5").put("max-connection-per-server", if (case == "partial") "0" else "1")
                .put("min-split-size", "20971520").put("stream-piece-selector", "default")
                .put("lowest-speed-limit", "0").put("max-file-not-found", "0")
                .put("enable-http-keep-alive", if (case == "badSwitch") "TRUE" else "true")
                .put("timeout", "60").put("connect-timeout", if (case == "malformed") "0" else "60")
            fixture.jobOptions = options
            val client = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle()
                .operations(hash).client as Aria2LifecycleClient
            var review = client.transferLimits()
            val web = Aria2TransferLimit.entries.filter { it.webSeed }
            val offered = when (case) {
                "ready", "removed", "stale" -> web
                "partial" -> web.filterNot { it.webConnections }
                "malformed" -> web.filterNot { it.webRetryPolicy }
                "badSwitch" -> web.filterNot { it == Aria2TransferLimit.WEB_KEEP_ALIVE }
                else -> emptyList()
            }
            assertEquals(offered, review.available.filter { it.webSeed })
            fun target(field: Aria2TransferLimit) = when (field) {
                Aria2TransferLimit.WEB_MIN_SPLIT -> 1048576L
                Aria2TransferLimit.WEB_KEEP_ALIVE -> 0L
                else -> 2L
            }
            val portable = io.github.gamesbyian.chunks.PortableNativeSettings
            val kind = io.github.gamesbyian.chunks.PortableNativeSettings.Client.ARIA2_TRANSFER
            val text = portable.export(kind, portable.capture(review))
            assertFalse(text.contains("private-token"))
            assertEquals(portable.capture(review), portable.parse(kind, text))
            if (case == "removed") row.remove("files")
            if (case == "stale") options.put("split", "3")
            for (field in web) {
                val result = kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                    client.changeLimit(hash, review, field, target(field))
                }
                if (case in listOf("ready", "partial", "malformed", "badSwitch") && field in offered) {
                    assertTrue(result is ClientOperationOutcome.Verified)
                    review = client.transferLimits()
                    assertEquals(target(field), review[field])
                } else assertTrue(case, result is ClientOperationOutcome.Refused)
            }
            assertEquals(if (case == "removed" || case == "stale") emptyList() else offered.map { it.key to it.wire(target(it)) }, fixture.writes)
        }
    }

    @Test fun pausedPolicyEditsRecheckTheCompanionAndNeverAddAnAbsentSeedTime() = runBlocking {
        for (case in listOf("ratio", "time", "timeout", "missing", "malformed", "stale", "waiting", "lost")) {
            val row = job(gid, if (case == "waiting") "waiting" else "paused", true)
            val fixture = Fixture(row, job("b123000000000001", "paused", false), expectedStatusFields = emptySet())
            fixture.options = JSONObject().put("max-overall-download-limit", "0").put("max-overall-upload-limit", "0")
            val options = JSONObject().put("max-download-limit", "0").put("max-upload-limit", "0")
                .put("bt-max-peers", "55").put("seed-ratio", "1.0").put("bt-tracker-timeout", "60")
            if (case != "missing") options.put("seed-time", if (case == "malformed") "1.5" else "20")
            fixture.jobOptions = options
            val client = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle()
                .operations(hash).client as Aria2LifecycleClient
            val before = client.transferLimits()
            if (case == "stale") options.put("seed-time", "21")
            fixture.lostReply = case == "lost"
            val field = when (case) {
                "missing", "time" -> Aria2TransferLimit.SEED_TIME
                "timeout" -> Aria2TransferLimit.TRACKER_TIMEOUT
                else -> Aria2TransferLimit.SEED_RATIO
            }
            val result = kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                client.changeLimit(hash, before, field, 225L)
            }
            when (case) {
                "ratio", "time", "timeout" -> assertTrue(result is ClientOperationOutcome.Verified)
                "lost" -> assertTrue(result is ClientOperationOutcome.Uncertain)
                else -> assertTrue(result is ClientOperationOutcome.Refused)
            }
            val expected = if (field == Aria2TransferLimit.SEED_RATIO) "2.25" else "225"
            assertEquals(if (result is ClientOperationOutcome.Refused) emptyList() else listOf(field.key to expected),
                fixture.writes)
        }
    }

    @Test fun waitingLimitsRequireAnUnchangedPositionAndNeverRequestStart() = runBlocking {
        for (scenario in listOf("verified", "reordered", "paused", "missing", "lost")) {
            val row = job(gid, "waiting", true)
            val other = job("b123000000000001", "paused", false)
            val fixture = Fixture(row, other, expectedStatusFields = emptySet())
            fixture.options = JSONObject().put("max-overall-download-limit", "0").put("max-overall-upload-limit", "0")
            val field = Aria2TransferLimit.PEER_SPEED
            fixture.jobOptions = JSONObject().put("max-download-limit", "0").put("max-upload-limit", "0")
                .put("bt-max-peers", "55").apply { if (scenario != "missing") put(field.key, "51200") }
            val client = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle()
                .operations(hash).client as Aria2LifecycleClient
            assertTrue(client.supportsLimits(hash))
            val before = client.transferLimits()
            if (scenario == "reordered") fixture.held.add(job("c123000000000001", "paused", false))
            if (scenario == "paused") row.put("status", "paused")
            fixture.lostReply = scenario == "lost"
            val result = kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                client.changeLimit(hash, before, field, 65537L)
            }
            when (scenario) {
                "verified" -> assertTrue(result is ClientOperationOutcome.Verified)
                "lost" -> assertTrue(result is ClientOperationOutcome.Uncertain)
                else -> assertTrue(result is ClientOperationOutcome.Refused)
            }
            val sent = scenario == "verified" || scenario == "lost"
            assertEquals(if (sent) listOf(field.key to "65537") else emptyList(), fixture.writes)
        }
    }

    @Test fun transferLimitEditsBindTheRegistrationAndNeverReplay() = runBlocking {
        for (scenario in listOf("verified", "different-read", "wrong-hash", "missing-fence", "missing-ticket",
            "unchanged", "range", "global-drift", "local-drift", "state", "identity", "restart", "lost", "disturbed",
            "duplicate", "length", "final-length", "readback-length", "unreadable", "denied", "changed-during-read")) {
            val row = job(gid, "paused", true)
            val other = job("b123000000000001", "paused", false)
            val status = if (scenario in setOf("final-length", "readback-length")) JSONObject(row.toString()) else null
            val fixture = Fixture(row, other, statusReadback = status,
                expectedStatusFields = setOf("gid", "status", "infoHash", "totalLength"))
            val options = JSONObject().put("max-download-limit", "0").put("max-upload-limit", "2")
                .put("bt-max-peers", "55").put("http-passwd", "never display")
            fixture.jobOptions = options
            val global = JSONObject().put("max-overall-download-limit", "100").put("max-overall-upload-limit", "0")
            fixture.options = global
            val rpc = Aria2Rpc(endpoint, secret, fixture.wire)
            suspend fun client() = rpc.inspectForLifecycle().operations(hash).client as Aria2LifecycleClient
            val original = client()
            val reviewed = original.transferLimits()
            assertFalse(reviewed.toString().contains("never display"))
            val writer = if (scenario == "different-read") client() else original
            when (scenario) {
                "global-drift" -> global.put("max-overall-download-limit", "50")
                "local-drift" -> options.put("max-upload-limit", "3")
                "length" -> row.put("totalLength", "32767")
                "final-length" -> requireNotNull(status).put("totalLength", "32767")
                "readback-length" -> fixture.afterJobRead = {
                    if (fixture.writes.isNotEmpty()) requireNotNull(status).put("totalLength", "0")
                }
                "duplicate" -> job("b123000000000001", "paused", true).let { copy ->
                    copy.keys().forEach { key -> other.put(key, copy.get(key)) }
                }
                "state" -> row.put("status", "active")
                "identity" -> row.put("infoHash", "a".repeat(40))
                "restart" -> fixture.session = "b".repeat(40)
                "lost" -> fixture.lostReply = true
                "disturbed" -> fixture.disturbSibling = true
                "unreadable" -> options.put("bt-max-peers", 55)
                "changed-during-read" -> fixture.afterJobRead = { options.put("bt-max-peers", "42") }
            }
            var dispatches = 0
            val fence = RemoteWriteOwnerFence { true }
            val ticket = ClientOperationWriteBoundary {
                if (scenario == "denied") throw ClientRefusedException("Receipt unavailable")
                dispatches++
            }
            val context = when (scenario) {
                "missing-fence" -> ticket
                "missing-ticket" -> fence
                else -> fence + ticket
            }
            val value = when (scenario) { "unchanged" -> 0L; "range" -> 2147483648L; else -> 65537L }
            val result = kotlinx.coroutines.withContext(context) {
                writer.changeLimit(if (scenario == "wrong-hash") "b".repeat(40) else hash, reviewed,
                    Aria2TransferLimit.DOWNLOAD, value)
            }
            when (scenario) {
                "verified" -> assertTrue(result is ClientOperationOutcome.Verified)
                "disturbed" -> assertTrue(result is ClientOperationOutcome.Pending)
                "readback-length" -> assertTrue(result is ClientOperationOutcome.Uncertain)
                "lost" -> assertTrue(result is ClientOperationOutcome.Uncertain)
                else -> assertTrue(scenario, result is ClientOperationOutcome.Refused)
            }
            val sent = scenario in setOf("verified", "lost", "disturbed", "readback-length")
            assertEquals(scenario, if (sent) 1 else 0, dispatches)
            assertEquals(scenario, if (sent) listOf("max-download-limit" to "65537") else emptyList(), fixture.writes)
        }
    }

    @Test fun transferLimitsRejectNonCanonicalWireNumbersAndUnsupportedValues() = runBlocking {
        val row = job(gid, "paused", true)
        val fixture = Fixture(row, job("b123000000000001", "paused", false), expectedStatusFields = emptySet())
        fixture.options = JSONObject().put("max-overall-download-limit", "0").put("max-overall-upload-limit", "0")
        val options = JSONObject().put("max-download-limit", "0").put("max-upload-limit", "0")
        fixture.jobOptions = options
        val client = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle().operations(hash).client as Aria2LifecycleClient
        for (raw in listOf(null, JSONObject.NULL, true, 1, "01", "-1", "1e2", "+5", "10001", " 1")) {
            options.put("bt-max-peers", raw)
            try {
                client.transferLimits()
                fail("Expected unsupported value")
            } catch (_: IllegalArgumentException) { }
        }
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun exactRangeModesKeepTheirStableReportCodesAndUnknownModesStayUnavailable() {
        val option = Aria2Limit.SELECTOR
        for ((code, text) in listOf("default", "inorder", "random", "geom").withIndex()) {
            assertEquals(text, option.wire(code.toLong()))
            assertEquals(code.toLong(), Aria2TransferLimit.WEB_SELECTOR.parse(text))
        }
        val options = JSONObject().put("max-concurrent-downloads", "5").put("max-overall-download-limit", "0")
            .put("max-overall-upload-limit", "0").put(option.key, "Unknown")
        assertFalse(option in Aria2GlobalLimits.from(Any(), options, Aria2WaitingQueue(0, 0, emptyList())).available)
        assertNull(option.parse("1"))
    }

    @Test fun futureDefaultsAreOptionalAndUseSingleKeyVerifiedEdits() = runBlocking {
        val other = job("b123000000000001", "paused", false)
            .put("dir", "/fixture").put("totalLength", "0").put("completedLength", "0").put("uploadLength", "0")
        val fixture = Fixture(job(gid, "paused", true), other)
        val options = JSONObject().put("max-concurrent-downloads", "5").put("max-overall-download-limit", "0")
            .put("max-overall-upload-limit", "0")
        fixture.options = options
        val read = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle()
        val edit = read.limitEditor { true }
        val original = read.limits()
        val defaults = Aria2Limit.entries.filter { it.forNewJobs }
        for (field in defaults) {
            assertTrue(edit.apply(original, field, 7) is SettingEditOutcome.Refused)
            options.put(field.key, field.choices?.getValue(0)?.first ?: if (field.isSwitch) "false" else if (field == Aria2Limit.MIN_SPLIT) "20971520" else "2")
        }
        assertTrue(edit.apply(original, Aria2Limit.UPLOAD, 7) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(fixture.writes.isEmpty())
        for (field in defaults) {
            val before = read.limits()
            assertTrue(edit.apply(before, field, field.range.last + 1) is SettingEditOutcome.Refused)
            val target = if (field.choices != null) field.range.last else if (field.isSwitch) 1L else if (field == Aria2Limit.MIN_SPLIT) 3145728L else 7L
            assertTrue(edit.apply(before, field, target) is SettingEditOutcome.Verified)
            assertEquals(target, read.limits()[field])
        }
        options.put("split", "55").put("max-tries", "3000").put("bt-max-peers", "10001")
        val advanced = read.limits()
        assertEquals(55L, advanced[Aria2Limit.SPLIT])
        assertEquals(3000L, advanced[Aria2Limit.TRIES])
        assertEquals(10001L, advanced[Aria2Limit.PEERS])
        assertTrue(edit.apply(advanced, Aria2Limit.SPLIT, 54) is SettingEditOutcome.Refused)
        assertEquals("0 bytes/s", Aria2Limit.PEER_SPEED.display(0))
        assertEquals(defaults.map { it.key to when (it) {
            Aria2Limit.SELECTOR -> "geom"
            Aria2Limit.ENCRYPTION_LEVEL -> "arc4"
            Aria2Limit.PIECE_PRIORITY -> "head,tail"
            Aria2Limit.ALLOCATION -> "falloc"
            Aria2Limit.MIN_SPLIT -> "3145728"
            Aria2Limit.REQUIRE_ENCRYPTION, Aria2Limit.PEER_EXCHANGE, Aria2Limit.LOCAL_DISCOVERY,
            Aria2Limit.KEEP_ALIVE, Aria2Limit.FTP_REUSE -> "true"
            Aria2Limit.SEED_RATIO -> "0.07"
            else -> "7"
        } }, fixture.writes)
    }

    /** Each named or switched torrent default on a real aria2 from CHUNKS_INTEROP_ARIA2_URL/SECRET, then put back. */
    @Test fun liveTorrentDefaultsAreChangedReadBackAndRestored() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_ARIA2_URL").orEmpty()
        org.junit.Assume.assumeTrue("Only with an explicitly configured real client", url.isNotBlank())
        val read = Aria2Rpc(url, System.getenv("CHUNKS_INTEROP_ARIA2_SECRET").orEmpty()).inspectForLifecycle()
        val edit = read.limitEditor { true }
        val fields = listOf(Aria2Limit.REQUIRE_ENCRYPTION, Aria2Limit.ENCRYPTION_LEVEL, Aria2Limit.PEER_EXCHANGE,
            Aria2Limit.LOCAL_DISCOVERY, Aria2Limit.PIECE_PRIORITY, Aria2Limit.TRACKER_INTERVAL, Aria2Limit.ALLOCATION)
        for (field in fields) {
            val before = read.limits()
            val targets = if (field == Aria2Limit.TRACKER_INTERVAL) listOf(1_800L) else field.range.toList()
            for (target in (targets + before[field])) {
                val now = read.limits()
                if (now[field] == target) continue
                val outcome = edit.apply(now, field, target)
                assertTrue("${field.key}=$target $outcome", outcome is SettingEditOutcome.Verified)
            }
            assertEquals(before, read.limits())
        }
        println("CHUNKS_ARIA2_TORRENT_DEFAULTS: changed=${fields.size} restored=true")
    }

    /** O042: a connection preset on a real aria2 is confirmed step by step and goes back to the exact earlier values. */
    @Test fun liveConnectionPresetIsAppliedAndReversed() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_ARIA2_URL").orEmpty()
        org.junit.Assume.assumeTrue("Only with an explicitly configured real client", url.isNotBlank())
        val read = Aria2Rpc(url, System.getenv("CHUNKS_INTEROP_ARIA2_SECRET").orEmpty()).inspectForLifecycle()
        val edit = read.limitEditor { true }
        val before = read.limits()
        val earlier = io.github.gamesbyian.chunks.Aria2ConnectionPreset.earlier(before)
        for (preset in io.github.gamesbyian.chunks.Aria2ConnectionPreset.entries) {
            val changes = preset.changes(read.limits())
            assertTrue("$preset changes something", changes.isNotEmpty())
            val run = io.github.gamesbyian.chunks.Aria2ConnectionPreset.run(read.limits(), changes) { now, field, value -> edit.apply(now, field, value) }
            assertEquals(run.message, changes.size, run.confirmed)
            assertTrue(preset.changes(read.limits()).isEmpty())
        }
        val now = read.limits()
        io.github.gamesbyian.chunks.Aria2ConnectionPreset.run(now, io.github.gamesbyian.chunks.Aria2ConnectionPreset.reversal(earlier, now)) {
            state, field, value -> edit.apply(state, field, value) }
        assertEquals(before, read.limits())
        println("CHUNKS_ARIA2_PRESET: applied=2 restored=true")
    }

    @Test fun sharedOpenFileLimitRequiresIdleAndNeverChangesNewJobDefaults() = runBlocking {
        val other = job("b123000000000001", "waiting", false)
            .put("dir", "/fixture").put("totalLength", "0").put("completedLength", "0").put("uploadLength", "0")
        val fixture = Fixture(job(gid, "paused", true), other)
        fixture.options = JSONObject().put("max-concurrent-downloads", "5").put("max-overall-download-limit", "0")
            .put("max-overall-upload-limit", "0").put("bt-max-open-files", "100").put("min-split-size", "20971520")
        val read = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle()
        val edit = read.limitEditor { true }
        val field = Aria2Limit.OPEN_FILES
        assertTrue(edit.apply(read.limits(), field, 64) is SettingEditOutcome.Refused)
        other.put("status", "paused")
        val before = read.limits()
        assertTrue(edit.apply(before, field, 0) is SettingEditOutcome.Refused)
        assertTrue(edit.apply(before, field, 64) is SettingEditOutcome.Verified)
        assertEquals(20971520L, read.limits()[Aria2Limit.MIN_SPLIT])
        assertEquals(listOf("bt-max-open-files" to "64"), fixture.writes)
    }

    @Test fun seedingDefaultsUseExactDecimalTextAndSkipUnrepresentableReadings() = runBlocking {
        val other = job("b123000000000001", "paused", false)
            .put("dir", "/fixture").put("totalLength", "0").put("completedLength", "0").put("uploadLength", "0")
        val fixture = Fixture(job(gid, "paused", true), other)
        val options = JSONObject().put("max-concurrent-downloads", "5").put("max-overall-download-limit", "0")
            .put("max-overall-upload-limit", "0").put("seed-ratio", "1.0")
        fixture.options = options
        val read = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle()
        val edit = read.limitEditor { true }
        val before = read.limits()
        assertEquals(100L, before[Aria2Limit.SEED_RATIO])
        // aria2 cannot unset seed-time, so an unreported value is never offered.
        assertFalse(Aria2Limit.SEED_TIME in before.available)
        assertTrue(edit.apply(before, Aria2Limit.SEED_TIME, 30) is SettingEditOutcome.Refused)
        assertTrue(edit.apply(before, Aria2Limit.SEED_RATIO, 150) is SettingEditOutcome.Verified)
        assertEquals("1.5", options.getString("seed-ratio"))
        assertEquals(listOf("seed-ratio" to "1.5"), fixture.writes)
        for ((raw, expected) in listOf("0.333" to null, "abc" to null, "01.5" to null, "2" to 200L, "0.0" to 0L)) {
            options.put("seed-ratio", raw)
            assertEquals(raw, expected, read.limits().takeIf { Aria2Limit.SEED_RATIO in it.available }?.get(Aria2Limit.SEED_RATIO))
        }
        for ((raw, expected) in listOf("30" to 30L, "1.5" to null, "0" to 0L)) {
            options.put("seed-time", raw)
            val limits = read.limits()
            assertEquals(raw, expected, limits.takeIf { Aria2Limit.SEED_TIME in it.available }?.get(Aria2Limit.SEED_TIME))
            assertEquals(5L, limits[Aria2Limit.CONCURRENT])
        }
        assertEquals("1", Aria2Limit.SEED_RATIO.wire(100))
        assertEquals("0.05", Aria2Limit.SEED_RATIO.wire(5))
        assertEquals(null, Aria2Limit.SEED_RATIO.parse("1.234"))
    }

    @Test fun globalLimitsBindProcessQueueAndOtherOptionsAndNeverReplay() = runBlocking {
        val other = job("b123000000000001", "paused", false)
            .put("dir", "/fixture").put("totalLength", "0").put("completedLength", "0").put("uploadLength", "0")
        val fixture = Fixture(job(gid, "paused", true), other)
        val options = JSONObject().put("max-concurrent-downloads", "5").put("max-overall-download-limit", "0")
            .put("max-overall-upload-limit", "0").put("rpc-secret", "never display")
        fixture.options = options
        val rpc = Aria2Rpc(endpoint, secret, fixture.wire)
        val read = rpc.inspectForLifecycle()
        var current = true
        val edit = read.limitEditor { current }
        val before = read.limits()
        assertFalse(before.toString().contains("never display"))
        assertTrue(edit.apply(before, Aria2Limit.CONCURRENT, 0) is SettingEditOutcome.Refused)
        assertTrue(rpc.inspectForLifecycle().limitEditor { true }.apply(before, Aria2Limit.UPLOAD, 8) is SettingEditOutcome.Refused)
        current = false
        assertTrue(edit.apply(before, Aria2Limit.DOWNLOAD, 8) is SettingEditOutcome.Refused)
        current = true
        other.put("status", "waiting")
        assertTrue(edit.apply(before, Aria2Limit.CONCURRENT, 3) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(edit.apply(read.limits(), Aria2Limit.CONCURRENT, 3) is SettingEditOutcome.Refused)
        other.put("status", "paused")
        options.put("max-overall-upload-limit", "1")
        assertTrue(edit.apply(before, Aria2Limit.DOWNLOAD, 8) is SettingEditOutcome.ChangedSinceReview)
        options.put("max-overall-upload-limit", "0")
        assertTrue(fixture.writes.isEmpty())
        assertTrue(edit.apply(before, Aria2Limit.CONCURRENT, 3) is SettingEditOutcome.Verified)
        fixture.lostReply = true
        assertTrue(edit.apply(read.limits(), Aria2Limit.UPLOAD, 65537) is SettingEditOutcome.Uncertain)
        val changed = read.limits()
        assertEquals(65537L, changed[Aria2Limit.UPLOAD])
        fixture.session = "b".repeat(40)
        assertTrue(edit.apply(changed, Aria2Limit.DOWNLOAD, 8) is SettingEditOutcome.ChangedSinceReview)
        assertEquals(listOf("max-concurrent-downloads" to "3", "max-overall-upload-limit" to "65537"), fixture.writes)
    }

    @Test fun makeRoomChecksEachReceiptAndWithholdsStartOnAmbiguousPause() = runBlocking {
        for (condition in listOf("both", "one", "stale", "lost", "sibling", "blocked", "foreign", "secondLost",
            "journal", "duplicate", "revoked", "clearance")) {
            val other = job("b123000000000001", "paused", false).put("dir", "/tmp")
                .put("totalLength", "0").put("completedLength", "0").put("uploadLength", "0")
            val fixture = Fixture(job(gid, "paused", true), other, expectedStatusFields = emptySet())
            val first = "c123000000000001"
            val second = "d123000000000001"
            fixture.active.put(job(first, "active", true).put("infoHash", "a".repeat(40)))
            fixture.active.put(job(second, "active", true).put("infoHash", "b".repeat(40)))
            fixture.options = JSONObject().put("max-concurrent-downloads", "2").put("optimize-concurrent-downloads", "false")
                .put("bt-detach-seed-only", "false")
            fixture.allocate = 32768L
            val rpc = Aria2Rpc(endpoint, secret, fixture.wire)
            val ops = rpc.inspectForLifecycle().operations(hash)
            val plan = (ops.client as Aria2LifecycleClient).reviewQueue()
            val receipts = ProtocolOperationReceiptOwner()
            fun key(i: Int) = ProtocolOperationReceiptOwner.Key("account", plan.candidates[i].infoHash)
            val selection = when (condition) {
                "one" -> plan.candidates.take(1)
                "foreign" -> listOf(plan.candidates.first().copy())
                else -> plan.candidates
            }
            var allowClear = false
            when (condition) {
                "clearance" -> receipts.attach(object : ProtocolOperationReceiptOwner.Journal {
                    override fun load() = emptyList<ProtocolOperationReceiptOwner.Persisted>()
                    override fun save(entries: List<ProtocolOperationReceiptOwner.Persisted>) =
                        fixture.writes.isEmpty() || entries.isNotEmpty() || allowClear
                })
                "journal" -> receipts.attach(object : ProtocolOperationReceiptOwner.Journal {
                    override fun load() = emptyList<ProtocolOperationReceiptOwner.Persisted>()
                    override fun save(entries: List<ProtocolOperationReceiptOwner.Persisted>) = entries.isEmpty()
                })
                "duplicate" -> fixture.active.getJSONObject(1).put("infoHash", "a".repeat(40))
                "lost" -> fixture.lostReply = true
                "sibling" -> fixture.disturbSibling = true
                "stale" -> fixture.active.getJSONObject(1).put("dir", "/replaced")
                "blocked" -> checkNotNull(receipts.begin(key(1), "read", ProtocolOperationKind.STOP))
            }
            var starts = 0
            var current = true
            val result = try {
                kotlinx.coroutines.withContext(RemoteWriteOwnerFence { current } + ClientOperationWriteBoundary { starts++ }) {
                    applyAria2Admission(ops, hash, plan, selection, "account", "read", receipts) {
                        if (fixture.writes.size == 1) {
                            if (condition == "secondLost") fixture.lostReply = true
                            if (condition == "revoked") current = false
                        }
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                if (condition != "revoked") throw cancel
                null
            }
            assertEquals(condition == "revoked", result == null)
            val success = condition in setOf("one", "both")
            assertEquals(condition, success, result is ClientOperationOutcome.Verified)
            assertEquals(condition, if (success) 1 else 0, starts)
            val expected = mutableListOf<Pair<String, String>>()
            if (condition !in setOf("stale", "blocked", "foreign", "journal", "duplicate")) expected += "aria2.pause" to first
            if (condition in setOf("both", "secondLost")) expected += "aria2.pause" to second
            if (success) expected += "aria2.unpause" to gid
            assertEquals(condition, expected, fixture.writes)
            assertEquals(condition, condition in setOf("lost", "sibling", "clearance"), receipts.blocksWrite(key(0)))
            assertEquals(condition, condition in setOf("blocked", "secondLost"), receipts.blocksWrite(key(1)))
            if (condition == "clearance") {
                val retained = requireNotNull(receipts.receipt(key(0)))
                assertTrue(retained.clearancePending)
                assertTrue((result as ClientOperationOutcome.Refused).reason.contains("Could not save"))
                suspend fun readAndClear(): Boolean {
                    val row = rpc.inspectForLifecycle().snapshot.torrents.single { it.infoHash == key(0).hash }
                    assertEquals(first, row.gid)
                    assertEquals(Aria2Rpc.State.PAUSED, row.state)
                    return receipts.reconcile(retained.ticket, true)
                }
                assertFalse(readAndClear())
                assertTrue(receipts.blocksWrite(key(0)))
                allowClear = true
                assertTrue(readAndClear())
                assertFalse(receipts.blocksWrite(key(0)))
                assertEquals(listOf("aria2.pause" to first), fixture.writes)
            }
        }
    }

    @Test fun detachedSeedsStayInEveryReadButNeverOfferAFictitiousSlot() = runBlocking {
        for (mode in listOf("spare", "full", "changed", "unknown", "missing", "counted")) {
            val row = job(gid, "paused", true)
            val other = job("b123000000000001", "paused", false).put("dir", "/tmp")
                .put("totalLength", "0").put("completedLength", "0").put("uploadLength", "0")
            val fixture = Fixture(row, other, expectedStatusFields = emptySet())
            val seed = job("c123000000000001", "active", true).put("infoHash", "a".repeat(40))
                .put("completedLength", "32768").put("seeder", "true")
            if (mode == "unknown") seed.remove("seeder")
            fixture.active.put(seed)
            if (mode == "full") fixture.active.put(job("d123000000000001", "active", true).put("infoHash", "b".repeat(40)))
            val options = JSONObject().put("max-concurrent-downloads", "1").put("optimize-concurrent-downloads", "false")
            if (mode != "missing") options.put("bt-detach-seed-only", (mode != "counted").toString())
            fixture.options = options
            val ops = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle().operations(hash)
            val client = ops.client as Aria2LifecycleClient
            if (mode == "unknown" || mode == "missing") {
                assertTrue(runCatching { client.reviewQueue() }.isFailure)
                assertTrue(fixture.writes.isEmpty())
                continue
            }
            val plan = client.reviewQueue()
            assertEquals(if (mode == "counted") 0 else 1, plan.detached)
            assertEquals(mode !in listOf("counted", "full"), plan.startsNow)
            assertEquals(mode == "counted", plan.candidates.any { it.gid == seed.getString("gid") })
            assertEquals(plan.occupied, plan.candidates.size)
            if (mode == "changed") options.put("bt-detach-seed-only", "false")
            if (plan.startsNow) fixture.allocate = 32768L
            var writes = 0
            kotlinx.coroutines.withContext(ClientOperationWriteBoundary { writes++ }) {
                val result = ops.queueAria2(hash, plan)
                if (mode == "changed") assertTrue(result is ClientOperationOutcome.Refused)
                else assertTrue(mode, result is ClientOperationOutcome.Verified)
            }
            assertEquals(if (mode == "changed") 0 else 1, writes)
            assertEquals(List(writes) { "aria2.unpause" to gid }, fixture.writes)
        }
    }

    @Test fun spareSlotRequiresExactPromotionAndPreservesOtherJobs() = runBlocking {
        for (condition in listOf("valid", "changed", "waiting", "length", "sibling", "lost")) {
            val row = job(gid, "paused", true)
            if (condition == "valid") row.put("totalLength", "0")
            val other = job("b123000000000001", "paused", false).put("dir", "/tmp")
                .put("totalLength", "0").put("completedLength", "0").put("uploadLength", "0")
            val fixture = Fixture(row, other, expectedStatusFields = emptySet())
            fixture.active.put(job("c123000000000001", "active", true).put("infoHash", "a".repeat(40)))
            val options = JSONObject().put("max-concurrent-downloads", "2").put("optimize-concurrent-downloads", "false")
                .put("bt-detach-seed-only", "false")
            fixture.options = options
            val ops = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle().operations(hash)
            val review = (ops.client as Aria2LifecycleClient).reviewQueue()
            assertTrue(review.startsNow)
            assertEquals(1, review.occupied)
            if (condition == "changed") options.put("max-concurrent-downloads", "3")
            if (condition != "waiting") fixture.allocate = if (condition == "length") 32769L else 32768L
            fixture.disturbSibling = condition == "sibling"
            fixture.lostReply = condition == "lost"
            var writes = 0
            kotlinx.coroutines.withContext(ClientOperationWriteBoundary { writes++ }) {
                val result = ops.queueAria2(hash, review)
                assertTrue(condition, when (condition) {
                    "valid" -> result is ClientOperationOutcome.Verified
                    "changed" -> result is ClientOperationOutcome.Refused
                    "lost" -> result is ClientOperationOutcome.Uncertain
                    else -> result is ClientOperationOutcome.Pending
                })
                assertEquals(if (condition == "changed") 0 else 1, writes)
                assertEquals(List(writes) { "aria2.unpause" to gid }, fixture.writes)
            }
        }
    }

    @Test fun admissionRequiresSameFullQueuePolicyAndRegistrationAndOneWrite() = runBlocking {
        for (condition in listOf("valid", "active", "limit", "adaptive", "waiting", "session", "lost", "disturbed",
            "cleanup", "unknown", "malformed")) {
            val row = job(gid, "paused", true)
            val other = job("b123000000000001", "paused", false).put("dir", "/tmp")
                .put("totalLength", "0").put("completedLength", "0").put("uploadLength", "0")
            val active = job("c123000000000001", "active", true).put("infoHash", "a".repeat(40))
            val fixture = Fixture(row, other, expectedStatusFields = emptySet())
            fixture.active.put(active)
            val options = JSONObject().put("max-concurrent-downloads", "1").put("optimize-concurrent-downloads", "false")
                .put("bt-detach-seed-only", "false")
            fixture.options = options
            val rpc = Aria2Rpc(endpoint, secret, fixture.wire)
            val ops = rpc.inspectForLifecycle().operations(hash)
            val review = (ops.client as Aria2LifecycleClient).reviewQueue()
            assertEquals(1, review.position)
            when (condition) {
                "cleanup" -> fixture.jobOptions!!.put("bt-remove-unselected-file", "true")
                "unknown" -> fixture.jobOptions!!.remove("bt-remove-unselected-file")
                "malformed" -> fixture.jobOptions!!.put("bt-remove-unselected-file", false)
                "active" -> active.put("gid", "d123000000000001")
                "limit" -> options.put("max-concurrent-downloads", "2")
                "adaptive" -> options.put("optimize-concurrent-downloads", "true")
                "waiting" -> other.put("status", "waiting")
                "session" -> fixture.session = "b".repeat(40)
                "lost" -> fixture.lostReply = true
                "disturbed" -> fixture.disturbSibling = true
                "valid" -> active.put("completedLength", "40")
            }
            var crossings = 0
            kotlinx.coroutines.withContext(ClientOperationWriteBoundary { crossings++ }) {
                val outcome = ops.queueAria2(hash, review)
                when (condition) {
                    "valid" -> {
                        assertTrue(outcome is ClientOperationOutcome.Verified)
                        val latest = rpc.inspectForLifecycle().operations(hash)
                        assertTrue(latest.stopWaiting(hash) is ClientOperationOutcome.Verified)
                        assertEquals(listOf("aria2.unpause" to gid, "aria2.pause" to gid), fixture.writes)
                    }
                    "lost" -> assertTrue(outcome is ClientOperationOutcome.Uncertain)
                    "disturbed" -> assertTrue(outcome is ClientOperationOutcome.Pending)
                    else -> assertTrue(outcome is ClientOperationOutcome.Refused)
                }
                assertEquals(when (condition) { "valid" -> 2; "lost", "disturbed" -> 1; else -> 0 }, crossings)
                assertEquals(crossings, fixture.writes.size)
            }
        }
    }

    @Test fun pausedRemovePreservesBystandersAndNeverDeletesDataOrReplays() = runBlocking {
        for (condition in listOf("valid", "moved", "lost", "waiting", "replaced", "restarted", "disturbed")) {
            val row = job(gid, "paused", true)
            val other = job("b123000000000001", "paused", false).put("dir", "/tmp")
                .put("totalLength", "0").put("completedLength", "0").put("uploadLength", "0")
            val fixture = Fixture(row, other, expectedStatusFields = emptySet())
            val ops = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle().operations(hash)
            when (condition) {
                "moved" -> row.put("dir", "/new-place")
                "replaced" -> row.put("gid", "c123000000000001")
                "restarted" -> fixture.session = "b".repeat(40)
                "waiting" -> other.put("status", "waiting")
                "lost" -> fixture.lostReply = true
                "disturbed" -> fixture.disturbSibling = true
            }
            kotlinx.coroutines.withContext(ClientOperationWriteBoundary { }) {
                assertTrue(ops.remove(hash, true) is ClientOperationOutcome.Refused)
                assertFalse(fixture.removed)
                val outcome = ops.remove(hash, false)
                assertTrue(condition, when (condition) {
                    "valid" -> outcome is ClientOperationOutcome.Verified
                    "lost" -> outcome is ClientOperationOutcome.Uncertain
                    "disturbed" -> outcome is ClientOperationOutcome.Pending
                    else -> outcome is ClientOperationOutcome.Refused
                })
                val sent = condition in listOf("valid", "lost", "disturbed")
                assertEquals(if (sent) 1 else 0, fixture.methods.count { it == "aria2.remove" })
            }
        }
    }

    @Test fun aFinishedOrFailedJobLeavesTheListAndKeepsItsFiles() = runBlocking {
        val ended = "c".repeat(40)
        for (condition in listOf("complete", "error", "lost", "gone", "restarted")) {
            val row = job("c123000000000001", if (condition == "error") "error" else "complete", true).put("infoHash", ended)
                .put("completedLength", if (condition == "error") "16384" else "32768").put("uploadLength", "700")
            val fixture = Fixture(job(gid, "paused", true), job("b123000000000001", "paused", false).put("dir", "/tmp")
                .put("totalLength", "0").put("completedLength", "0").put("uploadLength", "0"), expectedStatusFields = emptySet(),
                afterCount = "2")
            fixture.stopped = JSONArray().put(row)
            val rpc = Aria2Rpc(endpoint, secret, fixture.wire)
            val traffic = rpc.jobTraffic()
            assertEquals(700L, traffic.uploaded.getValue("c123000000000001"))
            assertTrue("a paused job's 0 is not a count", gid in traffic.uploaded && traffic.uploaded[gid] == null)
            assertFalse(fixture.session in traffic.run)
            val ops = rpc.inspectForLifecycle().operations(ended)
            assertEquals(setOf(ClientCapability.REMOVE), ops.session().capabilities)
            when (condition) {
                "gone" -> row.put("infoHash", "d".repeat(40))
                "restarted" -> fixture.session = "b".repeat(40)
                "lost" -> fixture.lostReply = true
            }
            val outcome = kotlinx.coroutines.withContext(ClientOperationWriteBoundary { }) {
                assertTrue(ops.remove(ended, true) is ClientOperationOutcome.Refused)
                ops.remove(ended, false)
            }
            assertTrue("$condition $outcome", when (condition) {
                "complete", "error" -> outcome is ClientOperationOutcome.Verified
                "lost" -> outcome is ClientOperationOutcome.Uncertain
                else -> outcome is ClientOperationOutcome.Refused
            })
            val sent = condition in listOf("complete", "error", "lost")
            assertEquals(if (sent) 1 else 0, fixture.methods.count { it == "aria2.removeDownloadResult" })
            assertEquals(0, fixture.methods.count { it == "aria2.remove" })
        }
    }

    @Test fun pausedRemovalBindsActiveSiblingsEvenWithAnUnchangedActiveCount() = runBlocking {
        for (replace in listOf(false, true)) {
            val target = job(gid, "paused", true)
            val sibling = job("b123000000000001", "paused", false).put("dir", "/tmp")
                .put("totalLength", "0").put("completedLength", "0").put("uploadLength", "0")
            val seed = job("c123000000000001", "active", true).put("infoHash", "b".repeat(40))
                .put("completedLength", "32768").put("seeder", "true")
            val fixture = Fixture(target, sibling, expectedStatusFields = emptySet())
            fixture.active = JSONArray().put(seed)
            val reviewed = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle()
            val ops = reviewed.operations(hash)
            // Normal upload noise is ignored. Replacing the active registration at the same count is not.
            seed.put("uploadLength", "16384")
            if (replace) seed.put("gid", "d123000000000001")
            val outcome = kotlinx.coroutines.withContext(ClientOperationWriteBoundary { }) {
                ops.remove(hash, false)
            }
            assertTrue(if (replace) outcome is ClientOperationOutcome.Refused else outcome is ClientOperationOutcome.Verified)
            assertEquals(if (replace) 0 else 1, fixture.methods.count { it == "aria2.remove" })
            assertEquals(!replace, fixture.removed)
            assertEquals("active", fixture.active.getJSONObject(0).getString("status"))
        }
    }

    @Test fun restartedProcessAndReusedHashFailBeforeDispatch() = runBlocking {
        for (restart in listOf(true, false)) {
            val selected = job(gid, "paused", true)
            val fixture = Fixture(selected, job("b123000000000001", "paused", false))
            val registration = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle()
            val operations = registration.operations(hash)
            assertEquals(setOf(ClientCapability.START_STOP, ClientCapability.FILE_PRIORITIES, ClientCapability.REMOVE), operations.session().capabilities)
            if (restart) fixture.session = "b".repeat(40) else selected.put("gid", "c123000000000001")
            var dispatches = 0
            val outcome = kotlinx.coroutines.withContext(ClientOperationWriteBoundary { dispatches++ }) {
                operations.setStarted(hash, true)
            }
            assertTrue(outcome is ClientOperationOutcome.Refused)
            assertEquals(0, dispatches)
            assertFalse(registration.toString().contains(secret))
            assertFalse(registration.toString().contains(gid))
        }
    }

    @Test fun authenticatedReadPreservesTorrentIdentityAndCountsOtherDownloads(): Unit = runBlocking {
        val fixture = Fixture(job(gid, "paused", true), job("b123000000000001", "waiting", false))
        val snapshot = Aria2Rpc(endpoint, secret, fixture.wire).inspect()
        val torrent = snapshot.torrents.single()
        assertEquals(gid, torrent.gid)
        assertEquals(hash, torrent.infoHash)
        assertEquals("Fixture café", torrent.name)
        assertEquals("/fixture", torrent.reportedDirectory)
        assertEquals(Aria2Rpc.State.PAUSED, torrent.state)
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
        val snapshot = Aria2Rpc(endpoint, secret, fixture.wire).inspect()
        assertEquals(2, snapshot.waitingCount)
        assertEquals(2, snapshot.torrents.single().waitingPosition)
        assertEquals(1, snapshot.nonTorrentCount)
    }

    private fun file(index: String, name: String, size: String, wanted: String) = JSONObject()
        .put("index", index).put("path", "/fixture/Fixture café/$name").put("length", size)
        .put("completedLength", "0").put("selected", wanted)
        .put("uris", JSONArray().put(JSONObject().put("uri", "https://example.invalid/private-key")))

    @Test fun pausedSelectionRequiresExactSiblingsWantedLevelsAndCurrentProcess(): Unit = runBlocking {
        val files = JSONArray(listOf(file("1", "wanted.txt", "16783", "true"), file("2", "other.bin", "31885", "true")))
        val torrent = job(gid, "paused", true).put("files", files)
        val fixture = Fixture(torrent, job("b123000000000001", "paused", false), fileReply = files)
        val ops = Aria2Rpc(endpoint, secret, fixture.wire).inspectForLifecycle().operations(hash)
        val shown = ops.files(hash)
        assertEquals(listOf(1, 2), shown.map { it.index })
        val skip = mapOf(1 to ClientFilePriority.SKIP)
        kotlinx.coroutines.withContext(ClientOperationWriteBoundary { error("Stale or unsupported edit") }) {
            suspend fun refused(change: Map<Int, ClientFilePriority>) {
                assertTrue(ops.setReviewedFilePriorities(hash, shown, change) is ClientOperationOutcome.Refused)
            }
            refused(mapOf(1 to ClientFilePriority.HIGH))
            refused(mapOf(3 to ClientFilePriority.SKIP))
            refused(skip + (2 to ClientFilePriority.SKIP))
            files.getJSONObject(1).put("selected", "false")
            refused(skip)
            files.getJSONObject(1).put("selected", "true")
            torrent.put("status", "active")
            refused(skip)
            torrent.put("status", "paused")
            fixture.session = "c".repeat(40)
            refused(skip)
        }
        assertFalse("aria2.changeOption" in fixture.methods)
    }

    @Test fun detailsReadsRejectForeignRowsAndProcessReplacementEvenWithTheSameHashAndGid(): Unit = runBlocking {
        val files = JSONArray(listOf(file("1", "wanted.txt", "16783", "true")))
        val torrent = job(gid, "paused", true).put("totalLength", "0").put("files", files)
            .put("numPieces", "9").put("pieceLength", "16384").put("bitfield", "a080")
        val fixture = Fixture(torrent, job("b123000000000001", "paused", false),
            fileReply = files, expectedStatusFields = emptySet())
        val client = Aria2Rpc(endpoint, secret, fixture.wire)
        val registration = client.inspectForLifecycle()
        val row = registration.snapshot.torrents.single()
        assertTrue(registration.files(row).single().wanted)
        assertEquals(3, registration.pieces(row).present)
        val duplicate = row.copy()
        assertFalse(registration.canReadFiles(duplicate))
        assertFalse(registration.canReadPieces(duplicate))
        val count = fixture.methods.size
        assertTrue(runCatching { registration.files(duplicate) }.exceptionOrNull() is java.io.IOException)
        assertEquals(count, fixture.methods.size)
        fixture.session = "b".repeat(40)
        assertTrue(runCatching { registration.pieces(row) }.exceptionOrNull() is java.io.IOException)
        assertTrue(runCatching { registration.files(row) }.exceptionOrNull() is java.io.IOException)
        assertFalse(fixture.methods.drop(count).any { it == "aria2.tellStatus" || it == "aria2.getFiles" })
    }

    @Test fun selectedFilesCrossCheckTheExactPausedGidEvenWhenTotalIsUnknown(): Unit = runBlocking {
        val files = JSONArray(listOf(file("1", "Cafe\u0301.txt", "16783", "true"), file("2", "skip.bin", "31885", "false")))
        val torrent = job(gid, "paused", true).put("totalLength", "0").put("files", files)
        val fixture = Fixture(torrent, job("b123000000000001", "paused", false), fileReply = files)
        val reader = Aria2Rpc(endpoint, secret, fixture.wire)
        val selected = reader.inspect().torrents.single()
        val report = reader.inspectFiles(selected)
        assertEquals(listOf(
            Aria2Rpc.FileFact("/fixture/Fixture café/Cafe\u0301.txt", 16783, 0, true),
            Aria2Rpc.FileFact("/fixture/Fixture café/skip.bin", 31885, 0, false)
        ), report)
        assertFalse(report.toString().contains("Cafe"))
        assertEquals(listOf("aria2.getVersion", "aria2.getVersion", "aria2.tellStatus", "aria2.getFiles",
            "aria2.tellStatus"), fixture.methods.takeLast(5))
    }

    @Test fun readsPastTheFirstPageThroughTheShortFinalPiece() = runBlocking {
        val initial = job(gid, "paused", true).put("numPieces", "73").put("pieceLength", "16384")
            .put("bitfield", "ffffffffffffffffdf80")
        val fixture = Fixture(initial, job("b123000000000001", "paused", false), statusReadback = initial,
            expectedStatusFields = setOf("numPieces", "pieceLength", "bitfield"))
        val reader = Aria2Rpc(endpoint, secret, fixture.wire)
        val pieces = reader.inspectPieces(reader.inspect().torrents.single())
        assertEquals(72, pieces.present)
        assertEquals(1, pieces.nextGapPage(0))
        assertEquals(listOf(67), pieces.positions(1, false))
        assertEquals(73, pieces.positions(1, true).last())
        assertEquals(null, pieces.nextGapPage(1))
    }

    @Test fun exactPieceReadbackUsesNativeMsbOrderingAndDistinguishesUnavailableBits(): Unit = runBlocking {
        val initial = job(gid, "paused", true).put("numPieces", "9").put("pieceLength", "16384")
        val known = JSONObject(initial.toString()).put("bitfield", "a080")
        val empty = JSONObject(initial.toString()).put("bitfield", "0000")
        val other = job("b123000000000001", "paused", false)
        for ((readback, expected) in listOf(
            known to listOf(1, 3, 9),
            empty to emptyList(),
            initial to null
        )) {
            val fixture = Fixture(initial, other, statusReadback = readback,
                expectedStatusFields = setOf("numPieces", "pieceLength", "bitfield"))
            val reader = Aria2Rpc(endpoint, secret, fixture.wire)
            val pieces = reader.inspectPieces(reader.inspect().torrents.single())
            assertEquals(9, pieces.total)
            assertEquals(16384L, pieces.nominalPieceBytes)
            assertEquals(expected?.size, pieces.present)
            if (expected != null) {
                assertEquals(expected, pieces.positions(0, true))
                assertEquals((1..9).filterNot { it in expected }, pieces.positions(0, false))
            }
            assertEquals(listOf("aria2.getVersion", "aria2.getVersion", "aria2.tellStatus", "aria2.tellStatus"),
                fixture.methods.takeLast(4))
        }
    }

    @Test fun exactPieceReadbackRefusesChangedIdentityOrInvalidHexPadding(): Unit = runBlocking {
        val exact = job(gid, "paused", true).put("numPieces", "9").put("pieceLength", "16384").put("bitfield", "a080")
        val other = job("b123000000000001", "paused", false)
        val changes = mapOf("gid" to "b123000000000001", "infoHash" to "e".repeat(40),
            "bitfield" to "a081", "pieceLength" to "32768", "numPieces" to "12")
        for ((field, value) in changes) {
            val changed = JSONObject(exact.toString()).put(field, value)
            val fixture = Fixture(exact, other, statusReadback = changed, expectedStatusFields = setOf("bitfield"))
            val reader = Aria2Rpc(endpoint, secret, fixture.wire)
            val selected = reader.inspect().torrents.single()
            assertTrue(runCatching { reader.inspectPieces(selected) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun selectedFileReportsRejectIdentityChangesAndAmbiguousFacts(): Unit = runBlocking {
        val checked = file("1", "exact.txt", "512", "true")
        val expected = job(gid, "paused", true).put("files", JSONArray().put(checked))
        val other = job("b123000000000001", "paused", false)
        val changedHash = JSONObject(expected.toString()).put("infoHash", "f".repeat(40))
        val changedState = JSONObject(expected.toString()).put("status", "active")
        val differentFacts = JSONArray().put(file("1", "exact.txt", "512", "false"))
        val duplicatedPath = JSONArray(listOf(checked, file("2", "exact.txt", "512", "true")))
        val unsafePath = JSONArray().put(file("1", "exact.txt", "512", "true").put("path", "/fixture/../outside.txt"))
        for (fixture in listOf(
            Fixture(expected, other, statusReadback = changedHash, fileReply = expected.getJSONArray("files")),
            Fixture(expected, other, statusReadback = changedState, fileReply = expected.getJSONArray("files")),
            Fixture(expected, other, fileReply = differentFacts),
            Fixture(expected, other, fileReply = duplicatedPath),
            Fixture(expected, other, fileReply = unsafePath)
        )) {
            val reader = Aria2Rpc(endpoint, secret, fixture.wire)
            val selected = reader.inspect().torrents.single()
            try {
                reader.inspectFiles(selected)
                fail("A changed or unsafe file review must be refused")
            } catch (_: IOException) { }
        }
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
                Aria2Rpc(endpoint, secret, fixture.wire).inspect()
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
            val error = runCatching { Aria2Rpc(endpoint, secret, fixture.wire).inspect() }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(2, fixture.statsReads)
        }
    }

    @Test fun unallocatedPausedRegistrationKeepsTotalUnknown(): Unit = runBlocking {
        val pending = job(gid, "paused", true).put("totalLength", "0")
        val fixture = Fixture(pending, job("b123000000000001", "waiting", false))
        val observed = Aria2Rpc(endpoint, secret, fixture.wire).inspect().torrents.single()
        assertNull(observed.totalBytes)
        assertEquals(0L, observed.completedBytes)
    }

    @Test fun validatesEndpointBeforeSendingCredentials() {
        for (address in listOf("http://example.invalid/jsonrpc", "http://localhost/jsonrpc",
            "https://a:secret@example.invalid/jsonrpc", "https://example.invalid/jsonrpc?token=secret",
            "https://example.invalid/jsonrpc#detail", "https://example.invalid/other")) {
            try {
                Aria2Rpc(address, secret, Aria2Rpc.Wire { _, _ -> error("Unexpected access") })
                fail("Unreviewed endpoint accepted")
            } catch (_: IllegalArgumentException) { }
        }
    }
}
