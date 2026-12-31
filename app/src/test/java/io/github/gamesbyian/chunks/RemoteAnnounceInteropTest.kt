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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    /** Counts announces to one loopback tracker that asks for half an hour between ordinary ones. */
    private suspend fun withTracker(use: suspend (port: Int, announces: AtomicInteger) -> Unit) {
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
            use(server.localPort, announces)
        }
    }

    private suspend fun wait(seconds: Int, done: suspend () -> Boolean): Boolean {
        repeat(seconds * 4) { if (done()) return true; delay(250) }
        return done()
    }

    /** qBittorrent lists these jobs by a shortened v2 hash. Each request is bound to the full identity it reports. */
    @Test fun qbittorrentV2AndHybrid(): Unit = runBlocking {
        val kind = "QBITTORRENT"
        val url = env(kind, "URL")
        assumeTrue("Real $kind not configured", url.isNotBlank())
        val client = QBittorrentClient(RemoteCredentials(url, env(kind, "USER"), env(kind, "PASS")))
        for (v2Only in listOf(true, false)) withTracker { port, announces ->
            val name = "chunks-announce-full-" + java.lang.Long.toString(System.nanoTime(), 36)
            val bytes = ByteArray(32 * 1024).also(SecureRandom()::nextBytes)
            val torrent = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                trackerTiers = listOf(listOf("http://127.0.0.1:$port/announce")),
                pieceLength = 16 * 1024, hybrid = !v2Only), v2Only).torrent
            val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
            var cookie = ""
            fun post(path: String, type: String, body: ByteArray): String =
                (java.net.URL("${url.trimEnd('/')}/api/v2/$path").openConnection() as java.net.HttpURLConnection).run {
                    requestMethod = "POST"; doOutput = true
                    setRequestProperty("Content-Type", type); setRequestProperty("Referer", url)
                    if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
                    outputStream.use { it.write(body) }
                    getHeaderField("Set-Cookie")?.let { cookie = it.substringBefore(';') }
                    inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                }
            fun form(vararg fields: Pair<String, String>) = fields.joinToString("&") {
                "${it.first}=${java.net.URLEncoder.encode(it.second, "UTF-8")}" }.toByteArray()
            val formType = "application/x-www-form-urlencoded"
            post("auth/login", formType, form("username" to env(kind, "USER"), "password" to env(kind, "PASS")))
            val locator = requireNotNull(identity.v2).take(40)
            try {
                assertEquals("Ok.", post("torrents/add", "multipart/form-data; boundary=x7", (
                    "--x7\r\nContent-Disposition: form-data; name=\"torrents\"; filename=\"a.torrent\"\r\n" +
                    "Content-Type: application/x-bittorrent\r\n\r\n").toByteArray() + torrent + "\r\n--x7--\r\n".toByteArray()))
                suspend fun row() = client.torrents().singleOrNull { it.reportedBep52?.identity == identity }
                assertTrue("never announced by itself", wait(30) { announces.get() > 0 })
                assertTrue(wait(10) { row()?.runState == ClientRunState.DOWNLOADING })
                delay(3_000)
                val registration = requireNotNull(row()?.reportedBep52)
                val environment = "interop-full-$name"
                val exact = QBittorrentReportedClient(client, registration)
                var before = announces.get()
                assertEquals(RemoteAnnounce.Result.Accepted, RemoteAnnounce.ask(exact, environment, locator, { true }))
                assertTrue("the tracker was not contacted again", wait(20) { announces.get() > before })
                // Another registration of the same content is not this job.
                val other = QBittorrentReportedClient(client, registration.copy(addedSeconds = registration.addedSeconds + 1))
                assertTrue(RemoteAnnounce.ask(other, "$environment-other", locator, { true }) is RemoteAnnounce.Result.Refused)

                // The consented stall watch reaches the same job.
                val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
                val store = RemoteStallStore(context)
                val profile = (if (v2Only) "a" else "b").repeat(64)
                var now = 1_000_000L
                val locatorOnly = RemoteStallWatch(profile, "account", locator, RemoteStallAction.ANNOUNCE)
                suspend fun tick() = RemoteStallRecovery.tick(context, profile, "account", { true },
                    elapsed = { now }, clock = { now }) {
                    io.github.gamesbyian.chunks.rpc.ClientOperations(client)
                }
                // A locator-only watch cannot grant authority over a full-identity job.
                assertTrue(store.arm(locatorOnly, now))
                assertFalse(tick())
                assertNull(store.find(profile, locator))

                assertTrue(store.arm(locatorOnly.copy(full = exact.storedIdentity), now))
                before = announces.get()
                val sent = (0..10).map {
                    now += 60_000
                    tick()
                }
                assertEquals(List(10) { false } + true, sent)
                assertEquals(1, store.find(profile, locator)?.runs)
                assertTrue("the stall watch did not reach the tracker", wait(20) { announces.get() > before })
                println("CHUNKS_ANNOUNCE: QBITTORRENT identity=${if (v2Only) "v2" else "hybrid"} asked=contacted stall_watch=contacted")
            } finally {
                runCatching { post("torrents/delete", formType, form("hashes" to locator, "deleteFiles" to "false")) }
            }
        }
    }

    private fun journey(kind: String, connect: suspend (RemoteCredentials) -> TorrentClient): Unit = runBlocking {
        assumeTrue("Real $kind not configured", env(kind, "URL").isNotBlank())
        val client = connect(RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS")))
        withTracker { port, announces ->
            val name = "chunks-announce-" + java.lang.Long.toString(System.nanoTime(), 36)
            val bytes = ByteArray(32 * 1024).also(SecureRandom()::nextBytes)
            val source = ClientAddSource.TorrentFile(TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                trackerTiers = listOf(listOf("http://127.0.0.1:${port}/announce")),
                pieceLength = 16 * 1024, private = true)).torrent)
            try {
                client.add(ClientAddRequest(source, null, startNow = true))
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
