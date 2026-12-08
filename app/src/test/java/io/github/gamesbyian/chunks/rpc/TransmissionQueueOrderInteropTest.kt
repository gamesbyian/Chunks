package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.net.URI
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Runs only against an explicitly named disposable empty loopback daemon. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransmissionQueueOrderInteropTest {
    @Test fun exactNativeMovesPreserveBystandersAndStoppedState() = runBlocking {
        val endpoint = System.getenv("CHUNKS_QUEUE_DISPOSABLE_URL").orEmpty()
        assumeTrue(endpoint.isNotBlank())
        require(URI(endpoint).host == "127.0.0.1")
        val client = TransmissionClient(RemoteCredentials(endpoint,
            System.getenv("CHUNKS_QUEUE_DISPOSABLE_USER").orEmpty(),
            System.getenv("CHUNKS_QUEUE_DISPOSABLE_PASS").orEmpty()))
        assertEquals("The disposable queue must start empty", 0, client.queueRoster().size)
        val hashes = (1..3).map { i ->
            val name = "chunks-queue-$i.bin"
            val bytes = ByteArray(32768) { (it * i).toByte() }
            val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
                name = name,
                entries = listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                trackerTiers = emptyList(), private = true, pieceLength = 16384
            ))
            val source = ClientAddSource.TorrentFile(torrent.torrent)
            client.add(ClientAddRequest(source, directory = null, startNow = false))
            source.infoHash
        }
        var reviewed = client.queueRoster()
        // The disposable 4.0.x daemon can briefly report a native hash check just after Add.
        repeat(20) {
            if (!reviewed.allStopped) {
                delay(100)
                reviewed = client.queueRoster()
            }
        }
        assertEquals("The complete stopped roster must contain three exact registrations", 3, reviewed.size)
        assertTrue("Every newly registered transfer settles to stopped before review", reviewed.allStopped)
        val selected = hashes.last()
        assertEquals("Registration preserved the expected ordering", 3, reviewed.position(selected))
        var written = 0
        val boundary = ClientOperationWriteBoundary { written++ }
        val forward = withContext(boundary) {
            client.moveInStoppedQueue(selected, reviewed, TransmissionQueueEdge.FRONT)
        }
        assertTrue("Front move reported ${forward.javaClass.simpleName}; writes=$written", forward is ClientOperationOutcome.Verified)
        val front = client.queueRoster()
        assertEquals(listOf(2, 3, 1), hashes.map(front::position))
        assertTrue(front.allStopped)
        val reverse = withContext(boundary) {
            client.moveInStoppedQueue(selected, front, TransmissionQueueEdge.BACK)
        }
        assertTrue("Back move reported ${reverse.javaClass.simpleName}; writes=$written", reverse is ClientOperationOutcome.Verified)
        assertEquals(reviewed, client.queueRoster())
        assertEquals(2, written)
        println("CHUNKS_TRANSMISSION_QUEUE: two reviewed moves with matching full readback and stopped bystanders")
    }
}
