package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalUploadOnlyOutcome
import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientPeerCopy
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemotePeerSource
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.torrentIfSettled
import java.io.File
import java.net.InetAddress
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O181 against REAL daemons (tools/interop/start_local_clients.sh). Local holds none of the torrent, takes every piece
 * through its native merge writer from bytes another source supplied, and an empty job on the server completes from it.
 */
class LocalToClientFillInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private fun env(kind: String, name: String) = System.getenv("CHUNKS_INTEROP_${kind}_$name").orEmpty()

    @Test fun transmission() = journey("TRANSMISSION") { TransmissionClient(it) }
    @Test fun qbittorrent() = journey("QBITTORRENT") { QBittorrentClient(it) }
    @Test fun deluge() = journey("DELUGE") {
        DelugeClient(it, env("DELUGE", "DAEMON_ID").ifBlank { DelugeReadOnlyRpc(it, "unselected").registeredDaemonIds().single() }) }
    @Test fun rtorrent() {
        var remote: RTorrentRemote? = null
        journey("RTORRENT", { _, hash -> remote!!.peerSource(hash) }) { RTorrentClientAdapter(RTorrentRemote(it).also { r -> remote = r }) }
    }

    private fun journey(
        kind: String,
        source: suspend (TorrentClient, String) -> RemotePeerSource = { c, hash -> ClientPeerCopy.source(c, hash, kind, "127.0.0.1") },
        connect: suspend (RemoteCredentials) -> TorrentClient
    ): Unit = runBlocking {
        val dir = env(kind, "PAYLOAD_DIR")
        assumeTrue("Real $kind not configured", env(kind, "URL").isNotBlank() && dir.isNotBlank())
        DesktopLibtorrent.ensureLoaded()
        val client = connect(RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS")))
        val ops = ClientOperations(client, 60, 500)
        val donated = ByteArray(8 * 32768 + 77).also(SecureRandom()::nextBytes)
        val root = temp.newFolder()
        val file = File(root, "fill-" + java.lang.Long.toString(System.nanoTime(), 36) + ".bin").apply { writeBytes(donated) }
        val meta = TorrentBuilder().path(file).pieceSize(32768).flags(TorrentBuilder.V1_ONLY)
            .addTracker("http://127.0.0.1:9/announce").generate().entry().bencode()
        file.writeBytes(ByteArray(donated.size))
        val hash = ClientAddSource.TorrentFile(meta).infoHash
        val place = File(dir, "fill-" + hash.take(8)).apply { mkdirs() }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
            stateDirectory = temp.newFolder())).use { engine ->
            engine.start()
            suspend fun plan() = LocalToClientFill.plan(engine, client, hash, kind, null, { listOf(InetAddress.getByName(it)) }) {
                source(client, hash) }
            ops.add(ClientAddRequest(ClientAddSource.TorrentFile(meta), place.canonicalPath, startNow = true))
            try {
                for (i in 0 until 80) { if (client.torrentIfSettled(hash)?.runState == ClientRunState.DOWNLOADING) break; delay(250) }
                assertTrue("this device lacks the torrent", plan() is LocalToClientFill.Refused)
                val row = (engine.addStopped(meta, root) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                assertEquals(LocalUploadOnlyOutcome.APPLIED, engine.setUploadOnly(hash, true))
                assertTrue("no verified pieces yet", plan() is LocalToClientFill.Refused)
                val merge = requireNotNull(StoppedPieceComparison.review(meta, TorrentIdentity(hash, null)))
                assertEquals(LocalCommandOutcome.VERIFIED, engine.importActivePieces(requireNotNull(engine.status(hash)), merge,
                    (0..8).toList(), { donated.copyOfRange(it * 32768, minOf(donated.size, (it + 1) * 32768)) }, { true }) {})
                assertEquals("no peer gave these bytes", 0L, engine.status(hash)!!.payloadDownloadedBytes)
                val ready = plan()
                assertTrue("$ready", ready is LocalToClientFill.Ready)
                assertEquals(env(kind, "PEER_PORT").toInt(), (ready as LocalToClientFill.Ready).port)
                assertEquals(0L, ready.remoteBytes)
                val said = LocalToClientFill.send(engine, client, hash, kind, ready, waitMs = 500, idleRounds = 180)
                assertTrue(said, said.startsWith("$kind now has everything it asked for"))
                assertTrue(plan() is LocalToClientFill.Refused)
                val written = File(place, file.name)
                for (i in 0 until 40) { if (written.isFile && written.readBytes().contentEquals(donated)) break; delay(500) }
                assertArrayEquals(donated, written.readBytes())
                println("CHUNKS_FILL: $kind merged_here=true received_all=true bytes_identical=true")
            } finally { ops.remove(hash, deleteData = false) }
        }
    }
}
