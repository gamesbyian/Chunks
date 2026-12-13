package io.github.gamesbyian.chunks.engine

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runners.model.MultipleFailureException
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O220 (NATIVE-ENGINE-CAPABILITIES): the Details web-seed view names a web seed by scheme and host
 * only and attributes live traffic to the web-seed connection while it serves. The local server is
 * throttled so the connection is observed mid-transfer; the download must still complete exactly.
 */
class LocalWebSeedViewEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = NativeEngineFixtures()
    private var server: HttpServer? = null

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() {
        val nativeFailure = runCatching { engines.close() }.exceptionOrNull()
        val httpFailure = runCatching { server?.stop(0) }.exceptionOrNull()
        MultipleFailureException.assertEmpty(listOfNotNull(nativeFailure, httpFailure))
    }

    private fun waitFor(timeoutMs: Long, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for $what")
            Thread.sleep(50)
        }
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Single-range HTTP server (as BEP 19 requires) that sends its body in 16 KiB steps. */
    private fun serveSlowly(bytes: ByteArray, stepDelayMs: Long): HttpServer = HttpServer.create(
        InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).also { server = it }.apply {
        createContext("/media/sample.ogg") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            val match = range?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
            val start = match?.groupValues?.get(1)?.toInt() ?: 0
            val end = match?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toInt() ?: (bytes.size - 1)
            val body = bytes.copyOfRange(start, minOf(end, bytes.size - 1) + 1)
            if (match != null) exchange.responseHeaders.set("Content-Range", "bytes $start-${start + body.size - 1}/${bytes.size}")
            exchange.sendResponseHeaders(if (match != null) 206 else 200, body.size.toLong())
            exchange.responseBody.use { out ->
                for (offset in body.indices step 16 * 1024) {
                    out.write(body, offset, minOf(16 * 1024, body.size - offset)); out.flush(); Thread.sleep(stepDelayMs)
                }
            }
        }
        start()
    }

    @Test fun failedWebSeedIsScopedToItsRegistrationAndNeverDisplaysResponseOrPath() {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { server = it }
        http.createContext("/") { exchange ->
            val reply = "private-server-message".toByteArray()
            exchange.sendResponseHeaders(503, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        http.start()
        val local = engines.start(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        fun add(seed: Long): String {
            val source = File(temp.newFolder(), "test.bin").apply {
                writeBytes(ByteArray(65536).also { Random(seed).nextBytes(it) })
            }
            val torrent = TorrentBuilder().path(source).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
                .addUrlSeed("http://127.0.0.1:${http.address.port}/private-path/test.bin").generate().entry().bencode()
            return (local.addStopped(torrent, temp.newFolder()) as LocalAddResult.AddedStopped).status.infoHash
        }
        val first = add(1)
        val other = add(2)
        assertEquals(LocalCommandOutcome.VERIFIED, local.resume(first).outcome)
        waitFor(30_000, "URL seed failure alert") { (local.webSeedView(first)?.observedErrors?.singleOrNull() ?: 0) > 0 }
        assertEquals(listOf(0), requireNotNull(local.webSeedView(other)).observedErrors)
        val view = requireNotNull(local.webSeedView(first))
        assertEquals(listOf("http" to "127.0.0.1"), view.seeds)
        assertTrue(!view.toString().contains("private-"))
    }

    @Test fun webSeedViewAttributesLiveTrafficToTheWebSeedAndNamesOnlyItsHost() {
        val payload = ByteArray(256 * 1024).also { Random(10).nextBytes(it) }
        val source = File(temp.newFolder("source"), "sample.ogg").apply { writeBytes(payload) }
        val http = serveSlowly(payload, stepDelayMs = 150)
        val torrent = TorrentBuilder().path(source).pieceSize(16 * 1024)
            .addUrlSeed("http://127.0.0.1:${http.address.port}/media/sample.ogg")
            .generate().entry().bencode()
        val local = engines.start(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        val destination = temp.newFolder("destination")
        val hash = (local.addStopped(torrent, destination) as LocalAddResult.AddedStopped).status.infoHash
        val stopped = requireNotNull(local.webSeedView(hash))
        assertEquals(listOf("http" to "127.0.0.1"), stopped.seeds)
        assertEquals(0, stopped.connected)
        // libtorrent's SSRF mitigation refuses a loopback web seed with a query, so the path stands in for a secret.
        assertTrue("the path is never shown: $stopped", !stopped.toString().contains("media") && !stopped.toString().contains("sample.ogg"))

        assertEquals(LocalCommandOutcome.VERIFIED, local.resume(hash).outcome)
        waitFor(60_000, "web-seed traffic") { (local.webSeedView(hash)?.receivedWhileConnected ?: 0) > 0 }
        val live = requireNotNull(local.webSeedView(hash))
        assertEquals(1, live.connected)
        assertTrue("attributed bytes never exceed the file: $live", live.receivedWhileConnected <= payload.size + 64 * 1024)
        assertEquals("no BitTorrent peer took part", 0, local.connectedPeers(hash).orEmpty()
            .count { it.address != "127.0.0.1" || it.port != http.address.port })

        waitFor(120_000, "completion") {
            local.status(hash)?.let { it.progressPpm == 1_000_000 && it.state in setOf(LocalTransferState.SEEDING, LocalTransferState.FINISHED) } == true
        }
        assertTrue(local.flushCompletedForLibraryRead(hash, timeoutMs = 30_000))
        assertEquals(sha256(payload), sha256(File(destination, "sample.ogg").readBytes()))
        assertEquals("" to "unreadable address", local.redactedWebSeed("ftp://example.org/file"))
    }
}
