package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import java.io.File
import java.security.SecureRandom
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** O096: what each real client's own list says about one transfer it downloads from another real client. */
class ClientListFactsInteropTest {
    private fun env(kind: RemoteBackendKind, name: String) = System.getenv("CHUNKS_INTEROP_${kind.name}_$name").orEmpty()

    @Test fun transmission() = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent() = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge() = journey(RemoteBackendKind.DELUGE)
    @Test fun rtorrent() = journey(RemoteBackendKind.RTORRENT)

    private class Server(val client: TorrentClient, val list: suspend () -> List<UnifiedTransferObservation>)

    private suspend fun server(kind: RemoteBackendKind): Server {
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        if (kind == RemoteBackendKind.RTORRENT) {
            val remote = RTorrentRemote(credentials)
            return Server(RTorrentClientAdapter(remote)) {
                remote.listTransfersWithMetadata().map { UnifiedTransferObservations.fromRTorrent(EnvironmentId("rtorrent:test"), it) }
            }
        }
        val daemon = if (kind == RemoteBackendKind.DELUGE) env(kind, "DAEMON_ID").ifBlank {
            DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() } else null
        return Server(RemoteTorrentClients.create(kind, credentials, daemon)) {
            RemoteProtocolReadOnlyClient().inspect(RemoteProtocolReadOnlyClient.Configuration(kind, credentials, daemon)).snapshot.transfers
        }
    }

    private fun journey(kind: RemoteBackendKind): Unit = runBlocking {
        val tracker = System.getenv("CHUNKS_INTEROP_TRACKER").orEmpty()
        val seeder = if (kind == RemoteBackendKind.QBITTORRENT) RemoteBackendKind.TRANSMISSION else RemoteBackendKind.QBITTORRENT
        assumeTrue("Real clients not configured", tracker.isNotBlank() &&
            listOf(kind, seeder).all { env(it, "URL").isNotBlank() && env(it, "PAYLOAD_DIR").isNotBlank() })
        val (source, target) = server(seeder) to server(kind)
        val name = "chunks-facts-" + System.nanoTime().toString(36)
        val bytes = ByteArray(400_000).also(SecureRandom()::nextBytes)
        val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = listOf(listOf(tracker)), pieceLength = 16 * 1024))
        val payload = File(env(seeder, "PAYLOAD_DIR"), name).apply { writeBytes(bytes); setReadable(true, false) }
        suspend fun row() = target.list().singleOrNull { it.displayName == name }
        try {
            val torrent = ClientAddSource.TorrentFile(made.torrent)
            target.client.add(ClientAddRequest(torrent, env(kind, "PAYLOAD_DIR"), startNow = false))
            for (i in 0 until 40) { if (row() != null) break; delay(250) }
            val before = requireNotNull(row())
            assertNull("$kind nothing is finished yet", before.finishedAtEpochMillis)
            assertEquals("$kind a stopped transfer has no peers", 0, before.peers)
            assertEquals("$kind everything is still to download", bytes.size.toLong(), before.remainingWantedBytes)
            assertTrue("$kind the add time is this minute",
                abs(System.currentTimeMillis() - requireNotNull(before.addedAtEpochMillis)) < 120_000)

            source.client.add(ClientAddRequest(torrent, env(seeder, "PAYLOAD_DIR"), startNow = true))
            for (i in 0 until 60) { if (source.list().any { it.displayName == name && it.progressPpm == 1_000_000 }) break; delay(250) }
            delay(1_000) // the seeder's first announce
            target.client.setStarted(made.infoHashV1, true)
            for (i in 0 until 360) {
                if (row()?.finishedAtEpochMillis != null) break
                // Transmission skips loopback peers from a tracker, so the seeder connects to it.
                if (kind == RemoteBackendKind.TRANSMISSION && i % 20 == 0)
                    source.client.addPeer(made.infoHashV1, "127.0.0.1", env(kind, "PEER_PORT").toInt())
                delay(250)
            }
            val finished = row()?.finishedAtEpochMillis
            assertNotNull("$kind ${row()?.progressPpm}", finished)
            assertTrue("$kind the time is this minute", abs(System.currentTimeMillis() - finished!!) < 120_000)
            assertEquals("$kind nothing is left", 0L, row()?.remainingWantedBytes)
            val done = requireNotNull(row())
            // rTorrent has no such time and no queue. Deluge gives a place only while its queue manages the transfer.
            if (kind != RemoteBackendKind.RTORRENT) assertTrue("$kind moved data just now",
                abs(System.currentTimeMillis() - requireNotNull(done.lastActiveAtEpochMillis)) < 180_000)
            if (kind == RemoteBackendKind.TRANSMISSION) assertTrue("${done.clientQueuePlace}", requireNotNull(done.clientQueuePlace) >= 1)
            assertNotNull("$kind says how much it sent", done.uploadedBytes)
            var sent: Long? = null
            for (i in 0 until 60) {
                sent = source.list().single { it.displayName == name }.uploadedBytes
                if ((sent ?: 0) >= bytes.size) break
                delay(250)
            }
            assertTrue("$seeder sent the whole file: $sent", requireNotNull(sent) >= bytes.size)
            println("CHUNKS_LIST_FACTS: $kind stopped=no_peers added=dated finished=dated_after_download sent=counted active=${if (done.lastActiveAtEpochMillis == null) "not_reported" else "dated"}")
        } finally {
            runCatching { target.client.remove(made.infoHashV1, deleteData = true) }
            runCatching { source.client.remove(made.infoHashV1, deleteData = false) }
            payload.delete()
        }
    }
}
