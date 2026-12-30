package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RTorrentPieceStatesTest {
    private val hash = "a4".repeat(20)
    private val fields = listOf("d.hash", "d.state", "d.is_active", "d.is_open", "d.is_hash_checked", "d.hashing",
        "d.is_meta", "d.directory", "d.size_chunks", "d.completed_chunks")

    @Test fun highBitsKeepTheirExactPositionsAndMustMatchCheckedCount() {
        assertEquals(listOf(1, 0, 1), RTorrentPieceStates.map(3, 2, "A0")?.ranges?.map { it.downloaded })
        assertEquals(listOf(1, 1, 0, 1, 1, 1, 1, 1, 1),
            RTorrentPieceStates.map(9, 8, "dF80")?.ranges?.map { it.downloaded })
        for (invalid in listOf("A", "A000", "A1", "Aé", "Ａ0", " A", "GF")) {
            assertNull(RTorrentPieceStates.map(3, 2, invalid))
        }
        assertNull(RTorrentPieceStates.map(3, 1, "A0"))
        assertNull(RTorrentPieceStates.map(ReportedPieceMap.MAX_PIECES + 1, 0, ""))
    }

    @Test fun packedProjectionMatchesGenericGroupingAcrossUnalignedCells() {
        val bits = java.util.Random(5)
        for (count in listOf(1, 7, 8, 9, 511, 513, 5555, ReportedPieceMap.MAX_PIECES)) {
            val states = BooleanArray(count) { bits.nextBoolean() }
            val bytes = ByteArray((count + 7) / 8)
            for (piece in states.indices) if (states[piece]) {
                val index = piece / 8
                bytes[index] = (bytes[index].toInt() or (0x80 shr (piece % 8))).toByte()
            }
            val generic = ReportedPieceMap.group(count) { if (states[it]) 2 else 0 }
            val packed = ReportedPieceMap.fromCheckedBits(count, bytes) { verified, tail ->
                verified == states.count { it } && tail == states.last()
            }
            assertEquals(generic, packed)
        }
    }

    @Test fun transmissionCountsTheExactShortFinalPiece() {
        val width = 16_384L
        for ((bits, valid) in listOf("gA==" to width, "IA==" to 7L, "oA==" to width + 7L)) {
            val report = TransmissionPieceStates.Report(0, 1, 1, "/fixture", 3, width, 2 * width + 7, valid, bits)
            assertNotNull(report.map())
            assertNull(report.copy(validBytes = valid + 1).map())
        }
    }

    @Test fun exactStoppedMapUsesOnlyReadsThroughAnAuthenticatingGateway() {
        for (build in listOf("0.9.8", "0.16.17")) withServer(version = build) { remote, seen ->
        assertEquals(listOf(1, 0, 1), remote.readPieceMap(hash)?.ranges?.map { it.downloaded })
        assertEquals(listOf("system.client_version", "system.multicall", "d.bitfield", "system.multicall",
            "system.client_version"), seen.toList())
        }
    }

    @Test fun activeMapsRequireTheSameLoadedAndRunningJobThroughout() {
        for (build in RTorrentPieceStates.versions) withServer(version = build, state = 1L) { remote, seen ->
            assertEquals(listOf(1, 0, 1), remote.readPieceMap(hash, active = true)?.ranges?.map { it.downloaded })
            assertEquals(listOf("system.client_version", "system.multicall", "d.bitfield", "system.multicall",
                "system.client_version"), seen.toList())
            assertNull(remote.readPieceMap(hash))
        }
        var load = 1L
        withServer(state = 1L, loaded = { load++ }) { remote, _ -> assertNull(remote.readPieceMap(hash, true)) }
        withServer(state = 1L, loaded = { 0L }) { remote, _ -> assertNull(remote.readPieceMap(hash, true)) }
        withServer(state = 1L, afterBitmap = "C0") { remote, _ -> assertNull(remote.readPieceMap(hash, true)) }
        withServer(state = 1L, active = 0L) { remote, _ -> assertNull(remote.readPieceMap(hash, true)) }
        withServer(state = 1L, checked = 0L) { remote, _ -> assertNull(remote.readPieceMap(hash, true)) }
    }

    @Test fun anUncheckedJobCannotSupplyABitfieldAndChangedPositionsAreRefused() {
        withServer(checked = 0L) { remote, seen ->
            assertNull(remote.readPieceMap(hash))
            assertEquals(listOf("system.client_version", "system.multicall"), seen.toList())
        }
        withServer(afterBitmap = "C0") { remote, _ -> assertNull(remote.readPieceMap(hash)) }
        withServer(afterPlace = "/another-place") { remote, _ -> assertNull(remote.readPieceMap(hash)) }
        withServer(afterHash = "dc".repeat(20)) { remote, _ -> assertNull(remote.readPieceMap(hash)) }
        withServer(version = "0.9.7") { remote, seen ->
            assertNull(remote.readPieceMap(hash))
            assertEquals(listOf("system.client_version"), seen.toList())
        }
    }

    private val job = RemoteTransfer(hash, "test", 90L, 60L, false, "/fixture", metadataPending = false)

    @Test fun eachChangeUsesOneAuthenticatedWriteAndIndependentReadback() {
        for (build in listOf("0.9.8", "0.16.17")) withServer(version = build) { remote, seen ->
            val editor = RTorrentTransferEditor(remote, job)
            for (field in RTorrentTransferField.entries) {
                val before = requireNotNull(editor.read())
                val target = if (field.minimum) 3L else 17L
                val result = editor.edit.apply(before, field, target)
                assertEquals(SettingEditOutcome.Verified(before.proposed(field, target)), result)
            }
            assertEquals(RTorrentTransferField.entries.map { it.method + ".set" }, seen.filter { it.endsWith(".set") })
        }
    }

    @Test fun rejectChangedBuildReloadAndConflictingLimitsWithoutDispatch() {
        var loaded = 1L
        var build = "0.9.8"
        withServer(loaded = { loaded }, reported = { build }) { remote, seen ->
            val editor = RTorrentTransferEditor(remote, job)
            val before = requireNotNull(editor.read())
            val field = RTorrentTransferField.UP_MIN
            assertTrue(editor.edit.apply(before, field, 51L) is SettingEditOutcome.Refused)
            loaded++
            assertTrue(editor.edit.apply(before, field, 2L) is SettingEditOutcome.ChangedSinceReview)
            loaded--
            build = "0.16.17"
            assertTrue(editor.edit.apply(before, field, 2L) is SettingEditOutcome.ChangedSinceReview)
            assertNull(RTorrentTransferEditor(remote, job.copy(directory = "/other")).read())
            assertTrue(seen.none { it.endsWith(".set") })
        }
        withServer(checked = 0L) { remote, _ -> assertNull(remote.transferLimits(job)) }
    }

    @Test fun oneSentChangeIsRecordedOnceAndNothingIsRecordedWhenNothingIsSent() {
        val rows = java.util.Collections.synchronizedList(ArrayList<String>())
        val previous = TransferActionLog.sink
        TransferActionLog.sink = object : TransferActionLog.Sink {
            override fun requested(environment: String, identity: String, kind: TransferActionKind,
                origin: TransferActionOrigin): Long { rows += "$identity $kind $origin"; return rows.size.toLong() }
            override fun settled(id: Long, result: TransferActionResult) { rows += "$result" }
        }
        try {
            withServer { remote, _ ->
                assertNotNull("this client can be named in the history", remote.actionEnvironment)
                val editor = RTorrentTransferEditor(remote, job)
                val before = requireNotNull(editor.read())
                assertTrue(editor.edit.apply(before, RTorrentTransferField.UP_MIN, 51L) is SettingEditOutcome.Refused)
                assertEquals(emptyList<String>(), rows.toList())
                assertTrue(editor.edit.apply(before, RTorrentTransferField.UP_MIN, 2L) is SettingEditOutcome.Verified)
                assertTrue(editor.edit.apply(before, RTorrentTransferField.UP_MIN, 3L) is SettingEditOutcome.ChangedSinceReview)
                assertEquals(listOf("$hash LIMIT PERSON", "VERIFIED"), rows.toList())
            }
        } finally { TransferActionLog.sink = previous }
    }

    @Test fun closedJobLimitsSurviveEditsButOpeningInvalidatesTheReview() {
        var open = 0L
        withServer(open = { open }, checkedFlag = { open }) { remote, seen ->
            val editor = RTorrentTransferEditor(remote, job)
            val before = requireNotNull(editor.read())
            assertEquals(false, before.open)
            val field = RTorrentTransferField.DOWN_MAX
            assertEquals(SettingEditOutcome.Verified(before.proposed(field, 23L)), editor.edit.apply(before, field, 23L))
            val changed = requireNotNull(editor.read())
            open = 1L
            assertTrue(editor.edit.apply(changed, field, 50L) is SettingEditOutcome.ChangedSinceReview)
            assertEquals(1, seen.count { it.endsWith(".set") })
        }
    }

    @Test fun globalThrottleCountersRequireTwoNonnegativeNativeIntegers() {
        withServer(traffic = listOf(1052758L, 1646L)) { remote, seen ->
            assertEquals(ClientTrafficTotals(1052758L, 1646L, ClientTrafficTotals.Scope.SESSION), remote.throttleCounters())
            assertEquals(listOf("system.multicall"), seen.toList())
        }
        for (bad in listOf(listOf(0L), listOf(-1L, 0L), listOf("123", 0L))) {
            withServer(traffic = bad) { remote, _ -> assertNull(remote.throttleCounters()) }
        }
    }

    private fun withServer(
        traffic: List<Any>? = null,
        checked: Long = 1L,
        state: Long = 0L, active: Long = state,
        afterBitmap: String = "A0",
        afterPlace: String = "/fixture",
        afterHash: String = hash,
        version: String = "0.9.8",
        open: () -> Long = { 1L },
        checkedFlag: () -> Long = { checked },
        loaded: () -> Long = { 1L },
        reported: () -> String = { version },
        test: suspend (RTorrentRemote, List<String>) -> Unit
    ): Unit = runBlocking {
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        val authenticated = java.util.Collections.synchronizedList(mutableListOf<String>())
        val limits = RTorrentTransferField.entries.associate { it.method to if (it.minimum) 0L else 50L }.toMutableMap()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/RPC2") { exchange ->
            assertEquals("No write preauthorization", "POST", exchange.requestMethod)
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            val method = Regex("<methodName>([^<]+)</methodName>").find(request)!!.groupValues[1]
            requested += method
            if (exchange.requestHeaders.getFirst("Authorization") == null) {
                exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"Fixture\"")
                exchange.sendResponseHeaders(401, -1)
                exchange.close()
                return@createContext
            }
            authenticated += method
            val value = when (method) {
                "system.client_version" -> xmlValue(reported())
                "d.bitfield" -> {
                    assertTrue(request.contains(hash))
                    xmlValue("A0")
                }
                "system.multicall" -> {
                    val getters = Regex("<name>methodName</name><value><string>([^<]+)</string></value>")
                        .findAll(request).map { it.groupValues[1] }.toList()
                    val after = getters.lastOrNull() == "d.bitfield"
                    if (traffic != null) {
                        assertEquals(listOf("throttle.global_down.total", "throttle.global_up.total"), getters)
                    } else if ("d.name" in getters) {
                        assertEquals(listOf("d.hash", "d.name", "d.directory", "d.size_bytes", "d.completed_bytes",
                            "d.state", "d.is_active", "d.is_open", "d.is_hash_checked", "d.hashing", "d.is_meta",
                            "d.complete", "d.hashing_failed", "d.load_date") + limits.keys, getters)
                    } else {
                        val expected = if ("d.load_date" in getters) fields + "d.load_date" else fields
                        assertEquals(if (after) expected + "d.bitfield" else expected, getters)
                    }
                    if (traffic == null) assertTrue(request.contains(hash))
                    val facts = listOf(if (after) afterHash else hash, state, active, 1L, checked, 0L, 0L,
                        if (after) afterPlace else "/fixture", 3L, 2L)
                    val mapRow = if ("d.load_date" in getters && "d.name" !in getters) facts + loaded() else facts
                    val values = traffic ?: if ("d.name" in getters) listOf(hash, "test", "/fixture", 90L, 60L,
                        0L, 0L, open(), checkedFlag(), 0L, 0L, 0L, 0L, loaded()) + limits.values
                    else if (after) mapRow + afterBitmap else mapRow
                    values.joinToString("", "<value><array><data>", "</data></array></value>") {
                        "<value><array><data>${xmlValue(it)}</data></array></value>"
                    }
                }
                else -> {
                    assertTrue(method.endsWith(".set") && method.removeSuffix(".set") in limits && request.contains(hash))
                    limits[method.removeSuffix(".set")] = request.substringAfter("<i8>").substringBefore("</i8>").toLong()
                    xmlValue(0L)
                }
            }
            val body = "<methodResponse><params><param>$value</param></params></methodResponse>".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:${server.address.port}/RPC2", "fixture", "test-secret"))
            test(remote, authenticated)
            assertEquals(authenticated.flatMap { listOf(if (it.endsWith(".set")) "system.client_version" else it, it) }, requested.toList())
        } finally {
            server.stop(0)
        }
    }

    private fun xmlValue(value: Any): String = when (value) {
        is Long -> "<value><i8>$value</i8></value>"
        else -> "<value><string>$value</string></value>"
    }
}
