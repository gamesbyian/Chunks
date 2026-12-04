package io.github.gamesbyian.chunks.discovery

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URI
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Feed parsing, the gated fetch, sealed subscriptions, dedupe and filters, without a network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiscoveryFeedTest {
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

    // ---- gated fetch ----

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
        assertNotNull(a.entry.magnet)
        val f = DiscoveryFilter.parse("distro -beta")
        assertEquals(listOf("btih:$hashA"), rows.filter { f.matches(it.entry.title) }.map { it.entry.key })
        assertTrue(DiscoveryFilter.parse("  ").isEmpty)
    }
}
