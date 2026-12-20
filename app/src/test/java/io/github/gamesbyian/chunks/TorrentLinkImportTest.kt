package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Link classification, address policy and the bounded fetch, without a network. */
class TorrentLinkImportTest {
    @Test fun browserDefinitionLinksNeverBecomeWebFetches() {
        for (fragment in listOf("chunks-peer-v1:", "%63hunks-peer-v1%3A", "CHUNKS-PEER-V1:")) {
            val link = "https://peer.example/file.torrent#${fragment}QQ=="
            assertTrue(TorrentLinkCheck.inspect(link) is TorrentLinkCheck.Problem)
            assertFalse(TorrentLinkCheck.plausibleTorrentLink(link))
            assertFalse(LocalTorrentLink.forDraft(link) is TorrentLinkCheck.Fetchable)
        }
    }

    private val torrent = TorrentLinkFixtures.singleFileV1("linux.iso", 1_048_576)

    private class FakeConnection(url: URL, private val code: Int,
        private val headers: Map<String, String> = emptyMap(), private val body: ByteArray = ByteArray(0),
        private val timeout: Boolean = false,
        private val stream: (() -> InputStream)? = null) : HttpURLConnection(url) {
        var requested = false
        override fun connect() { requested = true }
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode(): Int { requested = true; if (timeout) throw SocketTimeoutException(); return code }
        override fun getHeaderField(name: String?) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
        override fun getContentLengthLong(): Long = headers["Content-Length"]?.toLong() ?: -1L
        override fun getInputStream(): InputStream = stream?.invoke() ?: ByteArrayInputStream(body)
    }

    private val publicIp = InetAddress.getByName("207.241.224.2")
    private val opened = ArrayList<String>()

    private fun fetcher(routes: Map<String, (URL) -> HttpURLConnection>,
        dns: Map<String, List<InetAddress>> = emptyMap(), max: Int = TorrentLinkFetcher.MAX_BYTES) =
        TorrentLinkFetcher(
            resolve = { host -> dns[host] ?: listOf(publicIp) },
            transport = TorrentLinkTransport { uri, _, _ ->
                val url = uri.toURL()
                opened += url.toString()
                val connection = (routes[url.toString()] ?: error("unexpected $url"))(url)
                try {
                    val code = connection.responseCode
                    object : TorrentLinkHop {
                        override val status = code
                        override val contentLength get() = connection.contentLengthLong
                        override fun header(name: String) = connection.getHeaderField(name)
                        override fun body() = connection.inputStream
                        override fun close() = connection.disconnect()
                    }
                } catch (error: Exception) {
                    connection.disconnect()
                    throw error
                }
            },
            maxBytes = max)

    private fun link(text: String) = TorrentLinkCheck.inspect(text) as TorrentLinkCheck.Fetchable

    @Test fun classificationAndRedactedDisplay() {
        assertEquals(TorrentLinkCheck.NotALink, TorrentLinkCheck.inspect("magnet:?xt=urn:btih:" + "a".repeat(40)))
        assertEquals(TorrentLinkCheck.Problem(TorrentLinkCheck.PLAIN_HTTP), TorrentLinkCheck.inspect("http://example.com/a.torrent"))
        assertEquals(TorrentLinkCheck.Problem(TorrentLinkCheck.CREDENTIALS), TorrentLinkCheck.inspect("https://u:p@example.com/a.torrent"))
        val tokened = link("https://Tracker.Example/download.php?id=7&passkey=SECRET123")
        assertEquals("tracker.example · download.php", tokened.display)
        assertFalse("a passkey never reaches the display", "SECRET" in tokened.display)
        assertEquals("linuxtracker.org · download",
            link("https://linuxtracker.org/torrents/f6a86eee64d65f3f970f22f64e584dfbf3a76d84/download/").display)
    }

    @Test fun plausibleClipboardLinksAreTorrentShapedHttpsOnly() {
        assertTrue(TorrentLinkCheck.plausibleTorrentLink("https://archive.org/download/x/x_archive.torrent"))
        assertTrue(TorrentLinkCheck.plausibleTorrentLink("https://linuxtracker.org/torrents/abc/download/"))
        assertTrue(TorrentLinkCheck.plausibleTorrentLink("https://t.example/get.php?torrent=5&passkey=x"))
        assertFalse(TorrentLinkCheck.plausibleTorrentLink("https://news.example/story/today"))
        assertFalse(TorrentLinkCheck.plausibleTorrentLink("http://archive.org/x.torrent"))
    }

    @Test fun addressPolicyRefusesThisLocalAndPrivateNetworks() {
        for (ip in listOf("127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.10", "169.254.1.1", "100.64.0.1",
            "0.0.0.0", "224.0.0.1", "::1", "fd00::1", "fe80::1", "::ffff:192.168.1.1", "198.18.0.1"))
            assertFalse(ip, TorrentLinkAddressPolicy.allowed(InetAddress.getByName(ip)))
        for (ip in listOf("207.241.224.2", "104.21.33.39", "2606:4700::6810:84e5"))
            assertTrue(ip, TorrentLinkAddressPolicy.allowed(InetAddress.getByName(ip)))
    }

    @Test fun ipv6TranslationAndTunnelsCannotSmugglePrivateIpv4Sources() {
        // NAT64/DNS64 can reach public IPv4 origins on IPv6-only locals.
        // Embedded loopback/private IPv4 must still fail the same policy.
        for (ip in listOf(
                "64:ff9b::a00:1",        // NAT64 -> 10.0.0.1
                "64:ff9b::c0a8:101",    // NAT64 -> 192.168.1.1
                "64:ff9b::7f00:1",      // NAT64 -> 127.0.0.1
                "::192.168.1.1",       // IPv4-compatible /96, not mapped on Java
                "::a00:1",             // IPv4-compatible -> 10.0.0.1
                "::7f00:1",            // IPv4-compatible -> loopback
                "64:ff9b:1::a00:1",     // local-use NAT64
                "2002:c0a8:101::1",     // 6to4 tunnel
                "2001:0:1234::1"       // Teredo tunnel
            ))
            assertFalse("Refuse translated/tunneled target: $ip",
                TorrentLinkAddressPolicy.allowed(InetAddress.getByName(ip)))

        assertTrue("Keep IPv6-only access to public IPv4 torrent hosts",
            TorrentLinkAddressPolicy.allowed(
                InetAddress.getByName("64:ff9b::cff1:e002"))) // 207.241.224.2
        assertTrue("Public IPv4-compatible literal remains allowed",
            TorrentLinkAddressPolicy.allowed(
                InetAddress.getByName("::cff1:e002")))

        opened.clear()
        val url = "https://dns64.example/fixture.torrent?passkey=PRIVATE"
        val denied = fetcher(
            emptyMap(),
            dns = mapOf("dns64.example" to
                listOf(InetAddress.getByName("64:ff9b::c0a8:101")))
        ).fetch(link(url))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.LOCAL_NETWORK), denied)
        assertTrue("The translated private address must fail before HTTP opens", opened.isEmpty())
    }

    @Test fun interactiveHybridExactSourceRequiresBothTopicsAndNeverFallsBackToOne() {
        io.github.gamesbyian.chunks.engine.DesktopLibtorrent.ensureLoaded()
        val entries = listOf("a.bin", "b.bin").map { name ->
            TorrentMetainfoBuilder.Entry(listOf(name), 32769L) { ByteArray(32769) { it.toByte() }.inputStream() }
        }
        val request = TorrentMetainfoBuilder.Request("pair", entries, hybrid = true, pieceLength = 16384)
        val url = "https://archive.example/pair.torrent?key=SECRET"
        val xs = "&xs=https%3A%2F%2Farchive.example%2Fpair.torrent%3Fkey%3DSECRET"
        for (hidden in listOf(false, true)) {
            val bytes = TorrentMetainfoBuilder.buildForShare(request.copy(private = hidden,
                trackerTiers = listOf(listOf("https://tracker.example/announce"))), v2Only = false).torrent
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
            val magnet = "magnet:?xt=urn:btih:${id.v1}&xt=urn:btmh:1220${id.v2}"
            assertTrue(LocalTorrentLink.forDraft(magnet) is TorrentLinkCheck.NotALink)
            assertTrue(LocalTorrentLink.inspect(magnet + xs) is TorrentLinkCheck.NotALink)
            assertTrue(LocalTorrentLink.forDraft(magnet + xs + xs) is TorrentLinkCheck.Problem)
            assertTrue(LocalTorrentLink.forDraft(magnet + xs + "&x.pe=peer") is TorrentLinkCheck.Problem)
            val link = LocalTorrentLink.forDraft(magnet + xs + "&so=0") as TorrentLinkCheck.Fetchable
            assertEquals(id.v1, link.expectedV1)
            assertEquals(id.v2, link.expectedV2)
            assertFalse("SECRET" in link.display || "SECRET" in link.toString())
            val reader = fetcher(mapOf(url to { FakeConnection(it, 200, body = bytes) }))
            opened.clear()
            assertTrue(reader.fetch(link) is TorrentLinkResult.Refused)
            assertTrue(opened.isEmpty())
            fun read(source: TorrentLinkCheck.Fetchable) = LocalTorrentLink.fetchForDraft(source) {
                reader.fetch(it, local = true)
            }
            val result = read(link)
            assertEquals(listOf(url), opened)
            if (hidden) assertTrue(result is TorrentLinkResult.Refused)
            else {
                val document = result as TorrentLinkResult.Fetched
                assertEquals(id, document.preview.identity)
                assertEquals(1, requireNotNull(document.proposedFiles).skipped.size)
                assertTrue(read(link.copy(expectedV1 = "a".repeat(40))) is TorrentLinkResult.Refused)
                assertTrue(read(link.copy(expectedV2 = "a".repeat(64))) is TorrentLinkResult.Refused)
                assertTrue(read(link.copy(selected = setOf(999))) is TorrentLinkResult.Refused)
            }
        }
    }

    @Test fun localExactSourceChecksAllDigestBytesAndPieceLayersBeforeReview() {
        val data = ByteArray(65537) { (it % 251).toByte() }
        val entry = TorrentMetainfoBuilder.Entry(listOf("sample"), data.size.toLong()) { data.inputStream() }
        val bytes = TorrentMetainfoBuilder.buildForShare(
            TorrentMetainfoBuilder.Request("sample", listOf(entry), pieceLength = 16384), v2Only = true).torrent
        val hash = requireNotNull(io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity.v2)
        val url = "https://archive.example/a.torrent?key=SECRET"
        val xs = "&xs=https%3A%2F%2Farchive.example%2Fa.torrent%3Fkey%3DSECRET"
        val topic = "magnet:?xt=urn:btmh:1220$hash"
        val source = LocalTorrentLink.inspect(topic + xs) as TorrentLinkCheck.Fetchable
        assertEquals(hash, source.expectedV2)
        assertFalse("SECRET" in source.display || "SECRET" in source.toString())
        val reader = fetcher(mapOf(url to { FakeConnection(it, 200, body = bytes) }))
        assertTrue(reader.fetch(source) is TorrentLinkResult.Refused)
        assertTrue(reader.fetch(source, qBittorrentDocument = true) is TorrentLinkResult.Refused)
        assertTrue(opened.isEmpty())
        val result = reader.fetch(source, local = true) as TorrentLinkResult.Fetched
        assertEquals(hash, result.preview.v2InfoHash)
        assertEquals(null, result.preview.infoHashV1)
        assertTrue(bytes.contentEquals(result.bytes))
        val collision = hash.dropLast(1) + if (hash.last() == 'a') "b" else "a"
        assertTrue(reader.fetch(source.copy(expectedV2 = collision), local = true) is TorrentLinkResult.Refused)
        val corrupt = bytes.copyOf().also { it[it.lastIndex - 2] = (it[it.lastIndex - 2].toInt() xor 1).toByte() }
        assertTrue(fetcher(mapOf(url to { FakeConnection(it, 200, body = corrupt) }))
            .fetch(source, local = true) is TorrentLinkResult.Refused)
        assertTrue(reader.fetch(link(url), local = true) is TorrentLinkResult.Fetched)
        val protocol = reader.fetch(link(url), qBittorrentDocument = true) as TorrentLinkResult.Fetched
        assertEquals(hash, protocol.preview.v2InfoHash)
        assertTrue(protocol.bytes.contentEquals(bytes))
        assertTrue(fetcher(mapOf(url to { FakeConnection(it, 200, body = corrupt) }))
            .fetch(link(url), qBittorrentDocument = true) is TorrentLinkResult.Refused)
        for (invalid in listOf(topic, topic + xs + xs, topic + xs + "&so=3", topic + xs + "&xt=urn:other",
            topic + "&xs=http://example.org", topic + "&xs=https://user@example.org")) {
            assertTrue(LocalTorrentLink.inspect(invalid) is TorrentLinkCheck.Problem)
        }
        assertTrue(LocalTorrentLink.inspect(topic + "&xt=urn:btih:" + "a".repeat(40) + xs) is TorrentLinkCheck.NotALink)
    }

    @Test fun extensionlessLinkReturnsTheTorrentForReview() {
        val url = "https://linuxtracker.org/torrents/abc/download/"
        val result = fetcher(mapOf(url to { u -> FakeConnection(u, 200, mapOf("Content-Type" to "application/x-bittorrent"), torrent) }))
            .fetch(link(url))
        result as TorrentLinkResult.Fetched
        assertEquals("linux.iso", result.preview.name)
        assertEquals("linuxtracker.org · download", result.display)
    }

    @Test fun redirectsAreCheckedHopByHop() {
        val a = "https://archive.org/download/x/x_archive.torrent"
        val b = "https://dn1.ca.archive.org/0/items/x/x_archive.torrent"
        val ok = fetcher(mapOf(
            a to { u -> FakeConnection(u, 302, mapOf("Location" to b)) },
            b to { u -> FakeConnection(u, 200, body = torrent) })).fetch(link(a))
        assertTrue(ok is TorrentLinkResult.Fetched)

        val toLocal = fetcher(mapOf(a to { u -> FakeConnection(u, 302, mapOf("Location" to "https://router.lan/admin")) }),
            dns = mapOf("router.lan" to listOf(InetAddress.getByName("192.168.1.1")))).fetch(link(a))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.LOCAL_NETWORK), toLocal)

        val downgrade = fetcher(mapOf(a to { u -> FakeConnection(u, 301, mapOf("Location" to "http://archive.org/x.torrent")) }))
            .fetch(link(a))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.DOWNGRADE), downgrade)

        val loop = fetcher(mapOf(a to { u -> FakeConnection(u, 302, mapOf("Location" to a)) })).fetch(link(a))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.TOO_MANY_REDIRECTS), loop)
        // An unattended caller that withdraws is never sent to the next hop.
        val opened = mutableListOf<String>()
        var allowed = true
        val stopped = fetcher(mapOf(
            a to { u -> opened += a; allowed = false; FakeConnection(u, 302, mapOf("Location" to b)) },
            b to { u -> opened += b; FakeConnection(u, 200, body = torrent) })).fetch(link(a), proceed = { allowed })
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.STOPPED), stopped)
        assertEquals(listOf(a), opened)
    }

    @Test fun feedLinksStopBeforeAnotherSiteOrAfterRevocationDuringResolution() {
        val first = "https://archive.org/start.torrent"
        val result = fetcher(mapOf(first to { u ->
            FakeConnection(u, 302, mapOf("Location" to "https://other.example/file.torrent"))
        })).fetch(link(first), sameSiteOnly = true)
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.FEED_REDIRECT), result)
        assertFalse(io.github.gamesbyian.chunks.discovery.FeedAutoIntake.retryable(TorrentLinkResult.FEED_REDIRECT, first))
        assertEquals(listOf(first), opened)
        var active = true
        val withdrawn = TorrentLinkFetcher(resolve = { active = false; listOf(publicIp) },
            transport = TorrentLinkTransport { _, _, _ -> error("opened after withdrawal") })
            .fetch(link(first), sameSiteOnly = true, proceed = { active })
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.STOPPED), withdrawn)
    }

    @Test fun everyRedirectReappliesCredentialPortAndBoundedUrlAdmission() {
        val first = "https://archive.org/download/first.torrent"
        fun blocked(location: String, expected: String) {
            opened.clear()
            val result = fetcher(mapOf(
                first to { u -> FakeConnection(u, 302, mapOf("Location" to location)) }
            )).fetch(link(first))
            assertEquals(TorrentLinkResult.Refused(expected), result)
            assertEquals("A rejected redirect must not open its target", listOf(first), opened)
        }

        blocked("https://user:secret@cdn.example.net/next.torrent", TorrentLinkCheck.CREDENTIALS)
        blocked("https://cdn.example.net:0/next.torrent", TorrentLinkCheck.UNSUPPORTED)
        blocked("https://cdn.example.net/" + "x".repeat(4_100) + ".torrent",
            TorrentLinkCheck.UNSUPPORTED)
        blocked("http://cdn.example.net/next.torrent", TorrentLinkResult.DOWNGRADE)

        opened.clear()
        val next = "https://archive.org/verified.torrent"
        val accepted = fetcher(mapOf(
            first to { u -> FakeConnection(u, 302, mapOf("Location" to "../verified.torrent")) },
            next to { u -> FakeConnection(u, 200, body = torrent) }
        )).fetch(link(first))
        assertTrue("A safe same-site relative redirect still resolves", accepted is TorrentLinkResult.Fetched)
        assertEquals(listOf(first, next), opened)
    }

    @Test fun aHostThatResolvesPrivatelyIsNeverOpened() {
        val url = "https://intranet.example/a.torrent"
        val result = fetcher(emptyMap(), dns = mapOf("intranet.example" to
            listOf(publicIp, InetAddress.getByName("10.0.0.5")))).fetch(link(url))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.LOCAL_NETWORK), result)
        assertTrue("no connection is opened", opened.isEmpty())
    }

    @Test fun specificRecoverableErrors() {
        val url = "https://t.example/a.torrent"
        fun with(c: (URL) -> HttpURLConnection) = fetcher(mapOf(url to c)).fetch(link(url))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.REFUSED), with { FakeConnection(it, 403) })
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.REFUSED), with { FakeConnection(it, 401) })
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.NOT_FOUND), with { FakeConnection(it, 404) })
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.BUSY), with { FakeConnection(it, 503) })
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.TIMEOUT), with { FakeConnection(it, 200, timeout = true) })
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.WEB_PAGE),
            with { FakeConnection(it, 200, body = "  <!doctype html><title>Login</title>".toByteArray()) })
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.NOT_TORRENT),
            with { FakeConnection(it, 200, body = "d3:fooi1ee".toByteArray()) })
        val noDns = TorrentLinkFetcher(resolve = { throw UnknownHostException() }, transport = TorrentLinkTransport { _, _, _ -> error("no") }).fetch(link(url))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.NO_HOST), noDns)
    }

    @Test fun sizeIsCappedWhetherOrNotTheServerDeclaresIt() {
        val url = "https://t.example/a.torrent"
        val declared = fetcher(mapOf(url to { u -> FakeConnection(u, 200, mapOf("Content-Length" to "999999999")) }), max = 1024)
            .fetch(link(url))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.TOO_LARGE), declared)
        val streamed = fetcher(mapOf(url to { u -> FakeConnection(u, 200, body = ByteArray(5000)) }), max = 1024).fetch(link(url))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.TOO_LARGE), streamed)
    }

    @Test fun zeroProgressHttpsResponseIsBoundedButOneEmptyReadCanRecover() {
        val url = "https://t.example/stalled.torrent"
        var emptyReadCount = 0
        val stalled = fetcher(mapOf(url to { u -> FakeConnection(u, 200, stream = {
            object : InputStream() {
                override fun read(): Int = 0
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    emptyReadCount++
                    return 0
                }
            }
        }) })).fetch(link(url))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.OFFLINE), stalled)
        assertEquals("The HTTPS response must not spin indefinitely", 17, emptyReadCount)

        var firstRead = true
        val recovered = fetcher(mapOf(url to { u -> FakeConnection(u, 200, stream = {
            object : ByteArrayInputStream(torrent) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (firstRead) {
                        firstRead = false
                        return 0
                    }
                    return super.read(buffer, offset, length)
                }
            }
        }) })).fetch(link(url))
        assertTrue("A transient empty read must not discard valid metainfo",
            recovered is TorrentLinkResult.Fetched)
    }

    @Test fun messagesNeverCarryTheLinkOrItsToken() {
        val url = "https://t.example/a.torrent?passkey=SECRET123"
        val r = fetcher(mapOf(url to { u -> FakeConnection(u, 403) })).fetch(link(url)) as TorrentLinkResult.Refused
        assertFalse("SECRET123" in r.message || "t.example" in r.message)
    }
}

/** Minimal valid single-file v1 metainfo, built here so the test needs no fixture file. */
internal object TorrentLinkFixtures {
    fun singleFileV1(name: String, length: Long): ByteArray {
        val pieceLength = 262_144L
        val pieces = ((length + pieceLength - 1) / pieceLength).toInt()
        val out = java.io.ByteArrayOutputStream()
        fun s(v: String) { val b = v.toByteArray(); out.write("${b.size}:".toByteArray()); out.write(b) }
        out.write("d8:announce".toByteArray()); s("https://tracker.example/announce")
        out.write("4:infod6:lengthi${length}e4:name".toByteArray()); s(name)
        out.write("12:piece lengthi${pieceLength}e6:pieces${pieces * 20}:".toByteArray())
        out.write(ByteArray(pieces * 20))
        out.write("ee".toByteArray())
        return out.toByteArray()
    }
}
