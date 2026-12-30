package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URI
import org.junit.Assert.*
import org.junit.Test

class HostedAtomTest {
    private val url = "https://feeds.example/public/shares.atom"
    private val expected = "feed".encodeToByteArray()
    private var payload = expected
    private var code = 200
    private var declaredLength = -1L
    private var onEof = {}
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
                override val contentLength = declaredLength
                override fun header(name: String): String? = null
                override fun body() = object : ByteArrayInputStream(payload) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                        super.read(buffer, offset, length).also { if (it == -1) onEof() }
                }
                override fun close() = Unit
            }
        }
    }
    private val reader = HostedAtom({ listOf(InetAddress.getByName("192.0.2.1")) }, transport)

    @Test fun publicFolderBuildsOnlyTheExactSnapshotUrl() {
        val name = "chunks-" + "a".repeat(64) + ".atom"
        val root = "https://feeds.example"
        for (folder in listOf(root, "$root/public", "$root/exports/feeds")) {
            assertEquals("$folder/$name", publicSnapshotAddress(folder, name))
            assertEquals("$folder/$name", publicSnapshotAddress("$folder/", name))
        }
        for (folder in listOf("http://feeds.example", "https://user@feeds.example", "$root/../files",
            "$root/files?key=secret", "$root/files#x", "$root/path%2Fsecret", "$root//", "$root/./x")) {
            assertNull(publicSnapshotAddress(folder, name))
        }
        assertNull(publicSnapshotAddress(root, "../$name"))
        assertNull(publicSnapshotAddress(root, "other.atom"))
    }

    @Test fun onlyCompleteUnchangedResponseMatches() {
        assertTrue(reader.inspect(url, expected) { true } == HostedAtom.Check.Exact)
        for (text in listOf("Feed", "fee", "feeds")) {
            payload = text.encodeToByteArray()
            assertFalse(reader.inspect(url, expected) { true } == HostedAtom.Check.Exact)
        }
        payload = expected
        code = 302
        assertFalse(reader.inspect(url, expected) { true } == HostedAtom.Check.Exact)
        assertEquals(5, calls)
    }

    @Test fun declaredLengthAndConsentMustStillMatchAtEndOfInput() {
        declaredLength = expected.size.toLong()
        assertEquals(HostedAtom.Check.Exact, reader.inspect(url, expected) { true })
        declaredLength++
        assertEquals(HostedAtom.Check.Unconfirmed, reader.inspect(url, expected) { true })
        declaredLength -= 2
        assertEquals(HostedAtom.Check.Unconfirmed, reader.inspect(url, expected) { true })

        var allowed = true
        declaredLength = -1L
        onEof = { allowed = false }
        assertEquals(HostedAtom.Check.Unconfirmed, reader.inspect(url, expected) { allowed })
    }

    @Test fun unsafeOrExpiredReviewNeverConnects() {
        for (target in listOf("$url?token=a", "$url#fragment", "$url/../x", "http://feeds.example/feed",
            "https://user@feeds.example/feed", "$url%2fsecret")) {
            assertFalse(reader.inspect(target, expected) { true } == HostedAtom.Check.Exact)
        }
        assertFalse(reader.inspect(url, expected) { false } == HostedAtom.Check.Exact)
        val privateHost = HostedAtom({ listOf(InetAddress.getLoopbackAddress()) }, transport)
        assertFalse(privateHost.inspect(url, expected) { true } == HostedAtom.Check.Exact)
        assertEquals(0, calls)
    }
}
