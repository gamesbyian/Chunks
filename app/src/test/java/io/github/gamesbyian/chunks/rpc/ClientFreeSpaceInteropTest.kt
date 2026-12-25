package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.io.File
import java.security.SecureRandom
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** O082: each real client reports the free space of the disk one transfer saves to, as this machine sees the same disk. */
class ClientFreeSpaceInteropTest {
    private fun env(kind: RemoteBackendKind, name: String) = System.getenv("CHUNKS_INTEROP_${kind.name}_$name").orEmpty()

    @Test fun transmission() = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent() = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge() = journey(RemoteBackendKind.DELUGE)
    @Test fun rtorrent() = journey(RemoteBackendKind.RTORRENT)

    private fun journey(kind: RemoteBackendKind): Unit = runBlocking {
        val folder = env(kind, "PAYLOAD_DIR")
        assumeTrue("Real ${kind.name} client not configured", env(kind, "URL").isNotBlank() && folder.isNotBlank())
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val client = if (kind == RemoteBackendKind.RTORRENT) RTorrentClientAdapter(RTorrentRemote(credentials))
            else RemoteTorrentClients.create(kind, credentials, if (kind == RemoteBackendKind.DELUGE) env(kind, "DAEMON_ID").ifBlank {
                DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() } else null)
        val name = "chunks-space-" + System.nanoTime().toString(36)
        val bytes = ByteArray(40_000).also(SecureRandom()::nextBytes)
        val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        val hash = made.infoHashV1
        try {
            client.add(ClientAddRequest(ClientAddSource.TorrentFile(made.torrent), folder, startNow = kind == RemoteBackendKind.RTORRENT))
            for (i in 0 until 40) { if (client.torrentIfSettled(hash) != null) break; delay(250) }
            if (kind == RemoteBackendKind.RTORRENT) for (i in 0 until 40) { if (client.freeSpaceFor(hash) != null) break; delay(250) }
            val space = client.freeSpaceFor(hash)
            assertNotNull("$kind reports the disk of ${client.torrent(hash)?.downloadDirectory}", space)
            val seen = File(folder)
            // Root's reserve and other writers move this a little; the units and the disk must be right.
            assertTrue("$kind $space ${seen.usableSpace} ${seen.freeSpace}",
                minOf(abs(space!! - seen.usableSpace), abs(space - seen.freeSpace)) < maxOf(seen.usableSpace / 10, 512L shl 20))
            if (kind == RemoteBackendKind.RTORRENT) {
                client.setStarted(hash, false)
                for (i in 0 until 40) { if (client.freeSpaceFor(hash) == null) break; delay(250) }
                assertNull("a closed transfer's 0 is not a full disk", client.freeSpaceFor(hash))
            }
            println("CHUNKS_FREE_SPACE: $kind disk=same_as_this_machine")
        } finally {
            runCatching { client.remove(hash, deleteData = false) }
        }
    }
}
