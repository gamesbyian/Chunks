package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** JSON-RPC fixtures only; no fixture can claim live daemon credentials or torrent mutations. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DelugeReadOnlyRpcTest {
    private val endpoint = "https://seedbox.example/account/deluge/json"
    private val daemon = "host-01"
    private val hash = "a".repeat(40)
    private val sid = "serverSessionIdentifier1234567890"

    private fun result(id: Int, jsonValue: String) =
        DelugeReadOnlyRpc.Response(200, """{"id":$id,"error":null,"result":$jsonValue}""")

    private fun login() = DelugeReadOnlyRpc.Response(
        200, """{"id":1,"error":null,"result":true}""",
        mapOf("Set-Cookie" to listOf("_session_id=$sid; Path=/json; HttpOnly"))
    )
    private fun hosts() = result(2, """[["$daemon","127.0.0.1",58846,"localclient"]]""")
    private fun status(state: String = "Online") = result(3, """["$daemon","$state","2.1.1"]""")
    private fun connected() = result(4, """["core.get_torrents_status","core.add_torrent_magnet"]""")
    private fun active(state: String = "Connected", host: String = daemon) =
        result(5, """["$host","$state","2.1.1"]""")
    private fun finalStatus(state: String = "Connected", host: String = daemon) =
        result(7, """["$host","$state","2.1.1"]""")
    private fun update() = result(6, """{"torrents":{"$hash":{"name":"Linux","state":"Downloading","total_size":100,"total_done":30,"download_payload_rate":5,"upload_payload_rate":2,"save_path":"/home/seed"}}}""")

    @Test fun queueDefaultRequiresFreshConfigAndWritesOnlyTheReportedSwitch() = runBlocking {
        var on = false
        var writes = 0
        val client = DelugeClient(RemoteCredentials(endpoint, "", "fixture"), daemon, DelugeReadOnlyRpc.Wire { request ->
            val call = org.json.JSONObject(request.body.decodeToString())
            val id = call.getInt("id")
            when (val method = call.getString("method")) {
                "auth.login" -> login()
                "web.get_hosts" -> result(id, """[["$daemon","127.0.0.1",58846,"fixture"]]""")
                "web.get_host_status" -> result(id, """["$daemon","Connected","2.1"]""")
                "web.connected" -> result(id, "true")
                "daemon.get_method_list" -> result(id, """["core.get_config_values","core.set_config"]""")
                "core.get_config_values" -> result(id, """{"download_location":"/srv/dl","move_completed":false,
                    "move_completed_path":"/srv/done","add_paused":true,"pre_allocate_storage":false,"queue_new_to_top":$on}""")
                "core.set_config" -> {
                    assertEquals("""[{"queue_new_to_top":true}]""", call.getJSONArray("params").toString())
                    writes++
                    on = true
                    result(id, "null")
                }
                else -> error("Unexpected fixture method $method")
            }
        })
        val before = requireNotNull(client.nativeDownloads())
        val editor = ClientDownloadsEditor(client, 1, 0)
        assertTrue(editor.apply(before.copy(addPaused = false), DownloadsField.QUEUE_NEW_FIRST, true)
            is SettingEditOutcome.ChangedSinceReview)
        assertTrue(editor.apply(before, DownloadsField.QUEUE_NEW_FIRST, true) is SettingEditOutcome.Verified)
        assertEquals(1, writes)
    }

    @Test fun nativeBandwidthReadsOnlyTheTwoExactDaemonKeysAndPreservesEncoding() = runBlocking {
        var observed = """{"max_download_speed":73.5,"max_upload_speed":47.25}"""
        val client = DelugeClient(RemoteCredentials(endpoint, "", "fixture"), daemon, DelugeReadOnlyRpc.Wire { request ->
            val call = org.json.JSONObject(request.body.decodeToString())
            val id = call.getInt("id")
            when (val method = call.getString("method")) {
                "auth.login" -> login()
                "web.get_hosts" -> result(id, """[["$daemon","127.0.0.1",58846,"fixture"]]""")
                "web.get_host_status" -> result(id, """["$daemon","Connected","2.1"]""")
                "web.connected" -> result(id, "true")
                "daemon.get_method_list" -> result(id, """["core.get_config_values"]""")
                "core.get_config_values" -> {
                    assertEquals("""[["max_download_speed","max_upload_speed"]]""",
                        call.getJSONArray("params").toString())
                    result(id, observed)
                }
                else -> error("Unexpected fixture method $method")
            }
        })
        assertEquals(NativeBandwidth(NativeBandwidth.Limit(true, 75_264),
            NativeBandwidth.Limit(true, 48_384), null, null), client.nativeBandwidth())
        observed = """{"max_download_speed":-1.0,"max_upload_speed":0}"""
        assertEquals(NativeBandwidth(NativeBandwidth.Limit(false, 0, -1),
            NativeBandwidth.Limit(false, 0, 0), null, null), client.nativeBandwidth())
        observed = """{"max_download_speed":0.1,"max_upload_speed":1}"""
        assertNull(client.nativeBandwidth())
        observed = """{"max_download_speed":1,"max_upload_speed":2,"unrelated":"fixture"}"""
        assertNull(client.nativeBandwidth())
    }

    @Test fun trackerReportReadsOnlyTheExactDaemonTorrentAndRefusesAnotherHash() = runBlocking {
        val other = "b".repeat(40)
        var reply = """{"$hash":{"tracker_status":"Error: private details"}}"""
        var reads = 0
        val client = DelugeClient(RemoteCredentials(endpoint, "", "fixture"), daemon, DelugeReadOnlyRpc.Wire { request ->
            val call = org.json.JSONObject(request.body.decodeToString())
            val id = call.getInt("id")
            when (val method = call.getString("method")) {
                "auth.login" -> login()
                "web.get_hosts" -> result(id, """[["$daemon","127.0.0.1",58846,"fixture"]]""")
                "web.get_host_status" -> result(id, """["$daemon","Connected","2.1.1"]""")
                "web.connected" -> result(id, "true")
                "daemon.get_method_list" -> result(id, """["core.get_torrents_status"]""")
                "core.get_torrents_status" -> {
                    assertEquals("""[{"id":["$hash"]},["tracker_status"]]""", call.getJSONArray("params").toString())
                    reads++
                    result(id, reply)
                }
                else -> error("Unexpected fixture method $method")
            }
        })
        assertEquals(io.github.gamesbyian.chunks.model.LatestTrackerAnnounce.ERROR, client.latestTrackerAnnounce(hash))
        reply = """{"$other":{"tracker_status":"Announce OK"}}"""
        val mismatch = runCatching { client.latestTrackerAnnounce(hash) }.exceptionOrNull()
        assertEquals("Unexpected or ambiguous exact client identity", mismatch?.message)
        assertTrue(mismatch is java.io.IOException)
        reply = "{}"
        assertNull(client.latestTrackerAnnounce(hash))
        assertEquals(3, reads)
    }

    private class Scripted(vararg responses: DelugeReadOnlyRpc.Response) : DelugeReadOnlyRpc.Wire {
        val calls = mutableListOf<DelugeReadOnlyRpc.Request>()
        private val pending = ArrayDeque(responses.toList())
        override suspend fun exchange(request: DelugeReadOnlyRpc.Request): DelugeReadOnlyRpc.Response {
            calls += request
            return pending.removeFirst()
        }
    }

    private fun client(script: Scripted, host: String = daemon, url: String = endpoint) =
        DelugeReadOnlyRpc(RemoteCredentials(url, "", "only-web-password"), host, script)

    @Test fun searchLimitsStayInSelectedDaemonAndDoNotChangeOrdinaryRead() = runBlocking {
        val flags = mutableListOf<Boolean>()
        val fileRequests = mutableListOf<List<String>>()
        val adapter = DelugeClient(RemoteCredentials(endpoint, "", "fixture"), daemon,
            DelugeReadOnlyRpc.Wire { request ->
                val call = org.json.JSONObject(request.body.toString(Charsets.UTF_8))
                val id = call.getInt("id")
                when (val method = call.getString("method")) {
                    "auth.login" -> DelugeReadOnlyRpc.Response(200,
                        """{"id":$id,"error":null,"result":true}""",
                        mapOf("Set-Cookie" to listOf("_session_id=$sid")))
                    "web.get_hosts" -> result(id, """[["$daemon","127.0.0.1",58846,"fixture"]]""")
                    "web.get_host_status" -> result(id, """["$daemon","Connected","2.1"]""")
                    "daemon.get_method_list" -> result(id, """["core.get_torrents_status"]""")
                    "web.connected" -> result(id, "true")
                    "core.get_torrent_status" -> {
                        val params = call.getJSONArray("params")
                        assertEquals(hash, params.getString(0))
                        val fields = params.getJSONArray(1)
                        fileRequests += List(fields.length()) { index -> fields.getString(index) }
                        flags += request.searchBounded
                        when (flags.size) {
                            5 -> DelugeReadOnlyRpc.Response(200, " ".repeat(DelugeReadOnlyRpc.MAX_BODY + 1))
                            7 -> result(id, """{"hash":"$hash","num_files":2,"files":[{"index":0,"path":"a.bin","size":1}],"file_priorities":[4]}""")
                            8 -> result(id, """{"hash":"${"b".repeat(40)}","num_files":2}""")
                            else -> if (fields.length() == 2) {
                                result(id, """{"hash":"$hash","num_files":2}""")
                            } else {
                                result(id, """{"hash":"$hash","num_files":2,"files":[{"index":0,"path":"a.bin","size":1},{"index":1,"path":"b.bin","size":2}],"file_priorities":[4,4]}""")
                            }
                        }
                    }
                    else -> error("Unexpected fixture method $method")
                }
            })
        assertEquals(2, adapter.searchFiles(hash, 2).size)
        try { adapter.searchFiles(hash, 1); fail("over-budget roster") } catch (_: FileSearchLimitReached) {}
        try { adapter.searchFiles(hash, 2); fail("over-budget wire body") } catch (_: FileSearchLimitReached) {}
        try {
            adapter.searchFiles(hash, 2)
            fail("truncated roster")
        } catch (failure: IOException) {
            assertEquals("Deluge file roster changed or was incomplete", failure.message)
        }
        try {
            adapter.searchFiles(hash, 2)
            fail("wrong hash")
        } catch (failure: IOException) {
            assertEquals("Deluge file roster belongs to another transfer", failure.message)
        }
        assertEquals(2, adapter.files(hash).size)
        val readIdentity = listOf("hash", "num_files")
        val readRows = listOf("files", "file_priorities", "file_progress")
        assertEquals(listOf(readIdentity, readIdentity + readRows, readIdentity,
            readIdentity, readIdentity + readRows, readIdentity, readIdentity + readRows, readIdentity,
            readRows), fileRequests)
        assertEquals(List(8) { true } + false, flags)
    }

    @Test fun lateDelugeVectorReadCannotReplaceTheReviewedLayout() = runBlocking {
        var fileReads = 0
        var writes = 0
        val client = DelugeClient(RemoteCredentials(endpoint, "", "fixture-password"), daemon,
            DelugeReadOnlyRpc.Wire { request ->
                val call = org.json.JSONObject(request.body.toString(Charsets.UTF_8))
                val id = call.getInt("id")
                when (val method = call.getString("method")) {
                    "auth.login" -> DelugeReadOnlyRpc.Response(200,
                        """{"id":$id,"error":null,"result":true}""",
                        mapOf("Set-Cookie" to listOf("_session_id=$sid")))
                    "web.get_hosts" -> result(id, """[["$daemon","127.0.0.1",58846,"fixture"]]""")
                    "web.get_host_status" -> result(id, """["$daemon","Connected","2.1"]""")
                    "daemon.get_method_list" -> result(id, """["core.set_torrent_options"]""")
                    "web.connected" -> result(id, "true")
                    "core.get_config_value" -> result(id, """"/data"""")
                    "core.get_torrent_status" -> {
                        fileReads++
                        val secondPath = if (fileReads == 1) "root/other.bin" else "different/other.bin"
                        result(id, """{"files":[{"index":0,"path":"root/selected.bin","size":42},
                            {"index":1,"path":"$secondPath","size":84}],"file_priorities":[4,4]}""")
                    }
                    "core.set_torrent_options" -> { writes++; result(id, "null") }
                    else -> error("Unexpected fixture method $method")
                }
            })
        val reviewed = listOf(
            ClientFile(0, "root/selected.bin", 42L, null, ClientFilePriority.NORMAL),
            ClientFile(1, "root/other.bin", 84L, null, ClientFilePriority.NORMAL))
        val outcome = ClientOperations(client, readbackAttempts = 1)
            .setReviewedFilePriorities(hash, reviewed, mapOf(0 to ClientFilePriority.HIGH))
        assertTrue("$outcome", outcome is ClientOperationOutcome.Refused)
        assertEquals(2, fileReads)
        assertEquals(0, writes)
    }

    @Test fun exactRegisteredDaemonMustBeVerifiedBeforeSessionConnectAndInventoryRead() = runBlocking {
        val script = Scripted(login(), hosts(), status(), connected(), active(), update(), finalStatus())
        val snapshot = client(script).inspect()
        assertEquals(daemon, snapshot.selectedDaemonId)
        assertEquals("2.1.1", snapshot.daemonVersion)
        assertEquals(hash, snapshot.torrents.single().hash)
        assertEquals(100L, snapshot.torrents.single().totalSizeBytes)
        assertEquals(30L, snapshot.torrents.single().completedBytes)
        assertEquals(5L, snapshot.torrents.single().downloadBytesPerSecond)
        assertEquals(listOf("auth.login", "web.get_hosts", "web.get_host_status",
            "web.connect", "web.get_host_status", "web.update_ui", "web.get_host_status"),
            script.calls.map { org.json.JSONObject(it.body.toString(Charsets.UTF_8)).getString("method") })
        assertTrue(script.calls.all { it.endpoint.toString() == endpoint })
        assertNull(script.calls[0].sessionCookie)
        assertTrue(script.calls.drop(1).all { it.sessionCookie == "_session_id=$sid" })
        assertFalse(script.calls.first().toString().contains("only-web-password"))
        val selection = org.json.JSONObject(script.calls[3].body.toString(Charsets.UTF_8))
        assertEquals(daemon, selection.getJSONArray("params").getString(0))
        assertEquals("web.get_host_status",
            org.json.JSONObject(script.calls.last().body.toString(Charsets.UTF_8)).getString("method"))
    }

    @Test fun ratioAndAddedDateReachTheTransferRowAndOddValuesStayUnknown() = runBlocking {
        var finished: Long? = null
        suspend fun observed(extra: String): io.github.gamesbyian.chunks.model.UnifiedTransferObservation {
            val reply = update().let { it.copy(body = it.body.replace("\"name\":\"Linux\"", "\"name\":\"Linux\"$extra")) }
            val script = Scripted(login(), hosts(), status(), connected(), active(), reply, finalStatus())
            val inventory = client(script).inspect()
            finished = inventory.torrents.single().finishedAtEpochMillis
            val asked = script.calls.map { it.body.toString(Charsets.UTF_8) }.single { "web.update_ui" in it }
            assertTrue("\"ratio\"" in asked && "\"time_added\"" in asked && "\"completed_time\"" in asked)
            return io.github.gamesbyian.chunks.model.RemoteProtocolObservations.deluge(
                io.github.gamesbyian.chunks.model.EnvironmentId("exact-daemon"), inventory).single()
        }
        val known = observed(",\"ratio\":2.5,\"time_added\":1700000000.25,\"completed_time\":1700000600,\"total_remaining\":12")
        assertEquals(2_500L, known.ratioThousandths)
        assertEquals(1_700_000_000_000L, known.addedAtEpochMillis)
        assertEquals(1_700_000_600_000L, finished)
        assertEquals("an incomplete transfer is not finished", null, known.finishedAtEpochMillis)
        assertEquals("Wanted files only, not total size less total done", 12L, known.remainingWantedBytes)
        for (extra in listOf("", ",\"ratio\":-1.0,\"time_added\":0,\"completed_time\":0", ",\"ratio\":null,\"time_added\":\"x\"")) {
            assertEquals(null, observed(extra).ratioThousandths)
            assertEquals(null, observed(extra).remainingWantedBytes)
            assertEquals(null, observed(extra).addedAtEpochMillis)
            assertEquals(null, finished)
        }
    }

    @Test fun anAlreadyBoundDaemonIsNeverReconnectedButStillProvesInventoryCapability() = runBlocking {
        // #2109: web.connect re-establishes the shared slot, breaking another
        // Chunks session's bracketed read or write on the same Web UI.
        for (methods in listOf("""["core.get_torrents_status"]""", """["get_torrents_status"]""")) {
            val script = Scripted(login(), hosts(), status("Connected"), result(4, methods), active(), update(), finalStatus())
            assertEquals(hash, client(script).inspect().torrents.single().hash)
            val sent = script.calls.map { org.json.JSONObject(it.body.toString(Charsets.UTF_8)).getString("method") }
            assertFalse("no reconnect of an already bound daemon", "web.connect" in sent)
            assertEquals("daemon.get_method_list", sent[3])
        }
        val incapable = Scripted(login(), hosts(), status("Connected"), result(4, """["pause_torrent"]"""))
        try { client(incapable).inspect(); fail("Bound daemon without inventory capability accepted") }
        catch (expected: IOException) { assertEquals(4, incapable.calls.size) }
    }

    @Test fun inventoryIsDiscardedWhenTheSelectedDaemonIsNotBoundAfterTheRead() = runBlocking {
        for (after in listOf(finalStatus("Online"), finalStatus(host = "another-daemon"), result(7, "true"))) {
            val script = Scripted(login(), hosts(), status(), connected(), active(), update(), after)
            try { client(script).inspect(); fail("A read that may have come from another daemon was accepted") }
            catch (expected: IOException) { assertEquals(7, script.calls.size) }
        }
    }

    @Test fun refusedLoginOrMissingCookieNeverProceedsToHostList() = runBlocking {
        val responses = listOf(
            result(1, "false"),
            result(1, "true"),
            DelugeReadOnlyRpc.Response(200, """{"id":1,"error":{"code":1},"result":null}"""),
            DelugeReadOnlyRpc.Response(302, "")
        )
        for (reply in responses) {
            val script = Scripted(reply)
            try { client(script).inspect(); fail("Unverified Deluge web login accepted") }
            catch (expected: IOException) { assertEquals(1, script.calls.size) }
        }
    }

    @Test fun missingDuplicateAndOfflineHostsAreRejectedBeforeAnySessionSelection() = runBlocking {
        val missing = Scripted(login(), result(2, """[["other-host","127.0.0.1",58846,"local"]]"""))
        try { client(missing).inspect(); fail("Wrong daemon selected") }
        catch (expected: IOException) { assertEquals(2, missing.calls.size) }
        val duplicate = Scripted(login(),
            result(2, """[["$daemon","127.0.0.1",58846,"a"],["$daemon","127.0.0.1",58847,"b"]]"""))
        try { client(duplicate).inspect(); fail("Ambiguous daemon selected") }
        catch (expected: IOException) { assertEquals(2, duplicate.calls.size) }
        val offline = Scripted(login(), hosts(), status("Offline"))
        try { client(offline).inspect(); fail("Offline daemon selected") }
        catch (expected: IOException) { assertEquals(3, offline.calls.size) }
    }

    @Test fun unrelatedDaemonMethodsNeverImplyInventoryReadAuthorization() = runBlocking {
        val missingMethod = Scripted(login(), hosts(), status(),
            result(4, """["core.pause_torrent","core.get_session_status"]"""))
        try { client(missingMethod).inspect(); fail("Non-inventory daemon methods accepted") }
        catch (expected: IOException) { assertEquals(4, missingMethod.calls.size) }
    }

    @Test fun failureToConnectOrUnexpectedDaemonStatusNeverReadsInventory() = runBlocking {
        for (witness in listOf(active("Online"), active(host = "another-daemon"), result(5, "true"))) {
            val session = Scripted(login(), hosts(), status(), connected(), witness)
            try { client(session).inspect(); fail("An exact connected daemon was not verified") }
            catch (expected: IOException) { assertEquals(5, session.calls.size) }
        }
        val wrongHost = Scripted(login(), hosts(), result(3, """["another-daemon","Online","2.1"]"""))
        try { client(wrongHost).inspect(); fail("Cross-daemon status accepted") }
        catch (expected: IOException) { assertEquals(3, wrongHost.calls.size) }
    }

    @Test fun duplicateHashMalformedResultAndUnboundedCountersFailClosed() = runBlocking {
        val cases = listOf(
            result(6, """{"torrents":{"not-a-hash":{"name":"A","state":"Down"}}}"""),
            result(6, """{"torrents":{"$hash":{"name":"A","state":"Down","total_size":-1}}}"""),
            result(6, """{"torrents":{"$hash":{"name":"A","state":"Down","total_size":"55"}}}"""),
            result(6, """{"unexpected":"no torrents field"}"""),
            result(7, """{"torrents":{}}""")
        )
        for (body in cases) {
            val script = Scripted(login(), hosts(), status(), connected(), active(), body)
            try { client(script).inspect(); fail("Malformed Deluge snapshot accepted") }
            catch (expected: IOException) { assertEquals(6, script.calls.size) }
        }
    }

    @Test fun metadataPendingCanHaveUnknownCountersAndNoSavePath() = runBlocking {
        val script = Scripted(login(), hosts(), status(), connected(), active(),
            result(6, """{"torrents":{"$hash":{"name":"Pending","state":"Downloading"}}}"""), finalStatus())
        val row = client(script).inspect().torrents.single()
        assertNull(row.totalSizeBytes)
        assertNull(row.completedBytes)
        assertNull(row.reportedSavePath)
    }

    @Test fun unsafeJsonEndpointsAreRejectedBeforeLogin() {
        val bad = listOf(
            "http://public.example/deluge/json",
            "https://alice:secret@seedbox.example/deluge/json",
            "https://seedbox.example/deluge/json?token=secret",
            "https://seedbox.example/a%252fother/json",
            "https://seedbox.example/deluge/../json",
            "https://seedbox.example/deluge/"
        )
        for (url in bad) {
            try { client(Scripted(), url = url); fail("Unsafe Deluge endpoint accepted") }
            catch (expected: IllegalArgumentException) {
                assertFalse(expected.message.orEmpty().contains("secret"))
                assertFalse(expected.message.orEmpty().contains(url))
            }
        }
        try { client(Scripted(), host = "other/host"); fail("Arbitrary daemon ID accepted") }
        catch (expected: IllegalArgumentException) { }
    }
}
