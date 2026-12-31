package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.media.*
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import io.github.gamesbyian.chunks.discovery.*
import java.io.File
import java.net.URI
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebTrafficTest {
    @Test fun theSameRouteReusesParsingButALeaseStillReopensTheStoredRecord() {
        val context = RuntimeEnvironment.getApplication()
        WebTraffic.initialize(context)
        val route = WebTraffic.LINKS
        val before = route.raw()
        val setting = "127.0.0.1:8081\nmonitor.example=93.184.216.34"
        val changed = setting.replace("8081", "8082")
        assertTrue(route.save(before, setting))
        val record = File(context.noBackupFilesDir, "web-route-LINKS")
        try {
            val direct = route.lease()
            val inherited = WebTraffic.MONIT.lease()
            val parsed = requireNotNull(direct.route())
            assertSame(parsed, direct.route())
            assertSame(parsed, inherited.route())
            assertSame(parsed, parsed.forHost("monitor.example"))

            record.writeBytes(ByteArray(8192 * 4 + 1))
            assertThrows(UnknownHostException::class.java) { inherited.route() }
            record.writeText(setting)
            assertTrue(route.save(setting, changed))
            assertFalse(inherited.current())
            assertThrows(UnknownHostException::class.java) { inherited.route() }
            assertEquals(8082, WebTraffic.MONIT.lease().route()?.endpoint?.port)
        } finally {
            record.writeText(changed)
            assertTrue(route.save(changed, before))
        }
    }

    @Test fun routeChangeRevokesBothTheCapturedResolverAndTheTransport() {
        WebTraffic.initialize(RuntimeEnvironment.getApplication())
        val traffic = WebTraffic.DISCOVERY
        val before = traffic.raw()
        val route = "127.0.0.1:1081\nfeeds.example=93.184.216.34"
        val updated = route.replace("1081", "1082")
        assertTrue(traffic.save(before, route))
        try {
            val reviewed = traffic.lease()
            val paired = defaultTorrentLinkRoute(traffic, HomeServices.Use.SOURCES, reviewed = reviewed)
            val uri = URI("https://feeds.example/read")
            val pins = paired.resolve(uri.host)
            assertEquals("93.184.216.34", pins.single().hostAddress)
            assertTrue(traffic.save(route, updated))
            assertThrows(UnknownHostException::class.java) { paired.resolve(uri.host) }
            val refused = assertThrows(TorrentLinkTransportRefusal::class.java) {
                paired.transport.get(uri, pins, 1_000)
            }
            assertEquals(SOURCE_AUTHORITY_CHANGED, refused.message)
            // Building the transport after review loses authority must not adopt the replacement route.
            val late = defaultTorrentLinkRoute(traffic, HomeServices.Use.SOURCES, reviewed = reviewed)
            assertThrows(UnknownHostException::class.java) { late.resolve(uri.host) }
            assertEquals(SOURCE_AUTHORITY_CHANGED, assertThrows(TorrentLinkTransportRefusal::class.java) {
                late.transport.get(uri, pins, 1_000)
            }.message)
            assertThrows(IllegalArgumentException::class.java) {
                defaultTorrentLinkRoute(WebTraffic.DAV_QUOTA, reviewed = reviewed)
            }
        } finally {
            assertTrue(traffic.save(traffic.raw(), before))
        }
    }

    @Test fun noDirectDnsAfterEnrollmentRevocationOrTruncation() {
        val app = RuntimeEnvironment.getApplication()
        WebTraffic.initialize(app)
        val feeds = WebTraffic.DISCOVERY
        val old = feeds.lease()
        val config = "127.0.0.1:1081\nfeeds.example=93.184.216.34"
        assertTrue(feeds.save("", config))
        try {
            val scoped = feeds.lease()
            val resolve = scoped.resolver { error("Direct DNS") }
            assertThrows(UnknownHostException::class.java) { old.resolver { error("Direct DNS") }("feeds.example") }
            assertEquals("93.184.216.34", resolve("feeds.example").single().hostAddress)
            assertThrows(UnknownHostException::class.java) { resolve("other.example") }
            assertNull(WebTraffic.LINKS.lease().route())
            assertNull(WebTraffic.MEDIA.lease().route())
            assertTrue(feeds.save(config, ""))
            assertThrows(UnknownHostException::class.java) { resolve("feeds.example") }
            File(app.noBackupFilesDir, "web-route-DISCOVERY").writeText("")
            assertThrows(UnknownHostException::class.java) { feeds.lease().resolver { error("Direct DNS") }("feeds.example") }
        } finally {
            File(app.noBackupFilesDir, "web-route-DISCOVERY").delete()
        }
    }

    @Test fun oldRequirementsSurviveUpgradeOverrideAndRemovalWithoutDirectDns() {
        val app = RuntimeEnvironment.getApplication()
        WebTraffic.initialize(app)
        val parent = "127.0.0.1:1081\nfirst.example=93.184.216.34"
        val own = "127.0.0.1:1082\nsecond.example=93.184.216.35"
        for (group in listOf(WebTraffic.DAV_RELAY, WebTraffic.DAV_ATOM, WebTraffic.DAV_QUOTA, WebTraffic.WATCH_FEEDS, WebTraffic.WATCH_INDEXERS, WebTraffic.INTAKE_FEEDS,
                WebTraffic.HOSTED_ATOM, WebTraffic.PROWLARR, WebTraffic.PUBLISHING, WebTraffic.WEBHOOKS, WebTraffic.PLEX,
                WebTraffic.INDEXERS, WebTraffic.INTAKE, WebTraffic.MONIT, WebTraffic.SONARR, WebTraffic.RADARR, WebTraffic.ARTWORK)) {
            val base = requireNotNull(group.parent)
            val before = group.lease()
            assertTrue(base.save("", parent))
            try {
                assertThrows(UnknownHostException::class.java) { before.route() }
                val existing = group.lease()
                assertEquals(1081, existing.route()!!.endpoint.port)
                assertThrows(UnknownHostException::class.java) { existing.resolver { error("DNS leak") }("second.example") }
                assertTrue(group.save("", own))
                assertThrows(UnknownHostException::class.java) { existing.route() }
                assertEquals(1082, group.lease().route()!!.endpoint.port)
                assertEquals(1081, base.lease().route()!!.endpoint.port)
                assertThrows(UnknownHostException::class.java) { group.lease().resolver { error("DNS leak") }("first.example") }
                assertTrue(group.save(own, ""))
                assertEquals(1081, group.lease().route()!!.endpoint.port)
                File(app.noBackupFilesDir, "web-route-${group.name}").writeText("bad")
                assertThrows(UnknownHostException::class.java) { group.lease().resolver { error("DNS leak") }("first.example") }
            } finally {
                File(app.noBackupFilesDir, "web-route-${group.name}").delete()
                assertTrue(base.save(parent, ""))
            }
        }
    }

    @Test fun torznabUsesOnlyItsOwnNumericTunnelEvenWhenTheFeedRouteCannotResolveThatHost() {
        WebTraffic.initialize(RuntimeEnvironment.getApplication())
        val gate = DiscoveryGate(object : DiscoveryGate.Store {
            override fun read() = DiscoveryGate.Settings(enabled = true)
            override fun write(settings: DiscoveryGate.Settings) = true
        })
        val sub = FeedSubscription("index", "Index", "https://index.example/api", 1L,
            FeedSubscription.Kind.TORZNAB, "fixture-secret")
        val url = requireNotNull(sub.searchUrl("sample"))
        val feed = "127.0.0.1:1081\nfeed.example=93.184.216.35"
        assertTrue(WebTraffic.DISCOVERY.save("", feed))
        try {
            deniedTunnel(WebTraffic.INDEXERS) {
                val fetcher = DiscoveryFeedFetcher(gate)
                assertTrue(fetcher.refresh(url) is FeedFetch.Refused)
                assertTrue(fetcher.refresh(url, requireNotNull(gate.begin()), sub) is FeedFetch.Refused)
            }
        } finally { assertTrue(WebTraffic.DISCOVERY.save(feed, "")) }
    }

    @Test fun twoDiscoveryHostsAtOneAddressUseDifferentTunnelsAndNeverFallBack() {
        val gate = DiscoveryGate(object : DiscoveryGate.Store {
            override fun read() = DiscoveryGate.Settings(enabled = true)
            override fun write(settings: DiscoveryGate.Settings) = true
        })
        val group = WebTraffic.DISCOVERY
        WebTraffic.initialize(RuntimeEnvironment.getApplication())
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        java.net.ServerSocket(0, 2, loopback).use { first ->
            java.net.ServerSocket(0, 2, loopback).use { second ->
                val config = "127.0.0.1:${first.localPort}\nfeed.example=93.184.216.34\n" +
                    "index.example=93.184.216.34 via 127.0.0.1:${second.localPort}"
                assertThrows(IllegalArgumentException::class.java) { WebTraffic.MEDIA.parse(config) }
                assertThrows(IllegalArgumentException::class.java) { group.parse(config + " via 127.0.0.1:80") }
                assertEquals("SOCKS5", group.parse(config.replace(" via ", " via socks5://")).forHost("index.example").protocol)
                assertTrue(group.save("", config))
                try {
                    val fetcher = DiscoveryFeedFetcher(gate)
                    for ((host, server) in listOf("feed.example" to first, "index.example" to second)) {
                        server.soTimeout = 5000
                        val witness = java.util.concurrent.FutureTask {
                            server.accept().use { socket ->
                                socket.soTimeout = 5000
                                val reader = socket.getInputStream().bufferedReader()
                                val request = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                                socket.getOutputStream().write("HTTP/1.1 407 Denied\r\n\r\n".toByteArray())
                                request
                            }
                        }
                        Thread(witness).start()
                        assertTrue(fetcher.refresh("https://$host/rss?token=fixture") is FeedFetch.Refused)
                        assertEquals(listOf("CONNECT 93.184.216.34:443 HTTP/1.1", "Host: 93.184.216.34:443"),
                            witness.get(6, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    val accepted = java.util.concurrent.FutureTask {
                        second.accept().use { socket ->
                            socket.soTimeout = 5000
                            val reader = socket.getInputStream().bufferedReader()
                            val request = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                            socket.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                            request
                        }
                    }
                    Thread(accepted).start()
                    requireNotNull(WebTraffic.WATCH_FEEDS.lease().route()).forHost("INDEX.example").probe()
                    assertEquals("CONNECT 93.184.216.34:443 HTTP/1.1", accepted.get(6, java.util.concurrent.TimeUnit.SECONDS).first())
                    first.soTimeout = 300
                    assertThrows(java.net.SocketTimeoutException::class.java) { first.accept().close() }
                } finally { assertTrue(group.save(config, "")) }
            }
        }
    }

    @Test fun scheduledSourcesAndAnonymousAtomUseSeparateProductionRoutes() {
        val gate = DiscoveryGate(object : DiscoveryGate.Store {
            override fun read() = DiscoveryGate.Settings(enabled = true)
            override fun write(settings: DiscoveryGate.Settings) = true
        })
        val feed = "https://index.example/feed.atom"
        deniedTunnel(WebTraffic.WATCH_FEEDS) {
            assertTrue(DiscoveryFeedFetcher.watch(gate).refresh(feed) is FeedFetch.Refused)
        }
        deniedTunnel(WebTraffic.INTAKE_FEEDS) {
            assertTrue(DiscoveryFeedFetcher.intake(gate).refresh(feed) is FeedFetch.Refused)
        }
        deniedTunnel(WebTraffic.WATCH_INDEXERS) {
            val sub = FeedSubscription("index", "Index", "https://index.example/api", 1L,
                FeedSubscription.Kind.TORZNAB, "fixture-secret")
            assertTrue(DiscoveryFeedFetcher.watch(gate).refresh(requireNotNull(sub.searchUrl("sample")),
                requireNotNull(gate.begin()), sub) is FeedFetch.Refused)
        }
        deniedTunnel(WebTraffic.HOSTED_ATOM) {
            assertThrows(java.io.IOException::class.java) {
                io.github.gamesbyian.chunks.create.HostedAtom().inspect(feed, byteArrayOf(1)) { true }
            }
        }
    }

    @Test fun automaticIntakeAndMonitUseTheirOwnTunnelsEvenWhenLinksAreDirect() {
        assertNull(WebTraffic.LINKS.lease().route())
        deniedTunnel(WebTraffic.MONIT) {
            assertThrows(java.io.IOException::class.java) {
                MonitStatus().read("https://index.example", "fixture", "user", "private") { true }
            }
        }
        deniedTunnel(WebTraffic.INTAKE) {
            val refused = kotlinx.coroutines.runBlocking {
                FeedAutoIntake.fetchTorrentLink("https://index.example/file.torrent", { true }, DownloadSignInSource.NONE)
            }
            assertTrue(refused is TorrentLinkResult.Refused)
        }
    }

    @Test fun managersAndArtworkHaveSeparateProductionTunnels() {
        for ((route, kind) in listOf(WebTraffic.SONARR to MediaManagerKind.SONARR, WebTraffic.RADARR to MediaManagerKind.RADARR)) {
            deniedTunnel(route) {
                val result = kotlinx.coroutines.runBlocking {
                    MediaManagerConnectionCheck(kind).read("https://index.example", "a".repeat(32))
                }
                assertEquals(MediaManagerCheckResult.Refused.REACHABILITY, result)
            }
        }
        deniedTunnel(WebTraffic.ARTWORK) {
            assertNull(WebTraffic.MEDIA.lease().route())
            assertThrows(MediaHttpException::class.java) {
                UrlConnectionMediaHttp(artwork = true).get("https://index.example/cover",
                    io.github.gamesbyian.chunks.media.artwork.UserImageUrlPolicy.hostPolicy())
            }
        }
    }

    @Test fun independentMetadataRoutesSendOnlyNumericConnectEvenForGraphql() {
        val groups = mapOf("api.themoviedb.org" to WebTraffic.TMDB, "api.tvmaze.com" to WebTraffic.TVMAZE,
            "query.wikidata.org" to WebTraffic.WIKIDATA, "commons.wikimedia.org" to WebTraffic.WIKIDATA,
            "graphql.anilist.co" to WebTraffic.ANILIST, "openlibrary.org" to WebTraffic.OPENLIBRARY,
            "musicbrainz.org" to WebTraffic.MUSICBRAINZ, "coverartarchive.org" to WebTraffic.MUSICBRAINZ)
        for ((host, group) in groups) {
            assertEquals(WebTraffic.ARTWORK, io.github.gamesbyian.chunks.media.mediaRoute(host, true))
            assertEquals(group, io.github.gamesbyian.chunks.media.mediaRoute(host.uppercase() + ".", false))
            assertEquals(WebTraffic.MEDIA, io.github.gamesbyian.chunks.media.mediaRoute("$host.example", false))
            deniedTunnel(group, host) {
                assertNull(WebTraffic.MEDIA.lease().route())
                val policy = io.github.gamesbyian.chunks.media.mediaHostPolicy(listOf(host))
                val http = UrlConnectionMediaHttp()
                assertThrows(MediaHttpException::class.java) {
                    if (group == WebTraffic.ANILIST) http.postJson("https://$host", policy, "{}")
                    else http.get("https://$host/metadata", policy)
                }
            }
        }
    }

    @Test fun separateWebDavOverridesRefuseBeforeDestinationCredentialsLeaveThePhone() {
        WebTraffic.initialize(RuntimeEnvironment.getApplication())
        val source = "127.0.0.1:1081\nsource.example=93.184.216.35"
        assertTrue(WebTraffic.DELIVERY.save("", source))
        try {
            val place = requireNotNull(WebDavPlace.review("https://index.example/folder/", "tester", "fixture"))
            for (traffic in listOf(WebTraffic.DAV_ATOM, WebTraffic.DAV_RELAY, WebTraffic.DAV_QUOTA)) {
                val previous = WebDavDelivery(traffic)
                deniedTunnel(traffic) {
                    assertThrows(UnknownHostException::class.java) { previous.inspect(place) { true } }
                    val delivery = WebDavDelivery(traffic)
                    assertThrows(java.io.IOException::class.java) {
                        if (traffic == WebTraffic.DAV_QUOTA) delivery.quota(place) { true }
                        else delivery.inspect(place) { true }
                    }
                }
                assertEquals(1081, WebTraffic.DELIVERY.lease().route()!!.endpoint.port)
            }
        } finally { assertTrue(WebTraffic.DELIVERY.save(source, "")) }
    }

    private fun deniedTunnel(group: WebTraffic, host: String = "index.example", request: () -> Unit) {
        WebTraffic.initialize(RuntimeEnvironment.getApplication())
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { proxy ->
            proxy.soTimeout = 5000
            val indexer = "127.0.0.1:${proxy.localPort}\n$host=93.184.216.34"
            assertTrue(group.save("", indexer))
            try {
                val witness = java.util.concurrent.FutureTask {
                    proxy.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader()
                        val request = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        socket.getOutputStream().write("HTTP/1.1 407 Denied\r\n\r\n".toByteArray())
                        request
                    }
                }
                Thread(witness).start()
                request()
                assertEquals(listOf("CONNECT 93.184.216.34:443 HTTP/1.1", "Host: 93.184.216.34:443"),
                    witness.get(6, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                assertTrue(group.save(indexer, ""))
            }
        }
    }
}
