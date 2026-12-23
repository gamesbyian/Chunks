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
        // A stopped Add may briefly report native hash checking before settling.
        repeat(20) {
            if (!reviewed.allStopped) {
                delay(100)
                reviewed = client.queueRoster()
            }
        }
        assertEquals(3, reviewed.size)
        assertTrue(reviewed.allStopped)
        val selected = hashes.last()
        assertEquals(3, reviewed.position(selected))
        var written = 0
        val boundary = ClientOperationWriteBoundary { written++ }
        assertTrue(withContext(boundary) {
            client.moveInStoppedQueue(selected, reviewed, QueueOrderMove.FRONT)
        } is ClientOperationOutcome.Verified)
        val front = client.queueRoster()
        assertEquals(listOf(2, 3, 1), hashes.map(front::position))
        assertTrue(front.allStopped)
        assertTrue(withContext(boundary) {
            client.moveInStoppedQueue(selected, front, QueueOrderMove.BACK)
        } is ClientOperationOutcome.Verified)
        assertEquals(reviewed, client.queueRoster())
        assertTrue(withContext(boundary) {
            client.moveInStoppedQueue(selected, reviewed, QueueOrderMove.EARLIER)
        } is ClientOperationOutcome.Verified)
        val earlier = client.queueRoster()
        assertEquals(listOf(1, 3, 2), hashes.map(earlier::position))
        assertTrue(earlier.allStopped)
        assertTrue(withContext(boundary) {
            client.moveInStoppedQueue(selected, earlier, QueueOrderMove.LATER)
        } is ClientOperationOutcome.Verified)
        assertEquals(reviewed, client.queueRoster())
        assertEquals(4, written)
        val environment = io.github.gamesbyian.chunks.model.EnvironmentId("c".repeat(64))
        val rows = hashes.drop(1).map { hash ->
            io.github.gamesbyian.chunks.model.UnifiedTransferObservation(
                io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(environment, hash), hash, hash,
                null, null, false, null, null, null)
        }
        val plan = io.github.gamesbyian.chunks.planBatchQueue(environment, "Transmission",
            io.github.gamesbyian.chunks.StoppedBatchQueue(client, environment.value, client.queueRoster()), rows,
            io.github.gamesbyian.chunks.BatchQueueEdge.FRONT) { true }
        val lines = io.github.gamesbyian.chunks.runBatchQueues(listOf(plan),
            io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner()) { true }
        assertEquals("$lines", listOf(3, 1, 2), client.queueRoster().let { now -> hashes.map(now::position) })
        println("CHUNKS_TRANSMISSION_QUEUE: four exact reviewed moves, complete stopped roster and bystanders verified")
    }
}
