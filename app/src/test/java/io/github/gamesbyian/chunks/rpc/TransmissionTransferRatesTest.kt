package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TransmissionTransferRatesTest {
    @Test fun onlyReviewedFieldChangesWithNoReplayOrSilentReenable() = runBlocking {
        val hash = "b".repeat(40)
        var version = "4.1.5 (004527f8d1)"
        val writes = mutableListOf<JSONObject>()
        val row = JSONObject("""{"hashString":"$hash","magnetLink":"magnet:?xt=urn:btih:$hash","totalSize":1,
            "peer-limit":50,"status":0,"id":5,"downloadDir":"/data","addedDate":50,"downloadLimit":100,"uploadLimit":100,
            "downloadLimited":false,"uploadLimited":false,"honorsSessionLimits":true}""")
        val client = TransmissionClient(RemoteCredentials("http://127.0.0.1:19091/transmission/rpc", "user", "fixture"),
            TransmissionReadOnlyRpc.Wire { request ->
                if (request.csrfSession == null) return@Wire TransmissionReadOnlyRpc.Response(409,
                    mapOf("X-Transmission-Session-Id" to listOf("fixture-token")), "")
                val body = JSONObject(request.body.decodeToString())
                val args = body.getJSONObject("arguments")
                val result = when (body.getString("method")) {
                    "session-get" -> """{"version":"$version","units":{"speed-bytes":1000}}"""
                    "torrent-get" -> """{"torrents":[$row]}"""
                    "torrent-set" -> {
                        assertEquals("""["$hash"]""", args.remove("ids").toString())
                        writes.add(args)
                        for (key in args.keys()) row.put(key, args.get(key))
                        "{}"
                    }
                    else -> error("Unexpected call")
                }
                TransmissionReadOnlyRpc.Response(200, emptyMap(), """{"result":"success","arguments":$result}""")
            })
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
            suspend fun change(field: String, rate: Long) =
                client.changeTransferLimit(client.transferLimits(hash), field, rate)
            val stale = client.transferLimits(hash)
            row.put("id", 6)
            assertTrue(client.changeTransferLimit(stale, "upload", 24000) is ClientOperationOutcome.Refused)
            assertTrue(change("upload", 24576) is ClientOperationOutcome.Refused)
            assertTrue(change("upload", 24000) is ClientOperationOutcome.Verified)
            assertTrue(change("stored-upload", 100000) is ClientOperationOutcome.Refused)
            assertTrue(change("upload", 0) is ClientOperationOutcome.Verified)
            assertTrue(change("stored-upload", 100000) is ClientOperationOutcome.Verified)
            assertEquals(listOf(2, 1, 1), writes.map { it.length() })
            assertEquals(24, writes[0].getInt("uploadLimit"))
            assertFalse(writes[1].getBoolean("uploadLimited"))
            assertEquals(100, writes[2].getInt("uploadLimit"))
            assertFalse(row.getBoolean("uploadLimited"))
            val old = client.transferLimits(hash)
            assertTrue(change("peers", -1) is ClientOperationOutcome.Refused)
            assertTrue(change("peers", 0) is ClientOperationOutcome.Refused)
            assertTrue(change("upload-slots", 17) is ClientOperationOutcome.Refused)
            assertTrue(change("peers", 17) is ClientOperationOutcome.Verified)
            assertTrue(client.changeTransferLimit(old, "download", 24000) is ClientOperationOutcome.Refused)
            assertEquals(4, writes.size)
            assertEquals("""{"peer-limit":17}""", writes.last().toString())
            row.put("peer-limit", "17")
            assertTrue(change("peers", 50) is ClientOperationOutcome.Refused)
            assertTrue(change("sequential", 1) is ClientOperationOutcome.Refused)
            row.put("totalSize", 32768).put("pieceCount", 2).put("leftUntilDone", 32768)
                .put("sequential_download_from_piece", 0).put("sequential_download", false)
            val start = client.transferLimits(hash)
            row.put("sequential_download_from_piece", 1)
            assertTrue(client.changeTransferLimit(start, "sequential", 1) is ClientOperationOutcome.Refused)
            assertTrue(change("sequential", 1) is ClientOperationOutcome.Refused)
            row.put("sequential_download_from_piece", 0)
            assertTrue(change("sequential", 1) is ClientOperationOutcome.Verified)
            assertEquals("""{"sequential_download":true}""", writes.last().toString())
            assertTrue(change("sequential", 0) is ClientOperationOutcome.Verified)
            row.put("leftUntilDone", 0)
            assertTrue(change("sequential", 1) is ClientOperationOutcome.Refused)
            assertTrue(change("bandwidth-priority", 1) is ClientOperationOutcome.Refused)
            row.put("bandwidthPriority", "0")
            assertTrue(change("bandwidth-priority", -1) is ClientOperationOutcome.Refused)
            row.put("bandwidthPriority", 0)
            assertTrue(change("bandwidth-priority", 2) is ClientOperationOutcome.Refused)
            assertTrue(change("session-limits", -1) is ClientOperationOutcome.Refused)
            assertTrue(change("session-limits", 1) is ClientOperationOutcome.Refused)
            val review = client.transferLimits(hash)
            assertTrue(change("bandwidth-priority", -1) is ClientOperationOutcome.Verified)
            assertEquals("""{"bandwidthPriority":-1}""", writes.last().toString())
            assertTrue(client.changeTransferLimit(review, "session-limits", 0) is ClientOperationOutcome.Refused)
            val latest = client.transferLimits(hash)
            assertTrue(client.changeTransferLimit(latest, "session-limits", 0) is ClientOperationOutcome.Verified)
            assertEquals("""{"honorsSessionLimits":false}""", writes.last().toString())
            assertTrue(change("session-limits", 1) is ClientOperationOutcome.Verified)
            assertTrue(client.changeTransferLimit(latest, "session-limits", 0) is ClientOperationOutcome.Refused)
            assertTrue(change("bandwidth-priority", 1) is ClientOperationOutcome.Verified)
            assertTrue(change("bandwidth-priority", 0) is ClientOperationOutcome.Verified)
            assertEquals(11, writes.size)

            row.put("peer-limit", 50).put("leftUntilDone", 32768)
            version = "4.1.0-beta.2 (ac5c9e082d)"
            assertTrue(change("sequential", 1) is ClientOperationOutcome.Refused)
            row.remove("sequential_download_from_piece")
            assertTrue(change("peers", 17) is ClientOperationOutcome.Verified)
            assertTrue(change("upload", 24000) is ClientOperationOutcome.Verified)
            assertTrue(change("upload", 0) is ClientOperationOutcome.Verified)
            assertTrue(change("stored-upload", 100000) is ClientOperationOutcome.Verified)
            assertTrue(change("bandwidth-priority", -1) is ClientOperationOutcome.Verified)
            assertTrue(change("session-limits", 0) is ClientOperationOutcome.Verified)
            val beta = client.transferLimits(hash)
            version = "4.1.5 (004527f8d1)"
            assertTrue(client.changeTransferLimit(beta, "peers", 50) is ClientOperationOutcome.Refused)
            version = "4.1.0-beta.2 (unknown)"
            assertTrue(runCatching { client.transferLimits(hash) }.isFailure)
            assertEquals(17, writes.size)

            version = "4.0.5 (a6fe2a64aa)"
            row.remove("sequential_download")
            assertTrue(change("peers", 50) is ClientOperationOutcome.Verified)
            assertTrue(change("session-limits", 1) is ClientOperationOutcome.Verified)
            assertTrue(change("bandwidth-priority", 0) is ClientOperationOutcome.Verified)
            assertTrue(change("download", 24000) is ClientOperationOutcome.Verified)
            assertTrue(change("sequential", 1) is ClientOperationOutcome.Refused)
            val prior = client.transferLimits(hash)
            version = "4.1.1 (56442e2929)"
            assertTrue(client.changeTransferLimit(prior, "download", 0) is ClientOperationOutcome.Refused)
            assertTrue(change("download", 0) is ClientOperationOutcome.Verified)
            row.put("sequential_download", false)
            assertTrue(change("sequential", 1) is ClientOperationOutcome.Refused)
            row.put("sequential_download_from_piece", 0)
            assertTrue(change("sequential", 1) is ClientOperationOutcome.Verified)
            val current = client.transferLimits(hash)
            version = "4.1.5 (004527f8d1)"
            assertTrue(client.changeTransferLimit(current, "sequential", 0) is ClientOperationOutcome.Refused)
            assertEquals(23, writes.size)

            // A running transfer takes the same limits; its piece order is left alone.
            val halted = client.transferLimits(hash)
            row.put("status", 4)
            assertTrue(client.changeTransferLimit(halted, "download", 24000) is ClientOperationOutcome.Refused)
            assertTrue(change("sequential", 0) is ClientOperationOutcome.Refused)
            val running = client.transferLimits(hash)
            assertTrue(running.running && running.sequential == null)
            row.put("status", 6)
            assertTrue(client.changeTransferLimit(running, "download", 24000) is ClientOperationOutcome.Verified)
            row.put("status", 7)
            assertTrue(runCatching { client.transferLimits(hash) }.isFailure)
            assertEquals(24, writes.size)
        }
    }
}
