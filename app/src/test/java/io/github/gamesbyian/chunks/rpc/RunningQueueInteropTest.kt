package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Reorders running downloads on REAL daemons (tools/interop/start_local_clients.sh). Skipped when not configured. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RunningQueueInteropTest {
    private fun env(kind: String, name: String) = System.getenv("CHUNKS_INTEROP_${kind}_$name").orEmpty()

    @Test fun transmission() = journey("TRANSMISSION") { TransmissionClient(it) }
    @Test fun qbittorrent() = journey("QBITTORRENT") { QBittorrentClient(it) }
    @Test fun deluge() = journey("DELUGE") {
        DelugeClient(it, DelugeReadOnlyRpc(it, "unselected").registeredDaemonIds().single())
    }

    private fun journey(kind: String, connect: suspend (RemoteCredentials) -> TorrentClient): Unit = runBlocking {
        assumeTrue("Real $kind not configured", env(kind, "URL").isNotBlank())
        val client = connect(RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS")))
        val queue = client as ReviewedQueueClient
        val hashes = ArrayList<String>()
        try {
            repeat(3) { index ->
                val name = "chunks-running-" + java.lang.Long.toString(System.nanoTime(), 36)
                val bytes = ByteArray(64 * 1024).also(SecureRandom()::nextBytes)
                val source = ClientAddSource.TorrentFile(TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                    listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                    trackerTiers = emptyList(), pieceLength = 16 * 1024, private = true)).torrent)
                // The second job stays stopped between two running ones.
                client.add(ClientAddRequest(source, null, startNow = index != 1))
                hashes += source.infoHash
            }
            suspend fun settled(): ReviewedQueueRoster {
                repeat(40) {
                    val seen = client.torrents().filter { it.hash in hashes }.associate { it.hash to it.runState }
                    val roster = runCatching { queue.queueRoster() }.getOrNull()
                    if (roster != null && seen[hashes[1]] == ClientRunState.STOPPED && roster.notStopped >= 2 &&
                        hashes.all { roster.position(it) != null }) return roster
                    delay(250)
                }
                return queue.queueRoster()
            }
            var written = 0
            suspend fun move(from: ReviewedQueueRoster, to: QueueOrderMove) =
                withContext(ClientOperationWriteBoundary { written++ }) { queue.moveInStoppedQueue(hashes[2], from, to) }
            val before = settled()
            assertFalse(before.allStopped)
            val front = move(before, QueueOrderMove.FRONT)
            assertTrue("$kind front: $front", front is ClientOperationOutcome.Verified)
            val moved = queue.queueRoster()
            assertEquals(1, moved.position(hashes[2]))
            assertTrue(move(before, QueueOrderMove.BACK) is ClientOperationOutcome.Refused)
            val back = move(moved, QueueOrderMove.BACK)
            assertTrue("$kind back: $back", back is ClientOperationOutcome.Verified)
            assertEquals(2, written)
            assertEquals(before, queue.queueRoster())
            assertEquals(ClientRunState.STOPPED, client.torrents().single { it.hash == hashes[1] }.runState)
            println("CHUNKS_RUNNING_QUEUE: $kind moved a running download to the front and back; the stopped job stayed stopped")
        } finally {
            hashes.forEach { runCatching { client.remove(it, deleteData = true) } }
        }
    }
}
