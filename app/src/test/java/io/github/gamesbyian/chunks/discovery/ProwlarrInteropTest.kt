package io.github.gamesbyian.chunks.discovery

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.SealingKeys
import java.net.HttpURLConnection
import java.net.URI
import java.net.InetAddress
import io.github.gamesbyian.chunks.TorrentLinkHop
import io.github.gamesbyian.chunks.TorrentLinkTransport
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P6 Prowlarr adapter against a real, disposable Prowlarr (tools/interop/start_prowlarr.sh) proxying a local Torznab
 * fixture: identity, indexer listing, a refused key, the Discovery switch, and a search through Prowlarr's own
 * per-indexer Torznab endpoint parsed by Discover's reader. Loopback HTTP stands in for the HTTPS transport only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProwlarrInteropTest {
    private val base = System.getenv("CHUNKS_INTEROP_PROWLARR_URL").orEmpty()
    private val key = System.getenv("CHUNKS_INTEROP_PROWLARR_KEY").orEmpty()

    private class Gate(var on: Boolean) : DiscoveryGate.Store {
        override fun read() = DiscoveryGate.Settings(enabled = on)
        override fun write(settings: DiscoveryGate.Settings): Boolean { on = settings.enabled; return true }
    }

    private class FixtureSealingKey : SealingKeys {
        private val fixture = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        override fun encryptionKey(): SecretKey = fixture
        override fun decryptionKey(): SecretKey = fixture
        override fun erase() {}
    }

    private val requests = ArrayList<String>()
    private val http = ServiceHttp { uri, headers ->
        requests += uri.path
        val connection = uri.toURL().openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        headers.forEach { (n, v) -> connection.setRequestProperty(n, v) }
        try {
            val code = connection.responseCode
            code to ((if (code < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes() } ?: ByteArray(0))
        } finally { connection.disconnect() }
    }

    @Test fun aRealProwlarrListsItsTorrentIndexersAndProxiesTorznabSearch() {
        assumeTrue("Only with a configured disposable Prowlarr", base.isNotEmpty() && key.isNotEmpty())
        val on = DiscoveryGate(Gate(true))
        val client = ProwlarrClient(on, http, allowHttpForInterop = true)

        val connected = client.check(base, key) as ProwlarrCheck.Connected
        assertTrue(connected.version, connected.version.isNotEmpty())
        val fixture = connected.indexers.single { it.name == "Fixture Torznab" }
        assertEquals("torrent", fixture.protocol)
        assertTrue(fixture.enabled)
        assertEquals(null, fixture.unsupported)
        assertEquals("only Prowlarr's read endpoints were used", listOf("/api/v1/system/status", "/api/v1/indexer"), requests)

        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.KEY_REFUSED), client.check(base, "wrongkey0000"))

        requests.clear()
        assertEquals(ProwlarrCheck.Stopped, ProwlarrClient(DiscoveryGate(Gate(false)), http, allowHttpForInterop = true).check(base, key))
        assertTrue("Discovery off: no request at all", requests.isEmpty())

        val root = ProwlarrClient.normalBase(base, allowHttp = true)!!
        val search = FeedSubscription("p", "Fixture · Prowlarr", ProwlarrClient.torznabUrl(root, fixture), 0,
            FeedSubscription.Kind.TORZNAB, key).searchUrl("ubuntu")!!
        val (code, body) = http.get(URI(search), emptyMap())
        assertEquals(200, code)
        val parsed = FeedParser.parse(body) as FeedParse.Parsed
        val entry = parsed.entries.single()
        assertEquals("Fixture Linux ubuntu ISO", entry.title)
        assertEquals(12, entry.seeders)
        assertEquals("c".repeat(40), entry.infoHash)
        assertFalse("Prowlarr's key-bearing link is never printed", entry.toString().contains(key))
        val (refusedCode, _) = http.get(URI(FeedSubscription("p", "x", ProwlarrClient.torznabUrl(root, fixture), 0,
            FeedSubscription.Kind.TORZNAB, "wrongkey0000").searchUrl("ubuntu")!!), emptyMap())
        assertEquals(401, refusedCode)
        println("CHUNKS_PROWLARR_INTEROP: version=${connected.version} indexers=${connected.indexers.size} " +
            "fixture_id=${fixture.id} search_entries=${parsed.entries.size} seeders=${entry.seeders} wrong_key=401 discovery_off_requests=0")
    }

    @Test fun aSavedSignInRechecksTheRealProwlarrOnlyAfterExplicitSelection() {
        assumeTrue("Only with a configured disposable Prowlarr", base.isNotEmpty() && key.isNotEmpty())
        val loopback = URI(base)
        require(loopback.host in setOf("127.0.0.1", "localhost", "[::1]"))
        val reviewedRoot = URI("https://prowlarr.interop.example")
        // Substitute only the network hop for the disposable loopback service. The client and
        // saved source still validate the same exact HTTPS origin used in the UI.
        val fixtureHttp = ServiceHttp { uri, headers ->
            require(uri.scheme == reviewedRoot.scheme && uri.host == reviewedRoot.host &&
                uri.port == reviewedRoot.port && uri.rawUserInfo == null)
            val local = URI(loopback.scheme, null, loopback.host, loopback.port, uri.path, uri.query, null)
            // Model a TLS-terminating reverse proxy. Prowlarr generates its own download
            // URL from these headers. Never rewrite a returned link or print its API key.
            http.get(local, headers + mapOf("X-Forwarded-Proto" to "https", "X-Forwarded-Host" to reviewedRoot.host))
        }
        val gate = DiscoveryGate(Gate(true))
        val client = ProwlarrClient(gate, fixtureHttp)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sourceKeys = TestFeedSignInKeys()
        val store = FeedSubscriptionStore(context, FixtureSealingKey(), sourceKeys::forSource)
        val direct = client.check(reviewedRoot.toString(), key) as ProwlarrCheck.Connected
        val indexer = direct.indexers.single { it.name == "Fixture Torznab" }
        assertEquals(listOf(indexer.name), direct.saveSelected(store, setOf(indexer.id), 1L)?.added)

        requests.clear()
        val reopened = FeedSubscriptionStore(context, FixtureSealingKey(), sourceKeys::forSource)
        val source = reopened.list().single()
        val ticket = requireNotNull(reopened.ticket(source))
        assertEquals(reviewedRoot.toString(), source.prowlarrBase)
        assertTrue(requests.isEmpty())
        val checked = client.checkSaved(ticket) as ProwlarrCheck.Connected
        assertEquals(listOf("/api/v1/system/status", "/api/v1/indexer"), requests)
        assertEquals(listOf(indexer.name), checked.saveSelected(reopened, setOf(indexer.id), 2L)?.alreadyThere)
        assertEquals(source, reopened.list().single())

        // Use the actual scheduled worker and persisted source. Only substitute the loopback network hop.
        val watch = DiscoveryWatchStore(context)
        val query = "chunkswatch" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val saved = DiscoverySavedFilterStore(context, FixtureSealingKey(), DiscoverySavedFilterStore.SEARCH_PREFS, "search")
        assertEquals(DiscoverySavedFilterStore.Saved.Persisted, saved.add(query))
        assertTrue(DiscoveryRuntime.gate(context).setEnabled(true))
        assertTrue(watch.setSearchWatch(source.id, DiscoveryWatchPolicy.filterIdentity(query)) { ticket.current })
        val expected = URI(requireNotNull(source.searchUrl(query)))
        val transport = TorrentLinkTransport { uri, _, _ ->
            assertTrue("Exact saved search and sign-in", uri == expected)
            val (code, bytes) = fixtureHttp.get(uri, emptyMap())
            object : TorrentLinkHop {
                override val status = code
                override val contentLength = bytes.size.toLong()
                override fun header(name: String): String? = null
                override fun body() = bytes.inputStream()
                override fun close() = Unit
            }
        }
        val notices = mutableListOf<Int>()
        var now = System.currentTimeMillis()
        val interval = DiscoveryWatchPolicy.DEFAULT_INTERVAL_MINUTES * 60_000L
        fun background() = DiscoveryWatch.runOnce(context, now = now, sourceStore = reopened, savedSearches = saved::confirmed,
            notifier = { notices.add(it) },
            fetcher = { enabled ->
                DiscoveryFeedFetcher(enabled, { listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) },
                    transport, { now })
            })
        requests.clear()
        assertEquals(0, background())
        assertTrue(requests.isEmpty())
        assertTrue(watch.setWatchSchedule(true, DiscoveryWatchPolicy.DEFAULT_INTERVAL_MINUTES))
        assertEquals(0, background())
        assertEquals(listOf(expected.path), requests)
        val first = requireNotNull(DiscoveryResults.watchedSearches[source.id])
        assertEquals(DiscoveryWatchPolicy.filterIdentity(query), first.queryId)
        assertEquals("Fixture Linux $query ISO", first.update.entries.single().title)
        assertEquals("c".repeat(40), first.update.entries.single().infoHash)
        assertTrue(notices.isEmpty())
        assertTrue(first.update.watchMatches.isEmpty())
        assertTrue(first.update.authority === ticket)
        // Keep the same saved query and account. The fixture now publishes a new torrent.
        now += interval
        assertEquals(1, background())
        assertEquals(listOf(1), notices)
        fun latest() = requireNotNull(DiscoveryResults.watchedSearches[source.id]).update
        val arrival = latest().entries.single()
        assertEquals("d".repeat(40), arrival.infoHash)
        val visible = mapOf(source.id to latest())
        val row = DiscoveryResults.rows(listOf(source), visible).single()
        assertTrue(row.preferred.watchMatch)
        assertTrue(row.authority === ticket)
        val link = URI(requireNotNull(row.entry.torrentLink))
        assertTrue(link.scheme == "https" && link.host == reviewedRoot.host)
        assertFalse(row.toString().contains(key))
        assertEquals(setOf(0), latest().watchMatches)
        DiscoveryResults.clear()
        now += interval
        assertEquals(0, background())
        // Prowlarr rotates its opaque download URL even for the same torrent. Never
        // transfer the old alert label to a different offer. The fresh row is still reviewable.
        val refreshed = DiscoveryResults.rows(listOf(source), mapOf(source.id to latest())).single()
        assertEquals(arrival.infoHash, refreshed.entry.infoHash)
        assertTrue(refreshed.entry.addable)
        assertTrue(refreshed.entry.torrentLink != arrival.torrentLink)
        assertFalse(refreshed.preferred.watchMatch)
        assertTrue(refreshed.authority === ticket)
        DiscoverySeenStore(context).markSeen(listOf(arrival.reviewKey(source.id)))
        now += interval
        assertEquals(0, background())
        assertTrue(latest().watchMatches.isEmpty())
        assertTrue(watch.states().getValue(source.id).pending.isEmpty())
        assertEquals(listOf(1), notices)
        assertTrue(watch.replaceIndexerKey(reopened, source, "invalid-interop-key") is FeedSubscriptionStore.Saved.Persisted)
        assertFalse(ticket.current)
        assertTrue(DiscoveryResults.rows(listOf(source), visible).isEmpty())
        assertFalse(watch.settings().searches.containsKey(source.id))
        assertFalse(watch.states().containsKey(source.id))
        now += interval
        requests.clear()
        assertEquals(0, background())
        assertTrue(requests.isEmpty())
        DiscoveryResults.clear()
        assertTrue(DiscoveryRuntime.gate(context).setEnabled(false))
        requests.clear()
        assertEquals(listOf(1), notices)
        assertNull(checked.saveSelected(reopened, setOf(indexer.id), 3L))
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.SOURCE_CHANGED), client.checkSaved(ticket))
        assertTrue(requests.isEmpty())
        val current = requireNotNull(reopened.ticket(reopened.list().single()))
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.KEY_REFUSED), client.checkSaved(current))
        assertEquals(listOf("/api/v1/system/status"), requests)
        println("CHUNKS_PROWLARR_SAVED_INTEROP: reopen_requests=0 review_requests=2 revoked_requests=0 rejected_key_requests=1")
    }
}
