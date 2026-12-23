package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * F04.11 against REAL daemons (tools/interop/start_local_clients.sh). With no working tracker, the only way a leecher is found
 * is the exact address Chunks hands over. rTorrent then drops one of two and keeps the other. Skipped when not configured.
 */
class RemotePeerAddInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun env(kind: String, name: String) = System.getenv("CHUNKS_INTEROP_${kind}_$name").orEmpty()

    private fun leecher(address: String, torrent: ByteArray): Int {
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "$address:0",
            allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true)).also { it.start(); engines += it }
        engine.setRateLimits(LocalRateLimits(downloadBytesPerSecond = 16 * 1024))
        val row = (engine.addStopped(torrent, temp.newFolder("leech-$address")) as LocalAddResult.AddedStopped).status
        engine.resume(row.infoHash)
        return engine.listenPort()
    }

    private fun fixture(private: Boolean): Pair<ByteArray, ByteArray> {
        val bytes = ByteArray(4 * 1024 * 1024).also(SecureRandom()::nextBytes)
        val name = "chunks-peer-" + java.lang.Long.toString(System.nanoTime(), 36)
        val built = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf("a.bin"), bytes.size.toLong()) { bytes.inputStream() }),
            // Nothing listens there; rTorrent only loads a private torrent that names a tracker.
            trackerTiers = listOf(listOf("http://127.0.0.1:9/announce")), pieceLength = 16 * 1024, private = private))
        return built.torrent to bytes
    }

    @Test fun qbittorrent() = journey("QBITTORRENT") { QBittorrentClient(it) }
    @Test fun deluge() = journey("DELUGE") { DelugeClient(it, DelugeReadOnlyRpc(it, "unselected").registeredDaemonIds().single()) }
    @Test fun rtorrent() = journey("RTORRENT") { RTorrentClientAdapter(RTorrentRemote(it)) }

    private fun journey(kind: String, connect: suspend (RemoteCredentials) -> TorrentClient): Unit = runBlocking {
        val dir = env(kind, "PAYLOAD_DIR")
        assumeTrue("Real $kind not configured", env(kind, "URL").isNotBlank() && dir.isNotBlank())
        val client = connect(RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS")))
        val ops = ClientOperations(client, 60, 500)
        val jobs = ArrayList<String>()
        suspend fun seed(private: Boolean): Pair<String, ByteArray> {
            val (torrent, bytes) = fixture(private)
            val source = ClientAddSource.TorrentFile(torrent)
            val name = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(torrent).name
            File(dir, name).apply { mkdirs() }.let { File(it, "a.bin").writeBytes(bytes) }
            jobs += source.infoHash
            val added = ops.add(ClientAddRequest(source, File(dir).canonicalPath, startNow = true))
            assertTrue("$added", added is ClientOperationOutcome.Verified || added is ClientOperationOutcome.Pending)
            for (i in 0 until 120) {
                val row = client.torrent(source.infoHash)
                if (row?.runState == ClientRunState.SEEDING && row.completedBytes == bytes.size.toLong()) break
                if (i % 20 == 10) runCatching { ops.recheck(source.infoHash); ops.setStarted(source.infoHash, true) }
                delay(250)
            }
            return source.infoHash to torrent
        }
        try {
            val (hidden, _) = seed(private = true)
            assertTrue(RemotePeerBans.add(client, hidden, "127.0.0.2", 9, 1) is RemotePeerBans.Result.Refused)
            val (hash, torrent) = seed(private = false)
            val first = leecher("127.0.0.2", torrent)
            val second = leecher("127.0.0.3", torrent)
            assertEquals(emptyList<Any>(), client.connectedPeers(hash))
            assertTrue("nobody listens there",
                RemotePeerBans.add(client, hash, "127.0.0.4", 9, 200) is RemotePeerBans.Result.NotConfirmed)
            assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.add(client, hash, "127.0.0.2", first))
            assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.add(client, hash, "127.0.0.3", second))
            if (client.supportsPeerDrop) {
                assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.drop(client, hash, "127.0.0.2", first))
                assertTrue("rTorrent keeps it out of this transfer",
                    RemotePeerBans.add(client, hash, "127.0.0.2", first, 1_000) is RemotePeerBans.Result.NotConfirmed)
                assertTrue("the other peer stays", client.connectedPeers(hash)!!.any { it.address == "127.0.0.3" })
            }
            println("CHUNKS_PEER_ADD: $kind added_exact=2 private_refused=true dropped_exact=${client.supportsPeerDrop}")
        } finally { jobs.forEach { runCatching { ops.remove(it, deleteData = false) } } }
    }
}
