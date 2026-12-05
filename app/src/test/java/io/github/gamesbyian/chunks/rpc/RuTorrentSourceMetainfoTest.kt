package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RuTorrentSourceMetainfoTest {
    private val info = "d6:lengthi5e4:name8:test.txt12:piece lengthi16384e6:pieces20:" +
        "01234567890123456789e"
    private val torrent = ("d8:announce14:http://ignored4:info" + info + "e")
        .toByteArray(Charsets.UTF_8)
    private val hash = TorrentMetainfoReader.preview(torrent).infoHashV1

    @Test fun sourceEndpointPreservesExactNumberedTenantAndRejectsOtherTransports() {
        val rpc = URI("https://example.invalid/owner/rutorrent3/plugins/httprpc/action.php")
        assertEquals("https://example.invalid/owner/rutorrent3/plugins/source/action.php",
            RuTorrentSourceMetainfo.endpoint(rpc)?.toString())
        assertNull(RuTorrentSourceMetainfo.endpoint(
            URI("https://example.invalid/owner/RPC2")))
        assertNull(RuTorrentSourceMetainfo.endpoint(
            URI("https://example.invalid/owner/rutorrent2/plugins/source/action.php")))
        assertNull(RuTorrentSourceMetainfo.endpoint(
            URI("https://example.invalid/owner/rutorrent2/plugins/httprpc/action.php?route=3")))
    }

    private fun serve(
        handler: (com.sun.net.httpserver.HttpExchange) -> Unit,
        exercise: suspend (URI) -> Unit
    ) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pool = Executors.newSingleThreadExecutor()
        server.executor = pool
        server.createContext("/owner/rutorrent2/plugins/source/action.php", handler)
        server.start()
        try {
            val uri = URI("http://127.0.0.1:${server.address.port}/owner/rutorrent2/plugins/httprpc/action.php")
            exercise(uri)
        } finally {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    private fun creds(uri: URI) = RemoteCredentials(uri.toString(), "owner", "secret")

    private fun answerAfterChallenge(exchange: com.sun.net.httpserver.HttpExchange, body: ByteArray) {
        if (exchange.requestHeaders.getFirst("Authorization") == null) {
            exchange.responseHeaders.set("WWW-Authenticate", "Basic realm=\"source\"")
            exchange.sendResponseHeaders(401, -1)
        } else {
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        exchange.close()
    }

    @Test fun challengedReadUsesUppercaseSessionFilenameAndValidatesExactOriginal() = serve({ exchange ->
        assertEquals("POST", exchange.requestMethod)
        assertTrue(exchange.requestURI.path.endsWith("/rutorrent2/plugins/source/action.php"))
        assertEquals("hash=${hash.uppercase(Locale.ROOT)}",
            exchange.requestBody.readBytes().toString(Charsets.UTF_8))
        val authorized = exchange.requestHeaders.getFirst("Authorization") ==
            "Basic " + java.util.Base64.getEncoder()
                .encodeToString("owner:secret".toByteArray(Charsets.UTF_8))
        if (!authorized) {
            exchange.responseHeaders.set("WWW-Authenticate", "Basic realm=\"source\"")
            exchange.sendResponseHeaders(401, -1)
        } else {
            exchange.responseHeaders.set("Content-Type", "application/x-bittorrent")
            exchange.sendResponseHeaders(200, torrent.size.toLong())
            exchange.responseBody.use { it.write(torrent) }
        }
        exchange.close()
    }, { uri ->
        assertArrayEquals(torrent, RuTorrentSourceMetainfo.read(uri, creds(uri), hash))
    })

    @Test fun absentPluginRedirectWrongHashAndHtmlAreNeverRecoverable() {
        for (case in listOf(302, 404, 200)) {
            serve({ exchange ->
                if (case == 200) answerAfterChallenge(exchange, "<html>login</html>".toByteArray())
                else {
                    if (case == 302) exchange.responseHeaders.add("Location", "/other-account/login")
                    exchange.sendResponseHeaders(case, -1)
                    exchange.close()
                }
            }, { uri ->
                assertNull(RuTorrentSourceMetainfo.read(uri, creds(uri), hash))
            })
        }
        serve({ exchange -> answerAfterChallenge(exchange, torrent) }, { uri ->
            assertNull(RuTorrentSourceMetainfo.read(uri, creds(uri), "f".repeat(40)))
            assertNull(RuTorrentSourceMetainfo.read(uri, creds(uri), "bad-hash"))
        })
    }

    @Test fun aValidDefinitionWithoutTheSourceChallengeDoesNotProveTheAccount() = serve({ exchange ->
        assertNull(exchange.requestHeaders.getFirst("Authorization"))
        exchange.sendResponseHeaders(200, torrent.size.toLong())
        exchange.responseBody.use { it.write(torrent) }
        exchange.close()
    }, { uri ->
        assertNull(RuTorrentSourceMetainfo.read(uri, creds(uri), hash))
    })

    @Test fun authenticatedSourceRedirectCannotReachAnotherPath() {
        val relayed = java.util.concurrent.atomic.AtomicInteger()
        serve({ exchange ->
            if (exchange.requestURI.path.endsWith("/foreign")) {
                relayed.incrementAndGet()
                exchange.sendResponseHeaders(200, torrent.size.toLong())
                exchange.responseBody.use { it.write(torrent) }
            } else if (exchange.requestHeaders.getFirst("Authorization") == null) {
                exchange.responseHeaders.set("WWW-Authenticate", "Basic realm=\"source\"")
                exchange.sendResponseHeaders(401, -1)
            } else {
                exchange.responseHeaders.set("Location", "/owner/rutorrent2/plugins/source/action.php/foreign")
                exchange.sendResponseHeaders(307, -1)
            }
            exchange.close()
        }, { uri ->
            assertNull(RuTorrentSourceMetainfo.read(uri, creds(uri), hash))
            assertEquals(0, relayed.get())
        })
    }

    @Test fun sourceResponseCannotSpinOnInfiniteZeroLengthReads() {
        val stalled = object : InputStream() {
            var calls = 0
            override fun read(): Int = error("Unexpected single-byte read")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                calls++
                return 0
            }
        }
        val failure = runCatching {
            RuTorrentSourceMetainfo.readBoundedSource(stalled)
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(17, stalled.calls)
    }

    @Test fun boundedSourceAllowsIntermittentProgressAndRejectsUnreportedOversize() {
        val stream = object : InputStream() {
            var phase = 0
            override fun read(): Int = error("Unexpected single-byte read")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = when {
                phase < 16 -> { phase++; 0 }
                phase == 16 -> {
                    phase++
                    val first = torrent.size / 2
                    torrent.copyInto(buffer, offset, 0, first)
                    first
                }
                phase < 33 -> { phase++; 0 }
                phase == 33 -> {
                    phase++
                    val first = torrent.size / 2
                    torrent.copyInto(buffer, offset, first, torrent.size)
                    torrent.size - first
                }
                else -> -1
            }
        }
        assertArrayEquals(torrent, RuTorrentSourceMetainfo.readBoundedSource(stream))
        val oversized = ByteArray(TorrentMetainfoReader.MAX_BYTES + 1)
        assertTrue(runCatching {
            RuTorrentSourceMetainfo.readBoundedSource(ByteArrayInputStream(oversized))
        }.exceptionOrNull() is IOException)
    }

    @Test fun originalAtExactlyTheTwoMibLimitIsPreserved() {
        val original = ByteArray(TorrentMetainfoReader.MAX_BYTES) { index ->
            (index and 0xff).toByte()
        }
        assertArrayEquals(original, RuTorrentSourceMetainfo.readBoundedSource(
            ByteArrayInputStream(original)))
        // The same reader must refuse a single additional byte when the
        // transport omits Content-Length; no prefix is accepted as complete.
        assertTrue(runCatching {
            RuTorrentSourceMetainfo.readBoundedSource(ByteArrayInputStream(original + byteArrayOf(1)))
        }.exceptionOrNull() is IOException)
    }

    @Test fun oversizedSourceBodyCannotEscapeTheTwoMibMetadataLimit() = serve({ exchange ->
        try {
            answerAfterChallenge(exchange, ByteArray(TorrentMetainfoReader.MAX_BYTES + 1))
        } catch (_: IOException) {
            exchange.close()
        }
    }, { uri ->
        assertNull(RuTorrentSourceMetainfo.read(uri, creds(uri), hash))
    })
}
