package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** O035 on a real rTorrent: a transfer whose file check cannot finish is listed as an error, and a healthy one is not. */
class RTorrentFailedCheckInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_RTORRENT_$name").orEmpty()

    @Test fun aFileCheckThatCannotFinishIsListedAsAnErrorOnlyWhileStarted(): Unit = runBlocking {
        assumeTrue("Real rTorrent not configured", env("URL").isNotBlank())
        val remote = RTorrentRemote(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val client = RTorrentClientAdapter(remote)
        val hashes = ArrayList<String>()
        suspend fun row(hash: String) = remote.listCompleteSessionTransfers(withMetadata = true).singleOrNull { it.hash.equals(hash, true) }
        suspend fun until(hash: String, wanted: (RemoteTransfer?) -> Boolean): RemoteTransfer {
            for (i in 0 until 40) { if (wanted(row(hash))) break; delay(250) }
            return requireNotNull(row(hash)).also { assertTrue("$it", wanted(it)) }
        }
        suspend fun add(directory: String?): String {
            val name = "check-" + java.lang.Long.toString(System.nanoTime(), 36)
            val data = ByteArray(40_000).also(SecureRandom()::nextBytes)
            val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), data.size.toLong()) { data.inputStream() }),
                trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16384, private = false))
            hashes += made.infoHashV1
            client.add(ClientAddRequest(ClientAddSource.TorrentFile(made.torrent), directory = directory, startNow = false))
            until(made.infoHashV1) { it != null }
            return made.infoHashV1
        }
        try {
            // A folder below a device file can never be opened or created.
            val broken = add("/dev/null/chunks")
            val healthy = add(null)
            assertFalse(row(broken)!!.halted)
            runCatching { client.setStarted(broken, true) }
            client.setStarted(healthy, true)
            val failed = until(broken) { it?.halted == true }
            assertEquals(ClientRunState.ERROR, client.torrentOf(failed).runState)
            assertTrue(UnifiedTransferObservations.fromRTorrent(EnvironmentId("live"), failed).hasError)
            val fine = until(healthy) { it?.started == true }
            assertEquals(ClientRunState.DOWNLOADING, client.torrentOf(fine).runState)
            client.setStarted(broken, false)
            val stopped = until(broken) { it?.started == false }
            assertEquals(ClientRunState.STOPPED, client.torrentOf(stopped).runState)
            println("CHUNKS_RTORRENT_FAILED_CHECK: started=error stopped=not_an_error bystander=downloading")
        } finally {
            hashes.forEach { runCatching { client.remove(it, deleteData = false) } }
        }
    }
}
