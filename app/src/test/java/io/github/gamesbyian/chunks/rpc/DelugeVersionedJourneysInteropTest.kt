package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.net.URI
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The features Chunks opens only on reviewed Deluge versions, on whichever real daemon is configured. */
class DelugeVersionedJourneysInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_DELUGE_$name").orEmpty()

    @Test fun reviewedVersionOpensStoppedLimitsQueuePiecesAndFullQueueStart(): Unit = runBlocking {
        assumeTrue("A real Deluge is not configured", env("URL").isNotBlank())
        val credentials = RemoteCredentials(env("URL"), "", env("PASS"))
        var cookie: String? = null
        suspend fun raw(method: String, params: String): JSONObject {
            val reply = DelugeReadOnlyRpc.HttpWire.exchange(DelugeReadOnlyRpc.Request(URI(env("URL")),
                """{"method":"$method","params":$params,"id":1}""".toByteArray(), cookie))
            if (cookie == null) cookie = reply.header("Set-Cookie").first().substringBefore(';')
            return JSONObject(reply.body)
        }
        raw("auth.login", """["${env("PASS")}"]""")
        suspend fun eventually(check: suspend () -> Boolean) {
            repeat(60) { if (check()) return; delay(250) }
            assertTrue("The daemon did not settle", check())
        }
        val client = DelugeClient(credentials, DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single())
        val version = requireNotNull(client.session().version)
        assertTrue(version, version in delugeTransferSettingsVersions && version in delugeQueueOrderVersions &&
            version in DelugePieceStates.versions && version in delugeAdmissionVersions)
        val ops = ClientOperations(client, readbackAttempts = 40, readbackDelayMillis = 250)
        val random = SecureRandom()
        val keys = """["max_active_downloading","max_active_seeding","max_active_limit","dont_count_slow_torrents"]"""
        val config = raw("core.get_config_values", "[$keys]").getJSONObject("result")
        val hashes = (1..2).map { index ->
            val bytes = ByteArray(5 * 16 * 1024 + 77).also(random::nextBytes)
            val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("chunks-versioned-$index-" + System.nanoTime().toString(36),
                listOf(TorrentMetainfoBuilder.Entry(listOf("a.bin"), bytes.size.toLong()) { bytes.inputStream() }),
                trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
            assertTrue(ops.add(ClientAddRequest(ClientAddSource.TorrentFile(made.torrent), null, startNow = false))
                is ClientOperationOutcome.Verified)
            made.infoHashV1
        }
        try {
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                val (first, second) = hashes
                // Limits and piece order of a stopped transfer, each written once, read back and put back.
                for ((field, target) in listOf("download" to 64L * 1024, "upload" to 32L * 1024, "peers" to 17L,
                    "upload-slots" to 3L, "sequential" to 1L, "first-last" to 1L)) {
                    val before = client.transferLimits(first)
                    assertEquals(version, before.settingsVersion)
                    val old = when (field) {
                        "sequential" -> if (before.sequential == true) 1L else 0L
                        "first-last" -> if (before.firstLast == true) 1L else 0L
                        else -> before.values[field] ?: before.counts.getValue(field)
                    }
                    val set = client.changeTransferLimit(before, field, target)
                    assertTrue("$field $set", set is ClientOperationOutcome.Verified)
                    val back = client.changeTransferLimit(client.transferLimits(first), field, old)
                    assertTrue("$field back $back", back is ClientOperationOutcome.Verified)
                }
                // Piece states of a stopped transfer with nothing received.
                assertEquals(6, requireNotNull(client.readPieceMap(first, version)).pieceCount)
                // One native queue step, there and back.
                val roster = client.queueRoster()
                assertNotNull(roster.position(second))
                assertTrue(client.moveInStoppedQueue(second, roster, QueueOrderMove.EARLIER) is ClientOperationOutcome.Verified)
                assertEquals(requireNotNull(roster.position(second)) - 1, client.queueRoster().position(second))
                assertTrue(client.moveInStoppedQueue(second, client.queueRoster(), QueueOrderMove.LATER) is ClientOperationOutcome.Verified)

                // A full queue: the second transfer can wait, then take the place of the first.
                raw("core.set_config", """[{"max_active_downloading":1,"max_active_seeding":1,"max_active_limit":1,"dont_count_slow_torrents":false}]""")
                raw("core.resume_torrent", """["$first"]""")
                eventually { raw("core.get_torrent_status", """["$first",["state"]]""").getJSONObject("result").getString("state") == "Downloading" }
                val waiting = requireNotNull(client.reviewAdmission(second))
                assertTrue(waiting.canWait && !waiting.canForce)
                assertEquals(version != DELUGE_REVIEWED_QUEUE_VERSION, waiting.stopOnly)
                val room = RemoteAdmission.Mode.MAKE_ROOM
                val stopped = client.applyAdmissionStep(waiting, room, setOf(first), emptySet())
                assertTrue("$stopped", stopped is ClientOperationOutcome.Verified)
                val started = client.applyAdmissionStep(waiting, room, setOf(first), setOf(first))
                assertTrue("$started", started is ClientOperationOutcome.Verified)
                eventually { raw("core.get_torrent_status", """["$second",["state"]]""").getJSONObject("result").getString("state") == "Downloading" }
            }
            println("CHUNKS_DELUGE_VERSIONED: DELUGE version=$version stopped_limits=6 pieces=read queue=moved_and_restored full_queue_start=made_room")
        } finally {
            raw("core.set_config", "[$config]")
            hashes.forEach { ops.remove(it, deleteData = false) }
        }
    }
}
