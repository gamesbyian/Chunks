package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Version and identity receipts, not a simulated end-to-end Chunks connection. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransmissionReadOnlyRpcTest {
    private val endpoint = "https://seedbox.example/account-one/transmission/rpc"
    private val hashA = "a".repeat(40)
    private val hashB = "b".repeat(40)

    private fun response(status: Int, json: String = "", headers: Map<String, List<String>> = emptyMap()) =
        TransmissionReadOnlyRpc.Response(status, headers, json)

    private fun legacySession(version: Int) = response(200,
        """{"result":"success","arguments":{"rpc-version":$version,"version":"4.1.3"}}""")

    private fun legacyTorrents(torrents: String) = response(200,
        """{"result":"success","arguments":{"torrents":[$torrents]}}""")

    private fun modernTorrents(id: Int, torrents: String) = response(200,
        """{"jsonrpc":"2.0","id":$id,"result":{"torrents":[$torrents]}}""")

    private fun legacyRow(hash: String) =
        """{"id":42,"hashString":"$hash","name":"Linux ISO","totalSize":100,"leftUntilDone":25,"downloadDir":"/storage/a","status":4,"rateDownload":10,"rateUpload":2}"""

    private fun modernRow(hash: String, id: Int = 42) =
        """{"id":$id,"hash_string":"$hash","name":"Linux ISO","total_size":100,"left_until_done":25,"download_dir":"/storage/a","status":4,"rate_download":10,"rate_upload":2}"""

    private class Scripted(vararg replies: TransmissionReadOnlyRpc.Response) : TransmissionReadOnlyRpc.Wire {
        val seen = mutableListOf<TransmissionReadOnlyRpc.Request>()
        private val queue = ArrayDeque(replies.toList())
        override suspend fun exchange(request: TransmissionReadOnlyRpc.Request): TransmissionReadOnlyRpc.Response {
            seen += request
            return queue.removeFirst()
        }
    }

    private fun client(script: Scripted, username: String = "alice") =
        TransmissionReadOnlyRpc(RemoteCredentials(endpoint, username, "dont-log-this-password"), script)

    private fun stoppedPieceReport(id: Int = 42, valid: Long = 18384, bits: String = "oA==") =
        """{"id":$id,"hashString":"$hashA","addedDate":1000,"downloadDir":"/private/test","status":0,
        "metadataPercentComplete":1.0,"pieceCount":3,"pieceSize":16384,"totalSize":34768,"haveValid":$valid,
        "haveUnchecked":0,"pieces":"$bits"}""".trimIndent()

    @Test fun ratioAndAddedDateReachTheTransferRowAndOddValuesStayUnknown() = runBlocking {
        for (modern in listOf(false, true)) {
            fun reply(extra: String) = if (modern) modernTorrents(2, modernRow(hashA).dropLast(1) + extra)
                else legacyTorrents(legacyRow(hashA).dropLast(1) + extra)
            val ratio = if (modern) "upload_ratio" else "uploadRatio"
            val added = if (modern) "added_date" else "addedDate"
            val done = if (modern) "done_date" else "doneDate"
            var finished: Long? = null
            suspend fun row(extra: String): io.github.gamesbyian.chunks.model.UnifiedTransferObservation {
                val script = Scripted(legacySession(if (modern) 18 else 17), reply(extra))
                val inventory = client(script).inspect()
                finished = inventory.torrents.single().finishedAtEpochMillis
                val fields = JSONObject(script.seen.last().body.decodeToString())
                    .getJSONObject(if (modern) "params" else "arguments").getJSONArray("fields").toString()
                assertTrue(ratio in fields && added in fields && done in fields)
                return io.github.gamesbyian.chunks.model.RemoteProtocolObservations.transmission(io.github.gamesbyian.chunks.model.EnvironmentId("exact-profile"), inventory).single()
            }
            val known = row(""","$ratio":1.25,"$added":1700000000,"$done":1700000600}""")
            assertEquals(1_250L, known.ratioThousandths)
            assertEquals(25L, known.remainingWantedBytes)
            assertEquals(1_700_000_000_000L, known.addedAtEpochMillis)
            assertEquals(1_700_000_600_000L, finished)
            assertEquals("an incomplete transfer is not finished", null, known.finishedAtEpochMillis)
            for (extra in listOf("}", ""","$ratio":-2,"$added":0,"$done":0}""", ""","$ratio":"x","$added":[]}""")) {
                val unknown = row(extra)
                assertEquals(null, unknown.ratioThousandths)
                assertEquals(null, unknown.addedAtEpochMillis)
                assertEquals(null, finished)
            }
        }
    }

    @Test fun pieceReportCorroboratesTheBitOrderAndShortTailThroughTheSameSignedInEndpoint() = runBlocking {
        val native = legacyTorrents(stoppedPieceReport())
        val script = Scripted(response(401, headers = mapOf("WWW-Authenticate" to listOf("Basic realm=Transmission"))),
            response(409, headers = mapOf("X-Transmission-Session-Id" to listOf("fixture-csrf"))), native, native)
        val adapter = TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), script)
        val report = requireNotNull(adapter.readPieceMap(hashA, TransmissionPieceStates.VERSION))
        assertEquals(listOf(1, 0, 1), report.ranges.map { it.downloaded })
        assertEquals(listOf(0, 1, 0), report.ranges.map { it.notDownloaded })
        assertEquals(3, report.pieceCount)
        assertEquals(4, script.seen.size)
        assertTrue(script.seen.takeLast(2).all { it.authorization != null && it.endpoint.toString() == endpoint })
        script.seen.forEach { call ->
            assertTrue(call.searchBounded)
            val request = JSONObject(call.body.decodeToString())
            assertEquals("torrent-get", request.getString("method"))
            val args = request.getJSONObject("arguments")
            assertEquals(hashA, args.getJSONArray("ids").getString(0))
            val fields = args.getJSONArray("fields")
            assertEquals(TransmissionPieceStates.fields, (0 until fields.length()).map(fields::getString))
        }
    }

    @Test fun reviewedTransmission41BuildsKeepBothStoppedReadsAndRejectDrift() = runBlocking {
        for (version in listOf("4.1.0-beta.2 (ac5c9e082d)", "4.1.1 (56442e2929)", "4.1.5 (004527f8d1)")) {
            for (replacement in listOf(false, true)) {
                val script = Scripted(legacyTorrents(stoppedPieceReport()),
                    legacyTorrents(stoppedPieceReport(id = if (replacement) 43 else 42)))
                val actual = TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), script)
                    .readPieceMap(hashA, version)
                if (replacement) assertNull(actual)
                else assertEquals(listOf(1, 0, 1), requireNotNull(actual).ranges.map { it.downloaded })
                assertEquals(2, script.seen.size)
            }
        }
    }

    @Test fun activeMapsNeedMatchingStatusAndVerifiedTotals() = runBlocking {
        val partial = stoppedPieceReport()
        val complete = stoppedPieceReport(valid = 34768, bits = "4A==")
        fun String.status(code: Int) = replace("\"status\":0", "\"status\":$code")
        for (version in TransmissionClient.pieceMapVersions) {
            suspend fun read(first: String, second: String = first): List<Int>? {
                val wire = Scripted(legacyTorrents(first), legacyTorrents(second))
                return TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), wire)
                    .readPieceMap(hashA, version)?.ranges?.map { it.downloaded }
            }
            assertEquals(listOf(1, 0, 1), read(partial.status(4)))
            assertEquals(listOf(1, 1, 1), read(complete.status(6)))
            assertNull(read(partial.status(4), partial))
            assertNull(read(complete.status(6), complete))
            assertNull(read(partial.status(6)))
            assertNull(read(complete.status(4)))
            assertNull(read(partial.status(3)))
            assertNull(read(complete.status(5)))
            assertNull(read(partial.status(4).replace("\"haveUnchecked\":0", "\"haveUnchecked\":1")))
        }
    }

    @Test fun pieceReportRefusesUncheckedPiecesInvalidPaddingAndChangedRegistration() = runBlocking {
        val row = stoppedPieceReport()
        val cases = listOf(
            listOf(row.replace(hashA, hashB)),
            listOf(row.replace("\"status\":0", "\"status\":2")),
            listOf(row.replace("\"haveUnchecked\":0", "\"haveUnchecked\":16384")),
            listOf(row.replace("\"metadataPercentComplete\":1.0", "\"metadataPercentComplete\":0.99999999999999999")),
            listOf(stoppedPieceReport(bits = "oQ==")),
            listOf(stoppedPieceReport(bits = "oA")),
            listOf(stoppedPieceReport(valid = 32768)),
            listOf(row, stoppedPieceReport(id = 43)),
            listOf(row, stoppedPieceReport(valid = 16384, bits = "gA=="))
        )
        cases.forEach { replies ->
            val script = Scripted(*replies.map(::legacyTorrents).toTypedArray())
            assertNull(TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), script)
                .readPieceMap(hashA, TransmissionPieceStates.VERSION))
            assertEquals(replies.size, script.seen.size)
        }
        val unsupported = Scripted()
        assertNull(TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), unsupported).readPieceMap(hashA, "4.1.3"))
        assertTrue(unsupported.seen.isEmpty())
    }

    @Test fun restoresOnlyTheDisabledNormalRateAndChecksBothFlags() = runBlocking {
        val native = """{"units":{"speed-bytes":1000},"speed-limit-down":75,"speed-limit-down-enabled":false,
          "speed-limit-up":4,"speed-limit-up-enabled":true,"alt-speed-enabled":true,
          "alt-speed-down":17,"alt-speed-up":3}"""
        fun reply(args: String) = response(200, """{"result":"success","arguments":$args}""")
        val restored = native.replace(":75", ":0")
        val script = Scripted(reply(native), reply(native), reply("{}"), reply(restored),
            reply(restored.replace("false", "true")))
        val adapter = TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), script)
        val before = requireNotNull(adapter.nativeBandwidth())
        val editor = ClientBandwidthEditor(adapter, 1, 0)
        val result = editor.apply(before, BandwidthField.DOWNLOAD, BandwidthTarget.Stored(0))
        assertEquals(BandwidthEditOutcome.Verified(before.copy(download = NativeBandwidth.Limit(false, 0))), result)
        val write = JSONObject(script.seen[2].body.decodeToString())
        assertEquals("session-set", write.getString("method"))
        assertEquals("""{"speed-limit-down":0}""", write.getJSONObject("arguments").toString())
        assertTrue(editor.apply(before, BandwidthField.DOWNLOAD, BandwidthTarget.Stored(0))
            is BandwidthEditOutcome.ChangedSinceReview)
        assertEquals(5, script.seen.size)
    }

    @Test fun nativeBandwidthUsesExactRatesUnitsAndEnableFlagsFromOneReply() = runBlocking {
        val native = """{"units":{"speed-bytes":1024},"speed-limit-down":75,"speed-limit-down-enabled":false,
          "speed-limit-up":4,"speed-limit-up-enabled":true,"alt-speed-enabled":true,
          "alt-speed-down":17,"alt-speed-up":3}"""
        fun reply(args: String) = response(200, """{"result":"success","arguments":$args}""")
        val script = Scripted(reply(native), reply(native.replace(":75", ":75.0").replace(":4,", ":4.0,")),
            reply(native.replace(":75", ":75.00000000000000001")),
            reply(native.replace(":75", ":\"75.0\"")),
            reply(native.replace(":1024", ":1090")),
            reply(native.replace(":75", ":9223372036854775807")),
            reply(native.replace(":true", ":1")),
            reply(native.replace("\"alt-speed-up\":3", "\"alt-speed-up\":3,\"alt-speed-up\":4")))
        val adapter: TorrentClient = TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), script)
        val expected = NativeBandwidth(NativeBandwidth.Limit(false, 76800),
            NativeBandwidth.Limit(true, 4096), NativeBandwidth.Alternate(true, 17408, 3072), 1024, canStoreDisabledRate = true)
        assertEquals(expected, adapter.nativeBandwidth())
        assertEquals(expected, adapter.nativeBandwidth())
        repeat(5) { assertNull(adapter.nativeBandwidth()) }
        try {
            adapter.nativeBandwidth()
            fail("Ambiguous fields must be rejected")
        } catch (_: IOException) {}
        val request = JSONObject(script.seen.first().body.decodeToString())
        assertEquals("session-get", request.getString("method"))
        assertEquals(listOf("units", "speed-limit-down", "speed-limit-down-enabled", "speed-limit-up",
            "speed-limit-up-enabled", "alt-speed-enabled", "alt-speed-down", "alt-speed-up"),
            request.getJSONObject("arguments").getJSONArray("fields").let { array ->
                (0 until array.length()).map(array::getString)
            })
        assertTrue(script.seen.all { it.endpoint.toString() == endpoint })
    }

    @Test fun nativeNetworkReadsPeerPortAndRestartPolicyWithoutClaimingReachability() = runBlocking {
        val common = """"peer-port":51413,"encryption":"preferred","dht-enabled":false,
            "pex-enabled":true,"lpd-enabled":false,"port-forwarding-enabled":false,
            "peer-limit-global":150,"peer-limit-per-torrent":50"""
        fun settings(extra: String) = response(200,
            """{"result":"success","arguments":{$common$extra}}""")
        val script = Scripted(settings(""","peer-port-random-on-start":true"""),
            settings(""","peer-port-random-on-start":false"""),
            settings(""","peer-port-random-on-start":"false""""), settings(""))
        val client = TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), script)
        assertEquals(51413L, requireNotNull(client.nativeNetwork()).let {
            assertEquals(true, it.randomPortOnRestart)
            it.listenPort
        })
        assertEquals(false, requireNotNull(client.nativeNetwork()).randomPortOnRestart)
        repeat(2) { assertNull(requireNotNull(client.nativeNetwork()).randomPortOnRestart) }
        script.seen.forEach {
            assertEquals(endpoint, it.endpoint.toString())
            val request = JSONObject(it.body.decodeToString())
            assertEquals("session-get", request.getString("method"))
            val fields = request.getJSONObject("arguments").getJSONArray("fields")
            assertTrue((0 until fields.length()).map(fields::getString).containsAll(
                listOf("peer-port", "peer-port-random-on-start")))
        }
    }

    @Test fun queuePositionReadsOnlyTheExactTransferAndRefusesInvalidPosition() = runBlocking {
        val script = Scripted(
            legacyTorrents("""{"hashString":"$hashA","queuePosition":0}"""),
            legacyTorrents("""{"hashString":"$hashA","queuePosition":"2"}"""),
            legacyTorrents("""{"hashString":"$hashA","queuePosition":-1}"""),
            legacyTorrents("""{"hashString":"$hashB","queuePosition":0}""")
        )
        val client = TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), script)
        assertEquals(1, client.queuePosition(hashA))
        assertNull(client.queuePosition(hashA))
        assertNull(client.queuePosition(hashA))
        try {
            client.queuePosition(hashA)
            fail("A foreign row cannot supply the selected job's queue position")
        } catch (_: IOException) { }
        script.seen.forEach {
            val request = JSONObject(it.body.toString(Charsets.UTF_8))
            assertEquals("torrent-get", request.getString("method"))
            val ids = request.getJSONObject("arguments").getJSONArray("ids")
            assertEquals(1, ids.length())
            assertEquals(hashA, ids.getString(0))
        }
    }

    @Test fun nativeSettingsRequireFreshAuthenticationForEachObservation() = runBlocking {
        val caps = response(200, """{"result":"success","arguments":{"units":{"speed-bytes":1000},
          "speed-limit-down":40,"speed-limit-down-enabled":true,"speed-limit-up":20,
          "speed-limit-up-enabled":false,"alt-speed-enabled":false,"alt-speed-down":10,"alt-speed-up":5}}""")
        val challenge = response(401, headers = mapOf("WWW-Authenticate" to listOf("Basic realm=\"Transmission\"")))
        val script = Scripted(challenge, caps, caps)
        val client = TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), script)
        assertEquals(40_000L, client.authenticatedNativeBandwidth()?.download?.bytesPerSecond)
        try {
            client.authenticatedNativeBandwidth()
            fail("A reply without an authentication challenge cannot confirm the requested profile")
        } catch (_: ClientRefusedException) { }
        assertEquals(listOf(false, true, false), script.seen.map { it.authorization != null })
    }

    private fun fileRoster(identity: String, count: Int = 2) =
        legacyTorrents("""{$identity,"files":[${List(count) { i ->
            """{"name":"file-$i.bin","length":1,"bytesCompleted":0}"""
        }.joinToString()}],"fileStats":[${List(count) {
            """{"wanted":true,"priority":0,"bytesCompleted":0}"""
        }.joinToString()}]}""")

    @Test fun searchLimitsPreserveExactIdentityAndOrdinaryFileRead() = runBlocking {
        val identity = """"hashString":"$hashA","id":42,"file-count":2"""
        val stamp = legacyTorrents("{$identity}")
        val roster = fileRoster(identity)
        val script = Scripted(stamp, roster, stamp, stamp,
            response(200, " ".repeat(TransmissionReadOnlyRpc.MAX_BODY + 1)), roster)
        val adapter = TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), script)
        assertEquals(2, adapter.searchFiles(hashA, 2).size)
        try { adapter.searchFiles(hashA, 1); fail("over-budget preflight") } catch (_: FileSearchLimitReached) {}
        try { adapter.searchFiles(hashA, 2); fail("over-budget wire body") } catch (_: FileSearchLimitReached) {}
        assertEquals(2, adapter.files(hashA).size)
        assertEquals(listOf(true, true, true, true, true, false), script.seen.map { it.searchBounded })
        val fields = script.seen.map {
            val rpc = JSONObject(it.body.toString(Charsets.UTF_8))
            assertEquals("torrent-get", rpc.getString("method"))
            val args = rpc.getJSONObject("arguments")
            assertEquals(hashA, args.getJSONArray("ids").getString(0))
            val requested = args.getJSONArray("fields")
            List(requested.length()) { index -> requested.getString(index) }
        }
        val preflight = listOf("hashString", "id", "file-count")
        val full = listOf("files", "fileStats")
        assertEquals(listOf(preflight, preflight + full, preflight, preflight, preflight + full,
            listOf("hashString") + full), fields)
    }

    @Test fun searchRefusesTruncationAndNativeReplacementButKeepsLegacyRead() = runBlocking {
        val legacy = """"hashString":"$hashA","id":42"""
        val exact = """$legacy,"file-count":2"""
        val stamp = legacyTorrents("{$exact}")
        val zero = """$legacy,"file-count":0"""
        val script = Scripted(stamp, fileRoster(exact, count = 1),
            stamp, fileRoster(exact.replace("42", "43")),
            stamp, fileRoster(legacy),
            legacyTorrents("{$zero}"), fileRoster(zero), legacySession(17),
            legacyTorrents("{$legacy}"), fileRoster(legacy), legacySession(16),
            legacyTorrents("{$zero}"), fileRoster(zero), legacySession(16))
        val adapter = TransmissionClient(RemoteCredentials(endpoint, "alice", "fixture"), script)
        repeat(4) {
            try {
                adapter.searchFiles(hashA, 2)
                fail("inconsistent Transmission roster")
            } catch (failure: IOException) {
                assertEquals("Transmission file roster changed or was incomplete", failure.message)
            }
        }
        repeat(2) {
            assertEquals(listOf("file-0.bin", "file-1.bin"), adapter.searchFiles(hashA, 2).map { it.path })
        }
    }

    @Test fun legacySessionAndFullInventoryUseOldFieldNamesWithoutAssumingNativeIdsArePortable() = runBlocking {
        val script = Scripted(legacySession(17), legacyTorrents(legacyRow(hashA)))
        val snapshot = client(script).inspect()
        assertEquals(TransmissionReadOnlyRpc.Dialect.LEGACY, snapshot.dialect)
        assertEquals(17, snapshot.rpcVersion)
        assertFalse(snapshot.challengedAuthentication)
        assertEquals(1, snapshot.torrents.size)
        assertEquals(hashA, snapshot.torrents.single().hash)
        assertEquals(75, snapshot.torrents.single().completedBytes)
        assertEquals(42L, snapshot.torrents.single().nativeId)
        assertEquals(10L, snapshot.torrents.single().downloadBytesPerSecond)
        assertTrue(JSONObject(script.seen[1].body.toString(Charsets.UTF_8))
            .getJSONObject("arguments").getJSONArray("fields").toString().contains("hashString"))
        assertEquals("torrent-get", JSONObject(script.seen[1].body.toString(Charsets.UTF_8)).getString("method"))
    }

    @Test fun modernVersionUsesJsonRpc2AndValidatesReturnedRequestId() = runBlocking {
        val script = Scripted(legacySession(19), modernTorrents(2, modernRow(hashA)))
        val snapshot = client(script).inspect()
        assertEquals(TransmissionReadOnlyRpc.Dialect.JSON_RPC_2, snapshot.dialect)
        val request = JSONObject(script.seen[1].body.toString(Charsets.UTF_8))
        assertEquals("2.0", request.getString("jsonrpc"))
        assertEquals("torrent_get", request.getString("method"))
        assertEquals(2, request.getInt("id"))
        assertTrue(request.getJSONObject("params").getJSONArray("fields").toString().contains("hash_string"))
        assertEquals(75L, snapshot.torrents.single().completedBytes)
    }

    @Test fun authenticatedLegacyParserRefusalAllowsOneInventoryReadInTheLegacyDialect() = runBlocking {
        val challenge = response(401, headers = mapOf("WWW-Authenticate" to listOf("Basic realm=\"Transmission\"")))
        val refusesModern = response(200, """{"arguments":0,"result":"no method name"}""")
        val script = Scripted(challenge, legacySession(18), challenge, refusesModern, challenge,
            legacyTorrents(legacyRow(hashA)))
        val result = client(script).inspect()
        assertEquals(TransmissionReadOnlyRpc.Dialect.LEGACY, result.dialect)
        assertTrue(result.challengedAuthentication)
        assertEquals(hashA, result.torrents.single().hash)
        assertEquals(listOf("session-get", "session-get", "torrent_get", "torrent_get", "torrent-get", "torrent-get"),
            script.seen.map { JSONObject(it.body.decodeToString()).getString("method") })
        assertTrue(script.seen.all { it.endpoint.toString() == endpoint })

        val unproven = Scripted(legacySession(18), refusesModern)
        try {
            client(unproven).inspect()
            fail("Unauthenticated refusal permitted a fallback")
        } catch (_: IOException) { }
        assertEquals(2, unproven.seen.size)
    }

    @Test fun valid409TokenOnlyRetriesSameExactEndpointForRead() = runBlocking {
        val token = "opaque-session-token"
        val script = Scripted(
            response(409, headers = mapOf("X-Transmission-Session-Id" to listOf(token))),
            legacySession(17),
            legacyTorrents(legacyRow(hashA))
        )
        val snapshot = client(script).inspect()
        assertEquals(1, snapshot.torrents.size)
        assertEquals(listOf(null, token, token), script.seen.map { it.csrfSession })
        assertTrue(script.seen.all { it.endpoint.toString() == endpoint })
        assertTrue(script.seen.none { it.toString().contains(token) })
    }

    @Test fun explicitBasicChallengeIsScopedAndNotExposedInRequestToString() = runBlocking {
        val script = Scripted(
            response(401, headers = mapOf("WWW-Authenticate" to listOf("Basic realm=\"test\""))),
            legacySession(17),
            legacyTorrents(legacyRow(hashA))
        )
        val snapshot = client(script).inspect()
        assertTrue(snapshot.challengedAuthentication)
        assertNull(script.seen[0].authorization)
        assertTrue(script.seen[1].authorization.orEmpty().startsWith("Basic "))
        assertNull(script.seen[2].authorization)
        assertFalse(script.seen[1].toString().contains("dont-log-this-password"))
    }

    @Test fun missingRepeatedOrMalformed409NeverBecomesAWorkingSession() = runBlocking {
        val cases = listOf(
            Scripted(response(409)),
            Scripted(response(409, headers = mapOf("X-Transmission-Session-Id" to listOf("bad\nvalue")))),
            Scripted(
                response(409, headers = mapOf("X-Transmission-Session-Id" to listOf("one"))),
                response(409, headers = mapOf("X-Transmission-Session-Id" to listOf("two")))
            )
        )
        for (script in cases) {
            try { client(script).inspect(); fail("Session challenge accepted incorrectly") }
            catch (expected: IOException) { assertFalse(expected.message.orEmpty().contains("bad\nvalue")) }
            assertTrue(script.seen.size <= 2)
        }
    }

    @Test fun rejectsRedirectAndWrongAccountResponsesWithoutTryingAnotherPath() = runBlocking {
        val script = Scripted(response(302, headers = mapOf("Location" to listOf("https://other.example/"))))
        try { client(script).inspect(); fail("Redirect accepted") }
        catch (expected: IOException) { assertEquals(1, script.seen.size) }
    }

    @Test fun rejectsIncompleteOrAmbiguousInventoryRatherThanProvingAbsence() = runBlocking {
        val bad = listOf(
            legacyTorrents(legacyRow(hashA) + "," + legacyRow(hashA)),
            modernTorrents(999, modernRow(hashA)),
            modernTorrents(2, modernRow("not-a-hash")),
            modernTorrents(2, modernRow(hashA, 5) + "," + modernRow(hashB, 5)),
            response(200, """{"jsonrpc":"2.0","id":2,"error":{"code":5,"message":"denied"}}""")
        )
        for ((index, outcome) in bad.withIndex()) {
            val sessionVersion = if (index == 0) 17 else 19
            val script = Scripted(legacySession(sessionVersion), outcome)
            try { client(script).inspect(); fail("Unsafe inventory accepted at case " + index) }
            catch (expected: IOException) { assertEquals(2, script.seen.size) }
        }
    }

    @Test fun unsafeEndpointAndMalformedVersionAreRejectedWithoutLeakingSecrets() = runBlocking {
        val invalid = listOf(
            "http://public.example/transmission/rpc",
            "https://alice:secret@host.example/transmission/rpc",
            "https://host.example/transmission/rpc?token=secret",
            "https://host.example/a%252fb/transmission/rpc",
            "https://host.example/../transmission/rpc"
        )
        for (url in invalid) {
            try {
                TransmissionReadOnlyRpc(RemoteCredentials(url, "alice", "secret"), Scripted())
                fail("Unsafe Transmission RPC endpoint accepted")
            } catch (expected: IllegalArgumentException) {
                assertFalse(expected.message.orEmpty().contains("secret"))
            }
        }
        val script = Scripted(legacySession(0))
        try { client(script).inspect(); fail("RPC version zero accepted") }
        catch (expected: IOException) { assertEquals(1, script.seen.size) }
    }

    @Test fun identityAndCountsMustBeCompleteAndUnambiguous() = runBlocking {
        val variants = listOf(
            legacyRow(hashA).replace(""""totalSize":100""", """"totalSize":-1"""),
            legacyRow(hashA).replace(""""leftUntilDone":25""", """"leftUntilDone":101"""),
            legacyRow(hashA).replace(""""hashString":"$hashA"""", """"hashString":23"""),
            legacyRow(hashA).replace(""""name":"Linux ISO"""", """"name":null""")
        )
        for (row in variants) {
            val script = Scripted(legacySession(17), legacyTorrents(row))
            try { client(script).inspect(); fail("Inconsistent torrent accepted") }
            catch (expected: IOException) { assertEquals(2, script.seen.size) }
        }
    }
}
