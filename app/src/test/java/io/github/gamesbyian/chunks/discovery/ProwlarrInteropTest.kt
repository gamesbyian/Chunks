package io.github.gamesbyian.chunks.discovery

import java.net.HttpURLConnection
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
