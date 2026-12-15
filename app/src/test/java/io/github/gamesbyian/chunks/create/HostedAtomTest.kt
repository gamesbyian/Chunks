package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.net.InetAddress
import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class HostedAtomTest {
    private val url = "https://feeds.example/public/shares.atom"
    private val expected = "feed".encodeToByteArray()
    private var payload = expected
    private var code = 200
    private var calls = 0
    private val transport = object : TorrentLinkTransport {
        override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop = error("unexpected")
        override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                               headers: Map<String, String>): TorrentLinkHop {
            calls++
            assertEquals(url, uri.toString())
            assertEquals(setOf("Accept", "Accept-Encoding", "Cache-Control"), headers.keys)
            return object : TorrentLinkHop {
                override val status = code
                override val contentLength = -1L
                override fun header(name: String): String? = null
                override fun body() = payload.inputStream()
                override fun close() = Unit
            }
        }
    }
    private val reader = HostedAtom({ listOf(InetAddress.getByName("192.0.2.1")) }, transport)

    @Test fun onlyCompleteUnchangedResponseMatches() {
        assertTrue(reader.matches(url, expected) { true })
        for (text in listOf("Feed", "fee", "feeds")) {
            payload = text.encodeToByteArray()
            assertFalse(reader.matches(url, expected) { true })
        }
        payload = expected
        code = 302
        assertFalse(reader.matches(url, expected) { true })
        assertEquals(5, calls)
    }

    @Test fun unsafeOrExpiredReviewNeverConnects() {
        for (target in listOf("$url?token=a", "$url#fragment", "$url/../x", "http://feeds.example/feed",
            "https://user@feeds.example/feed", "$url%2fsecret")) {
            assertFalse(reader.matches(target, expected) { true })
        }
        assertFalse(reader.matches(url, expected) { false })
        val privateHost = HostedAtom({ listOf(InetAddress.getLoopbackAddress()) }, transport)
        assertFalse(privateHost.matches(url, expected) { true })
        assertEquals(0, calls)
    }
}
