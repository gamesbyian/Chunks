package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O219: a REAL daemon contacts a loopback tracker again when asked. Skipped when not configured. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemoteAnnounceInteropTest {
    private fun env(kind: String, name: String) = System.getenv("CHUNKS_INTEROP_${kind}_$name").orEmpty()

    @Test fun transmission() = journey("TRANSMISSION") { TransmissionClient(it) }
    @Test fun qbittorrent() = journey("QBITTORRENT") { QBittorrentClient(it) }
    @Test fun deluge() = journey("DELUGE") {
        DelugeClient(it, DelugeReadOnlyRpc(it, "unselected").registeredDaemonIds().single())
    }
    @Test fun rtorrent() = journey("RTORRENT") { RTorrentClientAdapter(RTorrentRemote(it)) }

    private fun journey(kind: String, connect: suspend (RemoteCredentials) -> TorrentClient): Unit = runBlocking {
        assumeTrue("Real $kind not configured", env(kind, "URL").isNotBlank())
        val client = connect(RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS")))
        val announces = AtomicInteger()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                while (!server.isClosed) try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val request = reader.readLine().orEmpty()
                        while (!reader.readLine().isNullOrEmpty()) Unit
                        if (request.startsWith("GET /announce?")) announces.incrementAndGet()
                        // Half an hour between ordinary announces; a person may ask again after one second.
                        val body = "d8:completei0e10:incompletei1e8:intervali1800e12:min intervali1e5:peers0:e"
                        socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n" +
                            "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body").toByteArray(Charsets.ISO_8859_1))
                    }
                } catch (_: java.io.IOException) { }
            }
            val name = "chunks-announce-" + java.lang.Long.toString(System.nanoTime(), 36)
            val bytes = ByteArray(32 * 1024).also(SecureRandom()::nextBytes)
            val source = ClientAddSource.TorrentFile(TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                trackerTiers = listOf(listOf("http://127.0.0.1:${server.localPort}/announce")),
                pieceLength = 16 * 1024, private = true)).torrent)
            try {
                client.add(ClientAddRequest(source, null, startNow = true))
                suspend fun wait(seconds: Int, done: suspend () -> Boolean): Boolean {
                    repeat(seconds * 4) { if (done()) return true; delay(250) }
                    return done()
                }
                assertTrue("$kind never announced by itself", wait(30) { announces.get() > 0 })
                assertTrue(wait(10) { client.torrent(source.infoHash)?.runState == ClientRunState.DOWNLOADING })
                delay(3_000)
                val before = announces.get()
                val environment = "interop-$kind-$name"
                assertEquals(RemoteAnnounce.Result.Accepted, RemoteAnnounce.ask(client, environment, source.infoHash, { true }))
                // Transmission 4.0 accepts and silently ignores a request this soon after its own announce; 4.1 does not.
                val ignores = kind == "TRANSMISSION" && client.session().version.startsWith("4.0.")
                if (ignores) { delay(3_000); assertEquals(before, announces.get()) }
                else assertTrue("$kind did not contact the tracker again", wait(20) { announces.get() > before })
                assertTrue(RemoteAnnounce.ask(client, environment, source.infoHash, { true }) is RemoteAnnounce.Result.TooSoon)
                client.setStarted(source.infoHash, false)
                assertTrue(wait(15) { client.torrent(source.infoHash)?.runState == ClientRunState.STOPPED })
                assertEquals(RemoteAnnounce.Result.Stopped,
                    RemoteAnnounce.ask(client, "$environment-stopped", source.infoHash, { true }))
                println("CHUNKS_ANNOUNCE: $kind " + (if (ignores) "took the request but waits before a repeat"
                    else "contacted its tracker again when asked") + ", and nothing was sent while stopped")
            } finally {
                runCatching { client.remove(source.infoHash, deleteData = false) }
            }
        }
    }
}
