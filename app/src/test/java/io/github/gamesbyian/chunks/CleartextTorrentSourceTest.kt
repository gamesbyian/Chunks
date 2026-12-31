package io.github.gamesbyian.chunks

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

/** O022: the deliberate, credential-free plain-HTTP torrent source. Loopback only. */
class CleartextTorrentSourceTest {
    private val publicIp = InetAddress.getByName("207.241.224.2")
    private val torrent = TorrentLinkFixtures.singleFileV1("linux.iso", 1_048_576)

    private fun check(text: String) = TorrentLinkCheck.inspect(text, allowHttp = true)

    @Test fun onlyADeliberateAddressCarryingNothingPrivateIsFetchable() {
        for (text in listOf("http://seed.example/linux.torrent", "http://seed.example:8080/iso/ubuntu-24.04-desktop-amd64.iso.torrent"))
            assertTrue(text, (check(text) as TorrentLinkCheck.Fetchable).cleartext)
        for (text in listOf("http://seed.example/get?id=7", "http://seed.example/a.torrent#frag",
            "http://seed.example/passkey/abc/a.torrent", "http://seed.example/dl/0123456789abcdef0123456789abcdef/a.torrent",
            "http://seed.example/rss/k=abc/a.torrent", "http://seed.example/d/aB3dEf9hJk2mNp5q/a.torrent",
            "http://seed.example/auth-key/a.torrent"))
            assertEquals(text, TorrentLinkCheck.Problem(TorrentLinkCheck.PRIVATE_HTTP), check(text))
        assertEquals(TorrentLinkCheck.Problem(TorrentLinkCheck.CREDENTIALS, TorrentLinkCheck.Problem.Kind.CREDENTIALS), check("http://u:p@seed.example/a.torrent"))
        // Feeds, clipboard prefill and every other caller keep HTTPS.
        assertEquals(TorrentLinkCheck.Problem(TorrentLinkCheck.PLAIN_HTTP, TorrentLinkCheck.Problem.Kind.PLAIN_HTTP),
            TorrentLinkCheck.inspect("http://seed.example/linux.torrent"))
    }

    private fun hop(status: Int, headers: Map<String, String> = emptyMap(), body: ByteArray = ByteArray(0)) =
        object : TorrentLinkHop {
            override val status = status
            override val contentLength = body.size.toLong()
            override fun header(name: String) = headers[name]
            override fun body() = body.inputStream()
            override fun close() = Unit
        }

    private fun fetch(start: String, hops: Map<String, TorrentLinkHop>, sameSiteOnly: Boolean = false) =
        TorrentLinkFetcher(resolve = { listOf(publicIp) },
            transport = TorrentLinkTransport { uri, _, _ -> hops[uri.toString()] ?: error("unexpected request") })
            .fetch(check(start) as TorrentLinkCheck.Fetchable, sameSiteOnly = sameSiteOnly)

    @Test fun redirectsMayUpgradeButNeverDowngradeOrGainASecret() {
        val plain = "http://seed.example/a.torrent"
        val secure = "https://cdn.example/a.torrent"
        fun to(location: String) = hop(302, mapOf("Location" to location))
        assertTrue(fetch(plain, mapOf(plain to to(secure), secure to hop(200, body = torrent))) is TorrentLinkResult.Fetched)
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.DOWNGRADE),
            fetch(plain, mapOf(plain to to(secure), secure to to("http://seed.example/b.torrent"))))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkCheck.PRIVATE_HTTP),
            fetch(plain, mapOf(plain to to("http://seed.example/b.torrent?token=x"))))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.FEED_REDIRECT),
            fetch(plain, emptyMap(), sameSiteOnly = true))
    }

    @Test fun aPrivateOrKeyedDocumentIsRefusedWhenItArrivedUnencrypted() {
        val plain = "http://seed.example/a.torrent"
        val original = "https://tracker.example/announce"
        fun withTracker(url: String) = String(torrent, Charsets.ISO_8859_1)
            .replace("${original.length}:$original", "${url.length}:$url").toByteArray(Charsets.ISO_8859_1)
        fun result(body: ByteArray) = fetch(plain, mapOf(plain to hop(200, body = body)))
        assertTrue(result(withTracker("http://tracker.example/announce")) is TorrentLinkResult.Fetched)
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.CLEARTEXT_PRIVATE),
            result(withTracker("http://tracker.example/announce?passkey=abc")))
    }

    /** A loopback HTTP CONNECT proxy that also answers as the origin, so the real wire bytes are exercised. */
    private fun exchange(response: String): Pair<List<String>, Result<Pair<Int, String>>> {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val seen = ArrayList<String>()
            val worker = thread {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    fun head(): String {
                        val out = ByteArrayOutputStream()
                        while (!out.toString().endsWith("\r\n\r\n")) out.write(input.read().also { if (it < 0) return out.toString() })
                        return out.toString()
                    }
                    seen += head()
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                    seen += head()
                    socket.getOutputStream().write(response.toByteArray())
                }
            }
            val route = WebProxyRoute.parse("127.0.0.1:${server.localPort}\nseed.example=207.241.224.2")
            val result = runCatching {
                CleartextTorrentSource.get(URI("http://seed.example/a.torrent"), setOf(publicIp), route.forHost("seed.example"),
                    5_000, {}, {}).use { it.status to it.body().readBytes().decodeToString() }
            }
            worker.join(5_000)
            return seen to result
        }
    }

    @Test fun theWireRequestIsAnonymousAndTheResponseIsBounded() {
        val (seen, result) = exchange("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nbodyEXTRA")
        assertEquals(200 to "body", result.getOrThrow())
        assertTrue(seen[0].startsWith("CONNECT 207.241.224.2:80 "))
        assertTrue(seen[1].startsWith("GET /a.torrent HTTP/1.0\r\nHost: seed.example\r\n"))
        for (header in listOf("Authorization", "Cookie", "Referer"))
            assertFalse(seen[1].contains(header, ignoreCase = true))
        assertTrue(exchange("HTTP/1.1 200 OK\r\nContent-Length: 40\r\n\r\nshort").second.isFailure)
        assertTrue(exchange("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n").second.isFailure)
        assertTrue(exchange("not http\r\n\r\n").second.isFailure)
    }

    @Test fun nothingSignedIsEverSentUnencrypted() {
        val refused = assertThrows(TorrentLinkTransportRefusal::class.java) {
            PinnedTorrentLinkTransport().getSigned(URI("http://seed.example/a.torrent"), listOf(publicIp), 1_000,
                mapOf("Authorization" to "Bearer x"))
        }
        assertEquals(TorrentLinkResult.DOWNGRADE, refused.reason)
    }
}
