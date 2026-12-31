package io.github.gamesbyian.chunks.discovery

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.DownloadSignIn
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URI
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal class TestFeedSignInKeys {
    private val records = mutableMapOf<String, SecretKey>()
    private val blocked = mutableSetOf<String>()

    fun blockErase(id: String) { synchronized(records) { blocked.add(id) } }
    fun allowErase(id: String) { synchronized(records) { blocked.remove(id) } }

    fun forSource(id: String): SealingKeys = object : SealingKeys {
        override fun encryptionKey(): SecretKey = synchronized(records) {
            records.getOrPut(id) {
                SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
            }
        }

        override fun decryptionKey(): SecretKey? = synchronized(records) { records[id] }

        override fun erase() { synchronized(records) { if (id !in blocked) records.remove(id) } }
    }
}

/** Feed parsing, the gated fetch, sealed subscriptions, dedupe and filters, without a network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiscoveryFeedTest {
    @Test fun explicitIndexerPagesKeepWordsAndCredentialsEncodedAndRejectAmbiguousOptions() {
        val source = FeedSubscription("source", "Indexer", "https://p.example/1/api", 0,
            FeedSubscription.Kind.TORZNAB, "k/+ey")
        val page = IndexerPage(100, 8000)
        assertNull(page.adjacent(1))
        assertNull(page.adjacent(-2))
        assertNull(IndexerPage(1, null).adjacent(-1))
        assertNull(IndexerPage(0, null).adjacent(1))
        assertEquals(page, page.adjacent(-1)?.adjacent(1))
        assertEquals(source.searchUrl("q") + "&limit=50&offset=50&cat=8000",
            IndexerPage(1, 8000).adjacent(1)?.request(source, "q"))
        assertEquals("https://p.example/1/api?t=search&q=a%26cat%3D2&apikey=k%2F%2Bey&limit=50&offset=4950&cat=8000",
            page.request(source, "a&cat=2"))
        assertEquals(source.searchUrl("q") + "&limit=50&offset=0", IndexerPage(1, null).request(source, "q"))
        assertNull(page.request(source.copy(url = source.url + "?cat=2000"), "x"))
        assertNull(page.request(source.copy(apiKey = null), "x"))
        for (invalid in listOf(IndexerPage(0, null), IndexerPage(101, null), IndexerPage(1, 0), IndexerPage(1, 100000)))
            assertNull(invalid.request(source, "x"))
    }

    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hashA = "0123456789abcdef0123456789abcdef01234567"
    private val hashB = "89abcdef0123456789abcdef0123456789abcdef"

    private val rss = """<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:torrent="http://xmlns.ezrss.it/0.1/" xmlns:nyaa="https://nyaa.si/xmlns/nyaa">
        <channel><title>Public Linux ISOs</title>
          <item><title>Distro 1.0 x64 1080p</title><guid>g-1</guid>
            <link>magnet:?xt=urn:btih:$hashA&amp;dn=distro&amp;tr=https%3A%2F%2Ftracker.example%2Fannounce</link>
            <pubDate>Tue, 01 Dec 2026 10:00:00 +0000</pubDate><category>Software</category>
            <nyaa:size>1.5 GiB</nyaa:size></item>
          <item><title><![CDATA[Distro 0.9 <beta>]]></title><guid>g-2</guid>
            <enclosure url="https://files.example/d09.torrent?passkey=SECRET" type="application/x-bittorrent" length="12345"/>
            <torrent:infoHash>$hashB</torrent:infoHash><pubDate>Mon, 30 Nov 2026 10:00:00 +0000</pubDate></item>
          <item><title>Old insecure</title><guid>g-3</guid><link>http://files.example/old.torrent</link></item>
          <item><title>Page only</title><link>https://example.org/page</link></item>
          <item><link>magnet:?xt=urn:btih:$hashA</link></item>
        </channel></rss>""".trimIndent()

    private val atom = """<?xml version="1.0"?><feed xmlns="http://www.w3.org/2005/Atom"><title>Atom ISOs</title>
        <entry><title>Distro 1.0 x64 1080p (mirror)</title><id>urn:x:1</id><updated>2026-12-02T08:00:00Z</updated>
          <link rel="enclosure" type="application/x-bittorrent" href="https://mirror.example/d10.torrent"/>
          <link rel="alternate" href="magnet:?xt=urn:btih:${hashA.uppercase()}"/></entry>
        </feed>"""

    @Test fun queuedRequestCannotUseAuthorityFromAfterReenable() {
        val gate = DiscoveryGate(object : DiscoveryGate.Store {
            override fun read() = DiscoveryGate.Settings(enabled = true)
            override fun write(settings: DiscoveryGate.Settings) = true
        })
        val beforeOff = requireNotNull(gate.begin())
        gate.setEnabled(false)
        gate.setEnabled(true)
        val fetcher = DiscoveryFeedFetcher(
            gate, { error("A revoked request must not resolve an address") },
            TorrentLinkTransport { _, _, _ -> error("A revoked request must not reach transport") },
            { 0L }
        )

        assertSame(FeedFetch.Stopped, fetcher.refresh("https://feeds.example/rss", beforeOff))
    }

    @Test fun canceledForegroundRequestDoesNotFollowAnotherHop() {
        val gate = DiscoveryGate(object : DiscoveryGate.Store {
            override fun read() = DiscoveryGate.Settings(enabled = true)
            override fun write(settings: DiscoveryGate.Settings) = true
        })
        val ticket = requireNotNull(gate.begin())
        var active = true
        var requests = 0
        val publicIp = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val transport = TorrentLinkTransport { _, _, _ ->
            requests++
            active = false
            object : TorrentLinkHop {
                override val status = 302
                override val contentLength = -1L
                override fun header(name: String): String? = "/next"
                override fun body() = error("A redirect body must not be read")
                override fun close() {}
            }
        }
        val fetcher = DiscoveryFeedFetcher(gate, { listOf(publicIp) }, transport, { 0L })

        assertSame(FeedFetch.Stopped, fetcher.refresh("https://feeds.example/rss", ticket) { active })
        assertEquals(1, requests)
    }

    @Test fun rssItemsKeepTitlesSourcesHashesSizesAndDates() {
        val parsed = FeedParser.parse(rss.toByteArray()) as FeedParse.Parsed
        assertEquals("Public Linux ISOs", parsed.feedTitle)
        assertEquals("an item without a title is skipped", 4, parsed.entries.size)
        val a = parsed.entries[0]
        assertEquals("btih:$hashA", a.key); assertEquals(hashA, a.infoHash)
        assertTrue(a.magnet!!.startsWith("magnet:?xt=urn:btih:$hashA"))
        assertNull(a.torrentLink); assertEquals((1.5 * 1024 * 1024 * 1024).toLong(), a.sizeBytes)
        assertEquals(1796119200000L, a.publishedAtMillis); assertEquals("Software", a.category)
        val b = parsed.entries[1]
        assertEquals("Distro 0.9 <beta>", b.title); assertNull(b.magnet)
        assertEquals("https://files.example/d09.torrent?passkey=SECRET", b.torrentLink)
        assertEquals("btih:$hashB", b.key); assertEquals(12345L, b.sizeBytes)
        assertFalse("private links never appear in diagnostics", b.toString().contains("SECRET"))
        val c = parsed.entries[2]
        assertFalse(c.addable); assertTrue("http-only is named, never fetched", c.insecureLinkOnly)
        val d = parsed.entries[3]
        assertFalse(d.addable); assertFalse(d.insecureLinkOnly); assertEquals("link:https://example.org/page", d.key)
    }

    @Test fun legacyFeedEntriesDoNotInheritThePreviousEntriesTimeZoneOrParsePosition() {
        val dates = listOf(
            "Tue, 01 Dec 2026 02:00:00 PST",
            "Tue, 01 Dec 2026 12:00:00 +0200",
            "Tue, 01 Dec 2026 10:00:00 +0000 trailing",
            "01 Dec 2026 10:00:00 +0000",
            "Tue, 01 Dec 2026 10:00 +0000"
        )
        val items = dates.mapIndexed { index, date ->
            "<item><title>Release $index</title><pubDate>$date</pubDate></item>"
        }.joinToString("")
        val parsed = FeedParser.parse("<rss><channel>$items</channel></rss>".encodeToByteArray()) as FeedParse.Parsed
        val instant = java.time.Instant.parse("2026-12-01T10:00:00Z").toEpochMilli()
        assertEquals(listOf(instant, instant, null, instant, instant), parsed.entries.map { it.publishedAtMillis })
    }

    @Test fun atomEntriesAndBase32OrUppercaseHashesNormalize() {
        val parsed = FeedParser.parse(atom.toByteArray()) as FeedParse.Parsed
        val e = parsed.entries.single()
        assertEquals("btih:$hashA", e.key)
        assertEquals("https://mirror.example/d10.torrent", e.torrentLink)
        assertNotNull(e.magnet)
        assertEquals(1796198400000L, e.publishedAtMillis)
        // 32-character base32 btih equals the same 40-character hex hash.
        val base32 = "AERUKZ4JVPG66AJDIVTYTK6N54ASGRLH"
        assertEquals(hashA, FeedParser.normalizeHash(base32))
        assertNull(FeedParser.normalizeHash("not-a-hash"))
    }

    @Test fun conflictingMagnetIdentitiesCannotGroupOrOpenAddButValidEncodedIdentityCan() {
        val xml = """
            <rss xmlns:torznab="http://torznab.com/schemas/2015/feed"><channel>
            <item><title>Conflicting declaration</title><guid>reported</guid><infohash>$hashA</infohash>
                <link>magnet:?xt=urn:btih:$hashB</link>
                <enclosure url="https://files.example/a.torrent" type="application/x-bittorrent"/></item>
            <item><title>Conflicting links</title><guid>multiple</guid><magnetURI>magnet:?xt=urn:btih:$hashA</magnetURI>
                <link>magnet:?xt=urn:btih:$hashB</link></item>
            <item><title>Multiple exact topics</title><guid>topics</guid><infohash>$hashA</infohash>
                <link>magnet:?xt=urn:btih:$hashA&amp;xt=urn:btih:$hashB</link></item>
            <item><title>Repeated declarations</title><guid>repeated</guid>
                <infohash>$hashA</infohash><infohash>$hashB</infohash></item>
            <item><title>Mixed declarations</title><guid>mixed</guid><infohash>$hashA</infohash>
                <torznab:attr name="infohash" value="$hashB"/></item>
            <item><title>Repeated magnet fields</title><guid>magnet-fields</guid>
                <magnetURI>magnet:?xt=urn:btih:$hashA</magnetURI><magnetURI>magnet:?xt=urn:btih:$hashB</magnetURI></item>
            <item><title>Matching encoded identity</title><infohash>$hashA</infohash>
                <link>magnet:?xt=urn%3Abtih%3A${hashA.uppercase(java.util.Locale.ROOT)}</link></item>
            </channel></rss>
        """.trimIndent()
        val entries = (FeedParser.parse(xml.toByteArray()) as FeedParse.Parsed).entries
        assertEquals(listOf("id:reported", "id:multiple", "id:topics", "id:repeated", "id:mixed", "id:magnet-fields",
            "btih:$hashA"), entries.map { it.key })
        entries.dropLast(1).forEach {
            assertTrue(it.conflictingIdentity)
            assertFalse(it.addable)
            assertNull(it.infoHash)
        }
        with(entries.last()) {
            assertFalse(conflictingIdentity)
            assertTrue(addable)
            assertEquals(hashA, infoHash)
        }
    }

    @Test fun hostileOrWrongDocumentsAreRefusedWithoutExpansion() {
        val laughs = """<?xml version="1.0"?><!DOCTYPE rss [<!ENTITY a "aaaaaaaa"><!ENTITY b "&a;&a;&a;&a;">]>
            <rss><channel><item><title>&b;</title></item></channel></rss>"""
        assertEquals(FeedParse.Refused(FeedParser.DOCTYPE), FeedParser.parse(laughs.toByteArray()))
        val external = """<?xml version="1.0"?><!doctype rss SYSTEM "file:///etc/passwd"><rss/>"""
        assertEquals(FeedParse.Refused(FeedParser.DOCTYPE), FeedParser.parse(external.toByteArray()))
        assertEquals(FeedParse.Refused(FeedParser.NOT_A_FEED), FeedParser.parse("<html><body>hi</body></html>".toByteArray()))
        assertEquals(FeedParse.Refused(FeedParser.MALFORMED), FeedParser.parse("<rss><channel><item><title>x</wrong></item></channel></rss>".toByteArray()))
        assertEquals(FeedParse.Refused(FeedParser.TOO_LARGE), FeedParser.parse(ByteArray(FeedParser.MAX_BYTES + 1) { ' '.code.toByte() }))
    }

    @Test fun entryCountIsBounded() {
        val items = (1..FeedParser.MAX_ENTRIES + 20).joinToString("") { "<item><title>t$it</title><guid>$it</guid></item>" }
        val parsed = FeedParser.parse("<rss><channel>$items</channel></rss>".toByteArray()) as FeedParse.Parsed
        assertEquals(FeedParser.MAX_ENTRIES, parsed.entries.size); assertTrue(parsed.truncated)
    }

    @Test fun sizesParseAcrossCommonSpellings() {
        assertEquals(1234L * 1000, FeedParser.parseSize("1,234 KB"))
        assertEquals((1.5 * 1024 * 1024 * 1024).toLong(), FeedParser.parseSize("1,5 GiB"))
        assertEquals(700L * 1000 * 1000, FeedParser.parseSize("700 MB"))
        assertEquals(42L, FeedParser.parseSize("42"))
        assertNull(FeedParser.parseSize("large"))
    }

    private val torznab = """<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:torznab="http://torznab.com/schemas/2015/feed"><channel><title>Prowlarr</title>
          <item><title>Distro 1.0 x64</title><guid>p-1</guid>
            <link>https://prowlarr.example/1/download?apikey=KEY&amp;link=abc</link>
            <enclosure url="https://prowlarr.example/1/download?apikey=KEY&amp;link=abc" length="2000" type="application/x-bittorrent"/>
            <torznab:attr name="seeders" value="42"/><torznab:attr name="peers" value="50"/>
            <torznab:attr name="infohash" value="$hashA"/><torznab:attr name="size" value="3000"/></item>
          <item><title>Distro 1.0 mirror</title><guid>p-2</guid>
            <torznab:attr name="magneturl" value="magnet:?xt=urn:btih:$hashB&amp;dn=m"/>
            <torznab:attr name="seeders" value="7"/></item>
        </channel></rss>"""

    @Test fun torznabAttributesGiveSwarmCountsHashesAndMagnets() {
        val entries = (FeedParser.parse(torznab.toByteArray()) as FeedParse.Parsed).entries
        val a = entries[0]
        assertEquals("btih:$hashA", a.key); assertEquals(42, a.seeders); assertEquals(50, a.peers)
        assertEquals(3000L, a.sizeBytes); assertEquals("https://prowlarr.example/1/download?apikey=KEY&link=abc", a.torrentLink)
        val b = entries[1]
        assertEquals("magnet:?xt=urn:btih:$hashB&dn=m", b.magnet); assertEquals("btih:$hashB", b.key); assertEquals(7, b.seeders)
        // Indexer error documents: the untrusted description is never shown, the code picks the message.
        assertEquals(FeedParse.Refused(FeedParser.INDEXER_AUTH),
            FeedParser.parse("""<error code="100" description="Incorrect user credentials &lt;script&gt;"/>""".toByteArray()))
        assertEquals(FeedParse.Refused(FeedParser.INDEXER_ERROR), FeedParser.parse("""<error code="900" description="x"/>""".toByteArray()))
        val rows = DiscoveryResults.rows(listOf(FeedSubscription("i", "Prowlarr", "https://p.example/api", 0)),
            mapOf("i" to FeedRefreshState.Updated(null, entries, 0, false)), DiscoverSort.SEEDERS)
        assertEquals(listOf(42, 7), rows.map { it.entry.seeders })
    }

    @Test fun torznabSearchAddressEncodesTheQueryAndKeepsTheKeyScoped() {
        val feed = FeedSubscription("f", "Feed", "https://a.example/rss", 0)
        assertNull("a feed is never searched", feed.searchUrl("x"))
        val indexer = FeedSubscription("i", "Idx", "https://p.example/1/api", 0, FeedSubscription.Kind.TORZNAB, "k/+ey")
        assertEquals("https://p.example/1/api?t=search&q=distro%201.0%20%26%20more&apikey=k%2F%2Bey", indexer.searchUrl(" distro 1.0 & more "))
        assertEquals("https://p.example/api?x=1&t=search&q=a&apikey=k",
            indexer.copy(url = "https://p.example/api?x=1", apiKey = "k").searchUrl("a"))
        val query = requireNotNull(IndexerQuery.read(" x & y "))
        assertEquals(indexer.searchUrl(" x & y "), indexer.searchUrl(query))
        assertEquals(IndexerPage(2, 8000).request(indexer, " x & y "), IndexerPage(2, 8000).request(indexer, query))
        assertFalse(IndexerPage(2, 8000).supports(indexer.copy(apiKey = null)))
        assertNull(indexer.searchUrl("   ")); assertNull(indexer.searchUrl("q".repeat(FeedSubscription.MAX_QUERY + 1)))
        assertFalse(indexer.toString().contains("k/+ey"))
        assertFalse(FeedSubscription.validApiKey("has space")); assertTrue(FeedSubscription.validApiKey("abc123"))
    }

    // ---- gated fetch ----

    @Test fun arbitraryFeedTitlesAndItemIdsNeverEnterDiagnosticStrings() {
        val parsed = FeedParser.parse(("""
            <rss><channel><title>private-title</title><item>
            <title>private-item-name</title>
            <guid>https://fixture.example/?passkey=private-fixture</guid>
            </item></channel></rss>
        """).trimIndent().toByteArray()) as FeedParse.Parsed
        val entry = parsed.entries.single()
        assertTrue(entry.key.contains("private-fixture"))
        assertEquals("private-item-name", entry.title)
        val updated = FeedRefreshState.Updated(parsed.feedTitle, parsed.entries, 0, false)
        val listing = DiscoverListing(entry, "private-source-label", "fixture.example", updated, false, null,
            entry.reviewKey("private-source"))
        listOf(parsed, entry, updated, listing, DiscoverRow("fixture", listOf(listing))).forEach { value ->
            assertFalse(value.toString().contains("private-"))
        }
    }

    private val publicIp = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
    private class Hop(override val status: Int, val bytes: ByteArray = ByteArray(0),
        val headers: Map<String, String> = emptyMap(), override val contentLength: Long = -1) : TorrentLinkHop {
        override fun header(name: String) = headers[name]
        override fun body() = ByteArrayInputStream(bytes)
        override fun close() {}
    }
    private class MemoryGateStore(var settings: DiscoveryGate.Settings = DiscoveryGate.Settings()) : DiscoveryGate.Store {
        override fun read() = settings
        override fun write(settings: DiscoveryGate.Settings): Boolean { this.settings = settings; return true }
    }

    private fun fetcher(gate: DiscoveryGate, requests: MutableList<URI>, dns: (String) -> List<InetAddress> = { listOf(publicIp) },
                        reply: (URI) -> TorrentLinkHop) =
        DiscoveryFeedFetcher(gate, dns, TorrentLinkTransport { uri, _, _ -> requests += uri; reply(uri) }, { 1000L })

    @Test fun immutableSnapshotIsCheckedBeforeParsingEvenWhenTheFeedRedirects() {
        val gate = DiscoveryGate(MemoryGateStore())
        assertTrue(gate.setEnabled(true))
        val digest = io.github.gamesbyian.chunks.storage.sha256(atom.toByteArray())
        val link = "https://feeds.example/chunks-$digest.atom"
        val requests = mutableListOf<URI>()
        var body = atom
        var redirect: String? = null
        val f = fetcher(gate, requests) {
            val location = redirect
            redirect = null
            if (location != null) Hop(302, headers = mapOf("Location" to location)) else Hop(200, body.toByteArray())
        }
        assertTrue(f.refresh(link) is FeedFetch.Fetched)
        body = atom.replace("Atom ISOs", "Revised")
        val changed = FeedFetch.Refused(DiscoveryFeedFetcher.SNAPSHOT_CHANGED)
        assertEquals(changed, f.refresh("$link?key=SECRET"))
        assertEquals(changed, f.refresh(link.replace("chunks-", "%63hunks-")))
        redirect = "/ordinary"
        assertEquals(changed, f.refresh(link))
        redirect = link
        assertEquals(changed, f.refresh("https://feeds.example/latest"))
        requests.clear()
        redirect = "/chunks-${"f".repeat(64)}.atom"
        assertEquals(changed, f.refresh(link))
        assertEquals(1, requests.size)
        assertTrue(f.refresh("https://feeds.example/latest") is FeedFetch.Fetched)
    }

    @Test fun offMeansZeroRequestsAndOnReadsTheFeed() {
        val gate = DiscoveryGate(MemoryGateStore())
        val requests = mutableListOf<URI>()
        val f = fetcher(gate, requests) { Hop(200, rss.toByteArray()) }
        assertEquals(FeedFetch.Stopped, f.refresh("https://feeds.example/rss?key=SECRET"))
        assertTrue("Discovery off sends nothing", requests.isEmpty())
        assertTrue(gate.setEnabled(true))
        val fetched = f.refresh("https://feeds.example/rss?key=SECRET") as FeedFetch.Fetched
        assertEquals(4, fetched.parse.entries.size); assertEquals(1, requests.size)
    }

    @Test fun aSignedFeedKeepsItsHeadersOnTheExactOriginAndNeverFallsBack() {
        val gate = DiscoveryGate(MemoryGateStore()).also { it.setEnabled(true) }
        val dns = mutableListOf<String>()
        val sends = mutableListOf<Pair<URI, Map<String, String>>>()
        var otherOrigin = false
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = error("Unexpected anonymous read")
            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                headers: Map<String, String>): TorrentLinkHop {
                sends += uri to headers
                return if (uri.path == "/new") Hop(200, rss.toByteArray()) else
                    Hop(302, headers = mapOf("Location" to if (otherOrigin) "https://feed.example:8443/new" else "/new"))
            }
        }
        val f = DiscoveryFeedFetcher(gate, { host -> dns += host; listOf(publicIp) }, transport, { 1000L })
        val auth = DownloadSignIn("https://feed.example", DownloadSignIn.Kind.COOKIE, "feed-session", "fixture-value", 2000L)
        val source = FeedSubscription("private", "Private", "https://feed.example/old", 1,
            requiresSignIn = true, signIn = auth)
        fun read(sub: FeedSubscription) = f.refresh(sub.url, requireNotNull(gate.begin()), sub)
        assertTrue(read(source) is FeedFetch.Fetched)
        assertEquals(listOf("/old", "/new"), sends.map { it.first.path })
        assertTrue(sends.all { it.second == mapOf("Cookie" to "feed-session=fixture-value") })
        sends.clear(); dns.clear()
        otherOrigin = true
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.CROSS_SITE), read(source))
        assertEquals(1, sends.size)
        assertEquals(listOf("feed.example"), dns)
        sends.clear(); dns.clear()
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.SIGN_IN_REQUIRED), read(source.copy(signIn = null)))
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.SIGN_IN_REQUIRED), read(source.copy(url = "https://other.example/old")))
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.SIGN_IN_EXPIRED), read(source.copy(signIn = auth.copy(expiresAt = 1000L))))
        assertTrue(dns.isEmpty() && sends.isEmpty())
    }

    @Test fun feedSignInSealingRotationAndRevocationRetainExactAuthorityAcrossStoreReload() {
        val keys = TestKeys()
        val feedKeys = TestFeedSignInKeys()
        val store = FeedSubscriptionStore(context, keys, feedKeys::forSource)
        val auth = DownloadSignIn("https://feed.example", DownloadSignIn.Kind.HEADER, "Authorization", "Bearer feed-secret")
        val user = (store.add("Private", "https://feed.example/rss", signIn = auth) as FeedSubscriptionStore.Saved.Persisted).subscription
        val public = (store.add("Public", "https://feed.example/public") as FeedSubscriptionStore.Saved.Persisted).subscription
        // Discover reloads the saved roster before capturing source tickets.
        assertEquals(listOf(user, public), store.list())
        val publicTicket = requireNotNull(store.ticket(public))
        val oldTicket = requireNotNull(store.ticket(user))
        assertFalse(context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0).all.toString().contains("feed-secret"))
        val reopened = FeedSubscriptionStore(context, keys, feedKeys::forSource)
        assertEquals(auth, reopened.list().single { it.id == user.id }.signIn)
        assertNull(reopened.list().single { it.id == public.id }.signIn)
        val newAuth = auth.copy(value = "Bearer another-token")
        val rotated = (store.changeFeedSignIn(user, newAuth) as FeedSubscriptionStore.Saved.Persisted).subscription
        assertFalse(oldTicket.current)
        assertTrue(store.changeFeedSignIn(user, null) is FeedSubscriptionStore.Saved.Refused)
        val rotatedTicket = requireNotNull(store.ticket(rotated))
        assertTrue(store.changeFeedSignIn(rotated, null) is FeedSubscriptionStore.Saved.Persisted)
        val revoked = reopened.list().single { it.id == user.id }
        assertTrue(revoked.requiresSignIn)
        assertNull(revoked.signIn)
        assertFalse(rotatedTicket.current)
        assertTrue(publicTicket.current)
    }

    @Test fun savingAHeldRosterCannotConfirmRevocationWhenTheSealedCredentialStillExists() {
        val keys = TestKeys()
        val feedKeys = TestFeedSignInKeys()
        val store = FeedSubscriptionStore(context, keys, feedKeys::forSource)
        val auth = DownloadSignIn("https://feeds.example", DownloadSignIn.Kind.HEADER, "Authorization", "Bearer old-fixture")
        val saved = (store.add("Signed fixture", "https://feeds.example/private", signIn = auth)
            as FeedSubscriptionStore.Saved.Persisted).subscription
        assertEquals(listOf(saved), store.list())
        val oldTicket = requireNotNull(store.ticket(saved))
        feedKeys.blockErase(saved.id)
        assertEquals(FeedSubscriptionStore.Saved.Refused(FeedSubscriptionStore.SIGN_IN_CHANGE_UNCONFIRMED),
            store.changeFeedSignIn(saved, null))
        assertFalse(oldTicket.current)
        val reopened = FeedSubscriptionStore(context, keys, feedKeys::forSource)
        assertEquals(saved.copy(signIn = null), reopened.list().single())
        assertNotNull(feedKeys.forSource(saved.id).decryptionKey())
        assertFalse(reopened.remove(saved.id))
        assertEquals(saved.copy(signIn = null), reopened.list().single())
        feedKeys.allowErase(saved.id)
        assertTrue(reopened.remove(saved.id))
        assertNull(feedKeys.forSource(saved.id).decryptionKey())
        assertTrue(FeedSubscriptionStore(context, keys, feedKeys::forSource).list().isEmpty())
    }

    @Test fun coldAfterFailedStoreCommitKeepsSourcesAndCannotUseRevokedHeader() {
        val rosterKeys = TestKeys()
        val feedKeys = TestFeedSignInKeys()
        val good = FeedSubscriptionStore(context, rosterKeys, feedKeys::forSource)
        val auth = DownloadSignIn("https://feeds.example", DownloadSignIn.Kind.HEADER, "Authorization", "Bearer old-fixture")
        val untouched = (good.add("Other signed feed", "https://feeds.example/other", signIn = auth.copy(value = "Bearer other"))
            as FeedSubscriptionStore.Saved.Persisted).subscription
        val disk = context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0)
        val failing = object : android.content.SharedPreferences by disk {
            override fun edit(): android.content.SharedPreferences.Editor {
                val editor = disk.edit()
                return object : android.content.SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun remove(key: String?): android.content.SharedPreferences.Editor {
                        editor.remove(key)
                        return this
                    }
                    override fun commit(): Boolean = false
                }
            }
        }
        val fault = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String?, mode: Int) = failing
        }
        val gate = DiscoveryGate(MemoryGateStore()).also { it.setEnabled(true) }
        var dns = 0
        var sends = 0
        val unreachable = DiscoveryFeedFetcher(gate, { dns++; listOf(publicIp) }, object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop {
                sends++
                error("A held feed must not send an anonymous request")
            }

            override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                headers: Map<String, String>): TorrentLinkHop {
                sends++
                error("A held feed must not send a signed request")
            }
        }, { 1_000L })
        repeat(3) { number ->
            val saved = (good.add("Private fixture $number", "https://feeds.example/private-$number", signIn = auth)
                as FeedSubscriptionStore.Saved.Persisted).subscription
            val before = disk.getString(FeedSubscriptionStore.K_RECORD, null)
            val failingStore = FeedSubscriptionStore(fault, rosterKeys, feedKeys::forSource)
            assertEquals(saved, failingStore.list().single { it.id == saved.id })
            val oldTicket = requireNotNull(failingStore.ticket(saved))
            when (number) {
                0 -> assertTrue(failingStore.changeFeedSignIn(saved, null) is FeedSubscriptionStore.Saved.MemoryOnly)
                1 -> assertTrue(failingStore.changeFeedSignIn(saved, auth.copy(value = "Bearer replacement-fixture"))
                    is FeedSubscriptionStore.Saved.MemoryOnly)
                else -> assertFalse(failingStore.remove(saved.id))
            }
            assertFalse(oldTicket.current)
            assertEquals(before, disk.getString(FeedSubscriptionStore.K_RECORD, null))

            val fresh = FeedSubscriptionStore(context, rosterKeys, feedKeys::forSource).list()
            val held = fresh.single { it.id == saved.id }
            assertEquals(saved.copy(signIn = null), held)
            assertEquals(untouched, fresh.single { it.id == untouched.id })
            assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.SIGN_IN_REQUIRED),
                unreachable.refresh(held.url, requireNotNull(gate.begin()), held))
        }
        assertEquals(0, dns)
        assertEquals(0, sends)
    }

    @Test fun turningOffDuringAFetchDiscardsTheReplyAndStopsRedirects() {
        val gate = DiscoveryGate(MemoryGateStore()).also { it.setEnabled(true) }
        val requests = mutableListOf<URI>()
        val lateReply = fetcher(gate, requests) { gate.setEnabled(false); Hop(200, rss.toByteArray()) }
        assertEquals(FeedFetch.Stopped, lateReply.refresh("https://feeds.example/rss"))
        gate.setEnabled(true)
        val redirectThenOff = fetcher(gate, requests) {
            gate.setEnabled(false); Hop(302, headers = mapOf("Location" to "https://other.example/rss"))
        }
        requests.clear()
        assertEquals(FeedFetch.Stopped, redirectThenOff.refresh("https://feeds.example/rss"))
        assertEquals("no hop after Off", 1, requests.size)
        // Re-enabling makes a new authority: an earlier ticket stays invalid.
        val ticket = gate.also { it.setEnabled(true) }.begin()!!
        gate.setEnabled(false); gate.setEnabled(true)
        assertFalse(gate.stillAllowed(ticket))
    }

    @Test fun policyRefusalsMatchTheAddLinkRules() {
        val gate = DiscoveryGate(MemoryGateStore()).also { it.setEnabled(true) }
        val requests = mutableListOf<URI>()
        val private = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 1))
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.NOT_HTTPS), fetcher(gate, requests) { Hop(200) }.refresh("http://feeds.example/rss"))
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.CREDENTIALS), fetcher(gate, requests) { Hop(200) }.refresh("https://u:p@feeds.example/rss"))
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.LOCAL_NETWORK),
            fetcher(gate, requests, dns = { listOf(private) }) { Hop(200) }.refresh("https://router.example/rss"))
        assertTrue("refused before any request", requests.isEmpty())
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.DOWNGRADE), fetcher(gate, requests) {
            Hop(301, headers = mapOf("Location" to "http://feeds.example/rss")) }.refresh("https://feeds.example/rss"))
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.REFUSED), fetcher(gate, requests) { Hop(403) }.refresh("https://feeds.example/rss"))
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.BUSY), fetcher(gate, requests) { Hop(429) }.refresh("https://feeds.example/rss"))
        assertEquals(FeedFetch.Refused(FeedParser.TOO_LARGE), fetcher(gate, requests) {
            Hop(200, contentLength = FeedParser.MAX_BYTES + 1L) }.refresh("https://feeds.example/rss"))
        assertEquals(FeedFetch.Refused(FeedParser.NOT_A_FEED), fetcher(gate, requests) {
            Hop(200, "<html/>".toByteArray()) }.refresh("https://feeds.example/rss"))
    }

    @Test fun completeXmlCannotSettleATruncatedOrInconsistentFeedResponse() {
        val gate = DiscoveryGate(MemoryGateStore()).also { it.setEnabled(true) }
        val requests = mutableListOf<URI>()
        val bytes = rss.toByteArray()
        for (declared in listOf(bytes.size - 1L, bytes.size + 1L)) {
            val reader = fetcher(gate, requests) { Hop(200, bytes, contentLength = declared) }
            assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.UNEXPECTED), reader.refresh("https://feeds.example/rss"))
        }
        val reader = fetcher(gate, requests) { Hop(200, bytes, contentLength = bytes.size.toLong()) }
        assertTrue(reader.refresh("https://feeds.example/rss") is FeedFetch.Fetched)
    }

    // ---- sealed subscriptions ----

    private class TestKeys : SealingKeys {
        var secret: SecretKey? = SecretKeySpec(ByteArray(32) { (it * 3 + 1).toByte() }, "AES")
        var failSeal = false
        override fun encryptionKey(): SecretKey = if (failSeal) error("no keystore") else secret!!
        override fun decryptionKey(): SecretKey? = secret
        override fun erase() { secret = null }
    }

    @Before fun clean() {
        context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0).edit().clear().commit()
        context.getSharedPreferences("chunks_discovery_seen_v1", 0).edit().clear().commit()
    }

    @Test fun subscriptionsAreSealedSurviveRestartAndRefuseUnsafeAddresses() {
        val keys = TestKeys()
        val store = FeedSubscriptionStore(context, keys)
        val saved = store.add("ISOs", "https://feeds.example/rss?passkey=SECRET", now = 5) as FeedSubscriptionStore.Saved.Persisted
        assertEquals("feeds.example", saved.subscription.host)
        val raw = context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0).all.values.joinToString()
        assertFalse("passkey never stored in clear", raw.contains("SECRET") || raw.contains("feeds.example"))
        assertEquals(listOf(saved.subscription), FeedSubscriptionStore(context, keys).list())
        assertEquals(FeedSubscriptionStore.Saved.Refused(FeedSubscriptionStore.DUPLICATE),
            store.add("again", "https://feeds.example/rss?passkey=SECRET"))
        assertTrue(store.add("x", "http://feeds.example/rss") is FeedSubscriptionStore.Saved.Refused)
        assertEquals(FeedSubscriptionStore.Saved.Refused(DiscoveryFeedFetcher.CREDENTIALS), store.add("x", "https://a:b@feeds.example/rss"))
        assertTrue(store.remove(saved.subscription.id)); assertTrue(FeedSubscriptionStore(context, keys).list().isEmpty())
        // A lost key reads as nothing, never as a guess.
        store.add("ISOs", "https://feeds.example/rss")
        keys.erase(); assertTrue(FeedSubscriptionStore(context, keys).list().isEmpty())
    }

    @Test fun indexerKeysAreSealedAndRequired() {
        val keys = TestKeys()
        val store = FeedSubscriptionStore(context, keys)
        assertEquals(FeedSubscriptionStore.Saved.Refused(FeedSubscriptionStore.API_KEY),
            store.add("P", "https://p.example/api", kind = FeedSubscription.Kind.TORZNAB, apiKey = " "))
        val saved = store.add("P", "https://p.example/api", kind = FeedSubscription.Kind.TORZNAB, apiKey = "SECRETKEY")
            as FeedSubscriptionStore.Saved.Persisted
        val raw = context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0).all.values.joinToString()
        assertFalse(raw.contains("SECRETKEY"))
        val back = FeedSubscriptionStore(context, keys).list().single()
        assertEquals(saved.subscription, back); assertEquals(FeedSubscription.Kind.TORZNAB, back.kind); assertEquals("SECRETKEY", back.apiKey)
        // A feed never carries an API key, even if one is passed.
        val feed = store.add("F", "https://f.example/rss", apiKey = "ignored") as FeedSubscriptionStore.Saved.Persisted
        assertNull(feed.subscription.apiKey)
    }

    @Test fun keyRotationAndRemovalRevokeOnlyTheExactSourceAndNeverReviveOldTickets() {
        val store = FeedSubscriptionStore(context, TestKeys())
        val indexer = (store.add("INDEXER", "https://p.example/api",
            kind = FeedSubscription.Kind.TORZNAB, apiKey = "key1") as FeedSubscriptionStore.Saved.Persisted).subscription
        val feed = (store.add("FEED", "https://f.example/rss") as FeedSubscriptionStore.Saved.Persisted).subscription
        store.list()
        val first = requireNotNull(store.ticket(indexer))
        val unaffected = requireNotNull(store.ticket(feed))
        val entries = (FeedParser.parse(rss.toByteArray()) as FeedParse.Parsed).entries
        val cached = FeedRefreshState.Updated("Old roster", entries, 0, false, first)
        val retained = mapOf(indexer.id to FeedRefreshState.Failed("Earlier refusal", cached, first))
        val displayed = DiscoveryResults.rows(listOf(indexer), retained)
        assertTrue(displayed.isNotEmpty())
        assertTrue(displayed.all { it.authority === first })
        val second = (store.replaceApiKey(indexer.id, "key2") as FeedSubscriptionStore.Saved.Persisted).subscription
        val secondTicket = requireNotNull(store.ticket(second))
        assertFalse(first.current)
        assertNull(store.ticket(indexer))
        assertTrue(unaffected.current)
        assertTrue("A reopened screen cannot bind an older result to the new key",
            DiscoveryResults.rows(listOf(second), retained).isEmpty())
        assertNull("The previous refusal must not describe the new key",
            retained[indexer.id].fromCurrentSource(second))

        store.replaceApiKey(indexer.id, "key1")
        assertTrue(requireNotNull(store.ticket(indexer)).current)
        assertFalse(first.current)
        assertFalse(secondTicket.current)
        assertTrue("Restoring the same key must not restore its old authority",
            DiscoveryResults.rows(listOf(indexer), retained).isEmpty())
        assertTrue(store.remove(feed.id))
        assertFalse(unaffected.current)
        assertTrue(requireNotNull(store.ticket(indexer)).current)
    }

    @Test fun aKeyedSourceNeverFollowsARedirectToAnotherSite() {
        val gate = DiscoveryGate(MemoryGateStore()).apply { setEnabled(true) }
        val requests = mutableListOf<URI>()
        // The redirect keeps the query, as many servers do: the key must not reach the other site.
        val crossSite = fetcher(gate, requests) { uri ->
            if (uri.host == "idx.example") Hop(302, headers = mapOf("Location" to "https://cdn.other.example/api?" + uri.rawQuery))
            else Hop(200, rss.toByteArray())
        }
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.CROSS_SITE),
            crossSite.refresh("https://idx.example/api?t=search&q=x&apikey=SECRETKEY"))
        assertEquals("nothing sent to the other site", listOf("idx.example"), requests.map { it.host })
        assertFalse(DiscoveryFeedFetcher.CROSS_SITE.contains("SECRET"))
        // Another port on the same host is another origin too.
        requests.clear()
        val otherPort = fetcher(gate, requests) { uri ->
            if (uri.port == -1) Hop(301, headers = mapOf("Location" to "https://idx.example:8443/api?" + uri.rawQuery))
            else Hop(200, rss.toByteArray())
        }
        assertEquals(FeedFetch.Refused(DiscoveryFeedFetcher.CROSS_SITE), otherPort.refresh("https://idx.example/api?apikey=K"))
        assertEquals(1, requests.size)
        // Same origin is followed; a feed address without a query may move to a mirror.
        requests.clear()
        val sameSite = fetcher(gate, requests) { uri ->
            if (uri.path == "/old") Hop(301, headers = mapOf("Location" to "/new?" + uri.rawQuery)) else Hop(200, rss.toByteArray())
        }
        assertTrue(sameSite.refresh("https://idx.example/old?passkey=P") is FeedFetch.Fetched)
        requests.clear()
        val mirror = fetcher(gate, requests) { uri ->
            if (uri.host == "feeds.example") Hop(302, headers = mapOf("Location" to "https://mirror.example/rss")) else Hop(200, rss.toByteArray())
        }
        assertTrue(mirror.refresh("https://feeds.example/rss") is FeedFetch.Fetched)
        assertEquals(listOf("feeds.example", "mirror.example"), requests.map { it.host })
    }

    @Test fun anIndexerKeyIsReplacedOnThatSourceOnly() {
        val keys = TestKeys()
        val store = FeedSubscriptionStore(context, keys)
        val a = (store.add("A", "https://a.example/api", kind = FeedSubscription.Kind.TORZNAB, apiKey = "OLDKEY")
            as FeedSubscriptionStore.Saved.Persisted).subscription
        val b = (store.add("B", "https://b.example/api", kind = FeedSubscription.Kind.TORZNAB, apiKey = "BKEY")
            as FeedSubscriptionStore.Saved.Persisted).subscription
        val feed = (store.add("F", "https://f.example/rss") as FeedSubscriptionStore.Saved.Persisted).subscription
        assertEquals(FeedSubscriptionStore.Saved.Refused(FeedSubscriptionStore.API_KEY), store.replaceApiKey(a.id, "has space"))
        assertEquals("a feed has no key to replace", FeedSubscriptionStore.Saved.Refused(FeedSubscriptionStore.GONE),
            store.replaceApiKey(feed.id, "NEWKEY"))
        assertEquals(FeedSubscriptionStore.Saved.Refused(FeedSubscriptionStore.GONE), store.replaceApiKey("missing", "NEWKEY"))
        assertTrue(store.replaceApiKey(a.id, " NEWKEY ") is FeedSubscriptionStore.Saved.Persisted)
        val back = FeedSubscriptionStore(context, keys).list().associateBy { it.id }
        assertEquals("NEWKEY", back.getValue(a.id).apiKey)
        assertEquals("the other indexer keeps its own key", "BKEY", back.getValue(b.id).apiKey)
        assertNull(back.getValue(feed.id).apiKey)
        assertEquals(a.copy(apiKey = "NEWKEY"), back.getValue(a.id))
        val raw = context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0).all.values.joinToString()
        assertFalse(raw.contains("NEWKEY") || raw.contains("OLDKEY"))
    }

    @Test fun memoryOnlyKeyReplacementCannotAuthorizeAScheduledSearch() {
        val keys = TestKeys()
        val store = FeedSubscriptionStore(context, keys)
        val original = (store.add("A", "https://a.example/api", kind = FeedSubscription.Kind.TORZNAB, apiKey = "OLDKEY")
            as FeedSubscriptionStore.Saved.Persisted).subscription
        assertTrue(store.confirmedIndexer(store.list().single()))
        keys.failSeal = true
        assertTrue(store.replaceApiKey(original.id, "NEWKEY") is FeedSubscriptionStore.Saved.MemoryOnly)
        val replacement = store.list().single()
        assertEquals("NEWKEY", replacement.apiKey)
        assertFalse(store.confirmedIndexer(replacement))
        assertFalse(store.confirmedIndexer(original))
    }

    @Test fun unavailableKeystoreKeepsTheFeedOnlyInMemory() {
        val keys = TestKeys().apply { failSeal = true }
        val store = FeedSubscriptionStore(context, keys)
        assertTrue(store.add("ISOs", "https://feeds.example/rss") is FeedSubscriptionStore.Saved.MemoryOnly)
        assertEquals(1, store.list().size)
        assertTrue("nothing persisted", context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0).all.isEmpty())
    }

    @Test fun seenHistoryStoresDigestsOnlyAndClears() {
        val seen = DiscoverySeenStore(context)
        seen.markSeen(listOf("btih:$hashA"))
        assertTrue(DiscoverySeenStore(context).isSeen("btih:$hashA"))
        assertFalse(DiscoverySeenStore(context).isSeen("btih:$hashB"))
        val raw = context.getSharedPreferences("chunks_discovery_seen_v1", 0).all.values.joinToString()
        assertFalse(raw.contains(hashA))
        seen.clear(); assertFalse(DiscoverySeenStore(context).isSeen("btih:$hashA"))
    }

    // ---- results ----

    @Test fun resultsDedupeAcrossFeedsPreferAddableCopiesAndFilterExplainably() {
        val rssEntries = (FeedParser.parse(rss.toByteArray()) as FeedParse.Parsed).entries
        val atomEntries = (FeedParser.parse(atom.toByteArray()) as FeedParse.Parsed).entries
        val s1 = FeedSubscription("1", "Public", "https://a.example/rss", 0)
        val s2 = FeedSubscription("2", "Mirror", "https://b.example/rss", 0)
        val rows = DiscoveryResults.rows(listOf(s1, s2), mapOf(
            "1" to FeedRefreshState.Updated(null, rssEntries, 1, false),
            "2" to FeedRefreshState.Failed("down", FeedRefreshState.Updated(null, atomEntries, 1, false))))
        assertEquals("hash A appears once", 4, rows.size)
        val a = rows.single { it.entry.key == "btih:$hashA" }
        assertEquals(listOf("Public", "Mirror"), a.feedLabels)
        assertEquals(listOf(false, true), a.listings.map { it.earlier })
        assertEquals(listOf("Distro 1.0 x64 1080p", "Distro 1.0 x64 1080p (mirror)"), a.listings.map { it.entry.title })
        assertNotNull(a.entry.magnet)
        val f = DiscoveryFilter.parse("distro -beta")
        assertEquals(listOf("btih:$hashA"), rows.filter { f.matches(it.entry.title) }.map { it.entry.key })
        assertTrue(DiscoveryFilter.parse("  ").isEmpty)
    }

    @Test fun claimedHashesAndDifferentHybridTopicsDoNotGroupUnrelatedListings() {
        val v2 = "b".repeat(64)
        val subscriptions = listOf(
            FeedSubscription("one", "One", "https://one.example/rss", 0),
            FeedSubscription("two", "Two", "https://two.example/rss", 0))
        val states = subscriptions.associate { sub ->
            val hybrid = if (sub.id == "two") "&amp;xt=urn:btmh:1220$v2" else ""
            val xml = """<rss><channel>
                <item><title>Same Title</title><infoHash>$hashA</infoHash>
                <enclosure url="https://${sub.host}/one.torrent" type="application/x-bittorrent"/></item>
                <item><title>Same Title</title><link>magnet:?xt=urn:btih:$hashA$hybrid</link></item>
                </channel></rss>"""
            val parsed = FeedParser.parse(xml.toByteArray()) as FeedParse.Parsed
            sub.id to FeedRefreshState.Updated(null, parsed.entries, 1, false)
        }
        val rows = DiscoveryResults.rows(subscriptions, states)
        assertEquals(4, rows.size)
        assertEquals(4, rows.map { it.reviewKey }.distinct().size)
        assertTrue(rows.all { it.listings.size == 1 })
    }

    @Test fun oneItemWithConflictingHybridTopicsOffersNeitherCandidate() {
        val xml = """<rss><channel><item><title>Conflicting hybrid listing</title>
            <link>magnet:?xt=urn:btih:$hashA&amp;xt=urn:btmh:1220${"b".repeat(64)}</link>
            <guid>magnet:?xt=urn:btih:$hashA&amp;xt=urn:btmh:1220${"c".repeat(64)}</guid>
            <enclosure url="https://source.example/item.torrent" type="application/x-bittorrent"/>
            </item></channel></rss>"""
        val item = (FeedParser.parse(xml.toByteArray()) as FeedParse.Parsed).entries.single()
        assertTrue(item.conflictingIdentity)
        assertFalse(item.addable)
        assertNull(item.magnetIdentity)
    }

    @Test fun seederSortUsesTheListingThatSurvivesTheProviderFilter() {
        val first = FeedSubscription("one", "One", "https://one.example/rss", 0)
        val second = FeedSubscription("two", "Two", "https://two.example/rss", 0)
        fun entry(hash: String, seeders: Int) = FeedEntry("btih:$hash", "Sample", "magnet:?xt=urn:btih:$hash",
            null, hash, null, null, null, seeders = seeders)
        val rows = DiscoveryResults.rows(listOf(first, second), mapOf(
            first.id to FeedRefreshState.Updated(null, listOf(entry(hashA, 2)), 1, false),
            second.id to FeedRefreshState.Updated(null, listOf(entry(hashA, 90), entry(hashB, 50)), 2, false)),
            DiscoverSort.SEEDERS)
        assertEquals(listOf(hashB, hashA), rows.map { it.entry.infoHash })
        val (retained, _) = DiscoveryResults.filterRows(rows, DiscoveryFilter.parse("provider:two.example"), 3, DiscoverSort.SEEDERS) { false }
        assertEquals(listOf(hashA, hashB), retained.map { it.entry.infoHash })
        assertEquals(listOf(90, 50), retained.map { it.entry.seeders })
        assertTrue(retained.all { it.listings.single().host == "two.example" })
    }

    @Test fun providerIdsKeepSeparateRowsAndReviewHistory() {
        val subscriptions = listOf(
            FeedSubscription("first", "Feed A", "https://a.example/rss", 0),
            FeedSubscription("second", "Feed B", "https://b.example/rss", 0))
        val states = subscriptions.associate { sub ->
            val xml = "<rss><channel><item><title>${sub.label}</title><guid>234</guid></item></channel></rss>"
            val parsed = FeedParser.parse(xml.toByteArray()) as FeedParse.Parsed
            sub.id to FeedRefreshState.Updated(null, parsed.entries, 1, false)
        }
        val rows = DiscoveryResults.rows(subscriptions, states)
        assertEquals(listOf("Feed A", "Feed B"), rows.map { it.entry.title })
        assertEquals(listOf(listOf("Feed A"), listOf("Feed B")), rows.map { it.feedLabels })
        assertEquals(listOf("id:234"), rows.map { it.entry.key }.distinct())
        val seen = DiscoverySeenStore(context)
        seen.clear()
        seen.markSeen(listOf("id:234"))
        assertTrue(rows.none { seen.isSeen(it.reviewKey) })
        seen.markSeen(listOf(rows.first().reviewKey))
        assertEquals(listOf(true, false), rows.map { seen.isSeen(it.reviewKey) })
    }

    @Test fun savedFiltersAreSealedNormalizedBoundedAndTamperReadsEmpty() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        ctx.getSharedPreferences(DiscoverySavedFilterStore.PREFS, 0).edit().clear().commit()
        val keys = object : io.github.gamesbyian.chunks.SealingKeys {
            private val k = javax.crypto.spec.SecretKeySpec(ByteArray(32) { (it * 3).toByte() }, "AES")
            override fun encryptionKey(): javax.crypto.SecretKey = k
            override fun decryptionKey(): javax.crypto.SecretKey = k
            override fun erase() {}
        }
        val store = DiscoverySavedFilterStore(ctx, keys)
        assertEquals(DiscoverySavedFilterStore.Saved.Persisted, store.add("  ubuntu\t  -beta \u0000 "))
        assertEquals(listOf("ubuntu -beta"), DiscoverySavedFilterStore(ctx, keys).list())
        assertTrue(store.add("ubuntu   -beta") is DiscoverySavedFilterStore.Saved.Refused)
        assertTrue(store.add("  - ") is DiscoverySavedFilterStore.Saved.Refused)
        assertTrue(store.add("x".repeat(201)) is DiscoverySavedFilterStore.Saved.Refused)
        (1..19).forEach { assertEquals(DiscoverySavedFilterStore.Saved.Persisted, store.add("f$it")) }
        assertEquals(DiscoverySavedFilterStore.Saved.Refused(DiscoverySavedFilterStore.FULL), store.add("one more"))
        assertTrue(store.remove("f3")); assertEquals(19, store.list().size)
        val prefs = ctx.getSharedPreferences(DiscoverySavedFilterStore.PREFS, 0)
        assertTrue(prefs.all.values.none { it.toString().contains("ubuntu") })
        val packed = prefs.getString(DiscoverySavedFilterStore.K_RECORD, null)!!
        prefs.edit().putString(DiscoverySavedFilterStore.K_RECORD, packed.reversed()).commit()
        assertEquals(emptyList<String>(), DiscoverySavedFilterStore(ctx, keys).list())
    }

    @Test fun whatTheIndexerSaysAboutAListingIsReadShownAndFiltered() {
        fun entry(inner: String): FeedEntry {
            val xml = """<rss version="2.0" xmlns:torznab="http://torznab.com/schemas/2015/feed" xmlns:o="urn:other"><channel><item>
                <title>Open Film 1080p</title><guid>one</guid>$inner</item></channel></rss>"""
            return (FeedParser.parse(xml.toByteArray()) as FeedParse.Parsed).entries.single()
        }
        fun attr(name: String, value: String) = """<torznab:attr name="$name" value="$value"/>"""
        val free = entry("<files>12</files><grabs>3</grabs>" + attr("downloadvolumefactor", "0") + attr("uploadvolumefactor", "2") +
            attr("minimumratio", "1.50") + attr("minimumseedtime", "259200"))
        assertEquals(listOf("Freeleech", "Upload counts 200%", "12 files", "3 downloads", "Minimum ratio 1.5", "Minimum seeding 3 days"),
            free.terms.describe())
        assertEquals(listOf("Minimum seeding 91 min"), entry(attr("minimumseedtime", "5401") + attr("minimumratio", "0")).terms.describe())
        val plain = entry("")
        assertEquals(ListingTerms(), plain.terms)
        val ordinary = entry(attr("downloadvolumefactor", "1") + attr("uploadvolumefactor", "1.0"))
        assertTrue(ordinary.terms.describe().isEmpty())
        assertEquals("almost free is not free", 1, entry(attr("downloadvolumefactor", "0.004")).terms.downloadPercent)
        for (bad in listOf("-1", "", "free", "1e9", "NaN", "0,5", "9999999"))
            assertEquals(bad, ListingTerms(), entry(attr("downloadvolumefactor", bad) + attr("minimumratio", bad) + "<files>x</files>").terms)
        assertEquals("another vocabulary's element", null, entry("<o:files>9</o:files>").terms.files)

        fun hidden(filter: String, item: FeedEntry) = DiscoveryFilter.parse(filter).explain(item, 0)
        assertEquals(null, hidden("freeleech:yes minfiles:2 maxfiles:12 mingrabs:3", free))
        assertEquals("not freeleech", hidden("freeleech:yes", ordinary))
        assertEquals("the listing does not state its download cost", hidden("freeleech:yes", plain))
        assertEquals("excluded: freeleech", hidden("-freeleech:yes", free))
        assertEquals("not at most 11 files", hidden("maxfiles:11", free))
        assertEquals("the listing does not state its file count", hidden("maxfiles:11", plain))
        assertEquals("not at least 4 downloads", hidden("mingrabs:4", free))
        assertEquals(listOf("freeleech:maybe", "minfiles:0"), DiscoveryFilter.parse("freeleech:maybe minfiles:0").invalid)
    }
}
