package io.github.gamesbyian.chunks

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketException
import java.net.URI
import javax.net.SocketFactory
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlainTorrentLinkTest {
    private val here = InetAddress.getByName("127.0.0.1")
    private val publicIp = InetAddress.getByName("207.241.224.2")
    private val torrent = TorrentLinkFixtures.singleFileV1("linux.iso", 1_048_576)
    private val url = "http://mirror.example/debian/debian-12.8.0-amd64-netinst.iso.torrent"
    private fun source(text: String) = TorrentLinkCheck.inspectSource(text)

    @Test fun onlyAnAddSourceWithNoSignOfASecretIsOffered() {
        for (ok in listOf(url, "http://archive.org/download/big_buck_bunny/big_buck_bunny_archive.torrent", "http://a.example:8080/12345"))
            assertTrue(ok, source(ok) is TorrentLinkCheck.Fetchable)
        for (private in listOf("http://t.example/a.torrent?id=1", "http://t.example/a.torrent#k", "http://t.example/a;k=1/a.torrent",
            "http://t.example/0123456789abcdef0123456789abcdef/a.torrent", "http://t.example/passkey/a.torrent",
            "http://t.example/dl/a1b2c3d4/a.torrent", "http://t.example/x/1f0c9a7b-22aa-4c1e-9b1d-aa00bb11cc22.torrent",
            "http://qwertyuiopasdfghjklzx.t.example/a.torrent", "http://t.example/%2561/a.torrent"))
            assertEquals(private, TorrentLinkCheck.Problem(PlainTorrentLink.PRIVATE), source(private))
        assertEquals(TorrentLinkCheck.Problem(TorrentLinkCheck.CREDENTIALS), source("http://u:p@t.example/a.torrent"))
        assertEquals("other callers stay on https", TorrentLinkCheck.Problem(TorrentLinkCheck.PLAIN_HTTP), TorrentLinkCheck.inspect(url))
        assertFalse(TorrentLinkCheck.plausibleTorrentLink(url))
        assertTrue("a magnet's exact source stays on https", LocalTorrentLink.forDraft(
            "magnet:?xt=urn:btmh:1220" + "a".repeat(64) + "&xs=http%3A%2F%2Ft.example%2Fa.torrent") is TorrentLinkCheck.Problem)
    }

    private class Hop(override val status: Int, private val location: String? = null, private val bytes: ByteArray = ByteArray(0)) : TorrentLinkHop {
        override val contentLength get() = bytes.size.toLong()
        override fun header(name: String) = location.takeIf { name == "Location" }
        override fun body() = bytes.inputStream()
        override fun close() = Unit
    }

    @Test fun aRedirectMayOnlyMoveToHttpsAndAutomaticFetchesNeverStart() {
        val asked = mutableListOf<String>()
        fun fetch(vararg hops: Pair<String, Hop>, start: TorrentLinkCheck.Fetchable = source(url) as TorrentLinkCheck.Fetchable,
                  sameSite: Boolean = false): TorrentLinkResult {
            asked.clear()
            return TorrentLinkFetcher(resolve = { listOf(publicIp) }, signIns = object : DownloadSignInSource {
                override fun lookup(origin: String, now: Long) = error("a saved sign-in is never read for http")
            }, transport = { uri, _, _ ->
                asked += uri.toString(); hops.toMap().getValue(uri.toString()) }).fetch(start, sameSiteOnly = sameSite)
        }
        assertTrue(fetch(url to Hop(200, bytes = torrent)) is TorrentLinkResult.Fetched)
        val secure = "https://mirror.example/a.torrent"
        assertTrue(fetch(url to Hop(302, secure), secure to Hop(200, bytes = torrent)) is TorrentLinkResult.Fetched)
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.DOWNGRADE), fetch(url to Hop(302, "http://mirror.example/b.torrent")))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.DOWNGRADE), fetch(url to Hop(302, secure), secure to Hop(302, url)))
        assertEquals(listOf(url, secure), asked)
        fetch(sameSite = true).let { assertEquals(TorrentLinkResult.Refused(TorrentLinkCheck.PLAIN_HTTP), it) }
        fetch(start = (source(url) as TorrentLinkCheck.Fetchable).copy(expectedV2 = "a".repeat(64)))
        assertTrue("nothing was requested", asked.isEmpty())
    }

    @Test fun theTransportPinsTheAddressAndSendsNothingSigned() {
        val attempted = mutableListOf<String>()
        val transport = PinnedTorrentLinkTransport(proxies = { listOf(Proxy.NO_PROXY) }, beforeConnect = {
            attempted += "${it.address.hostAddress}:${it.port}"; throw IOException("offline test witness") })
        assertThrows(IOException::class.java) { transport.get(URI(url), listOf(publicIp), 500) }
        assertEquals(listOf("207.241.224.2:80"), attempted)
        assertThrows(TorrentLinkTransportRefusal::class.java) { transport.get(URI(url), listOf(here), 500) }
        assertThrows(TorrentLinkTransportRefusal::class.java) { transport.getSigned(URI(url), listOf(publicIp), 500, mapOf("Cookie" to "a=b")) }
        assertThrows(TorrentLinkTransportRefusal::class.java) { transport.postJsonSigned(URI(url), listOf(publicIp), 500, mapOf("A" to "b"), ByteArray(1)) }
        assertThrows(TorrentLinkTransportRefusal::class.java) { transport.get(URI("http://t.example/a?token=1"), listOf(publicIp), 500) }
        assertEquals(1, attempted.size)
    }

    private fun served(reply: ByteArray, read: (TorrentLinkHop) -> Unit): String {
        var request = ""
        ServerSocket(0, 1, here).use { server ->
            val worker = thread {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    request = generateSequence { input.readLine()?.takeIf(String::isNotEmpty) }.joinToString("\n")
                    try { socket.getOutputStream().write(reply) } catch (_: SocketException) { }
                }
            }
            try {
                PlainTorrentLink.get(URI("http://localhost:${server.localPort}/files/a%20b.torrent"), here, SocketFactory.getDefault(), 2_000) {}.use(read)
            } finally { worker.join(5_000) }
        }
        return request
    }

    @Test fun aRealReplyIsReadWholeOrRefused() {
        fun reply(head: String, body: ByteArray = torrent) = "HTTP/1.1 200 OK\r\n$head\r\n".toByteArray() + body
        val request = served(reply("Content-Length: ${torrent.size}\r\n", torrent + "extra".toByteArray())) {
            assertEquals(200, it.status)
            assertArrayEquals(torrent, it.body().readBytes())
        }
        assertTrue(request, request.startsWith("GET /files/a%20b.torrent HTTP/1.0\nHost: localhost:"))
        assertFalse(request, Regex("(?i)cookie|authorization|referer").containsMatchIn(request))
        served(reply("")) { assertArrayEquals(torrent, it.body().readBytes()) }
        served(reply("Content-Length: ${torrent.size + 1}\r\n")) { hop -> assertThrows(IOException::class.java) { hop.body().readBytes() } }
        for (bad in listOf("Transfer-Encoding: chunked\r\n", "Content-Encoding: gzip\r\n", "Content-Length: -4\r\n",
            "Content-Length: 1\r\nContent-Length: 2\r\n", "X: ${"y".repeat(40_000)}\r\n"))
            assertThrows(bad.take(40), IOException::class.java) { served(reply(bad)) {} }
    }
}
