package io.github.gamesbyian.chunks.rpc

import java.net.URI
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DelugeQueueAppTransportInteropTest {
    @Test fun exactAppTransportMovesAndRestoresThePinnedDelugeStoppedRoster() = runBlocking {
        val endpoint = System.getenv("CHUNKS_DELUGE_QUEUE_URL").orEmpty()
        assumeTrue(endpoint.isNotBlank())
        val url = URI(endpoint)
        require(url.scheme == "http" && url.host == "127.0.0.1" && url.port == 19112 && url.path == "/json")
        val hashes = requireNotNull(System.getenv("CHUNKS_DELUGE_QUEUE_HASHES")).split(',')
        assertEquals(3, hashes.distinct().size)
        val client = DelugeClient(RemoteCredentials(endpoint, "",
            requireNotNull(System.getenv("CHUNKS_DELUGE_QUEUE_PASSWORD"))),
            requireNotNull(System.getenv("CHUNKS_DELUGE_QUEUE_DAEMON")))
        val before = client.queueRoster()
        assertTrue(before.allStopped)
        assertEquals(listOf(1, 2, 3), hashes.map(before::position))
        var writes = 0
        val reviewed = ClientOperationWriteBoundary { writes++ }
        suspend fun move(direction: QueueOrderMove, positions: List<Int>) {
            val observed = client.queueRoster()
            val outcome = withContext(reviewed) { client.moveInStoppedQueue(hashes.last(), observed, direction) }
            assertTrue("Expected a verified exact native move: " + outcome.javaClass.simpleName,
                outcome is ClientOperationOutcome.Verified)
            val after = client.queueRoster()
            assertTrue(after.allStopped)
            assertEquals(positions, hashes.map(after::position))
        }
        move(QueueOrderMove.FRONT, listOf(2, 3, 1))
        move(QueueOrderMove.BACK, listOf(1, 2, 3))
        move(QueueOrderMove.EARLIER, listOf(1, 3, 2))
        move(QueueOrderMove.LATER, listOf(1, 2, 3))
        assertEquals(4, writes)
        assertEquals(before, client.queueRoster())
        println("CHUNKS_DELUGE_APP_QUEUE: exact v1 authentication and four verified moves")
    }
}
