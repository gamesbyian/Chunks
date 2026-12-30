package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.HomeServices.Use
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HomeServicesTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private fun ip(value: String): InetAddress = InetAddress.getByName(value)
    private val uri = URI("https://prowlarr.example:6969/base/api/v1/indexer")
    private val origin = "https://prowlarr.example:6969"
    private val lan = listOf(ip("192.168.1.5"))

    @Before fun fresh() { HomeServices.initialize(context); assertTrue(HomeServices.forgetAll()) }
    @After fun clear() { HomeServices.forgetAll() }

    @Test fun onlyPrivateNetworksAreHome() {
        listOf("10.0.0.4", "172.16.0.1", "172.31.255.1", "192.168.1.5", "100.100.3.2", "fd12::5").forEach { assertTrue(it, HomeServices.home(ip(it))) }
        listOf("127.0.0.1", "0.0.0.0", "169.254.169.254", "172.32.0.1", "224.0.0.1", "192.0.0.8", "198.18.0.1", "93.184.216.34", "100.128.0.1",
            "::1", "fe80::1", "ff02::1", "2002:c0a8:105::1", "64:ff9b::c0a8:105", "64:ff9b:1::c0a8:105").forEach { assertFalse(it, HomeServices.home(ip(it))) }
    }

    @Test fun anApprovalIsForOneExactAddressAndOnePurpose() {
        assertFalse(HomeServices.admits(uri, lan, Use.SOURCES))
        assertTrue(HomeServices.wasRefused(origin))
        assertTrue(HomeServices.allow(origin, Use.SOURCES))
        assertTrue(HomeServices.admits(uri, lan, Use.SOURCES))
        assertFalse("another purpose", HomeServices.admits(uri, lan, Use.MEDIA))
        assertFalse("another port", HomeServices.admits(URI("https://prowlarr.example/"), lan, Use.SOURCES))
        assertFalse("another name", HomeServices.admits(URI("https://plex.example:6969/"), lan, Use.SOURCES))
        assertFalse("not HTTPS", HomeServices.admits(URI("http://prowlarr.example:6969/"), lan, Use.SOURCES))
        listOf("127.0.0.1", "169.254.169.254", "::1").forEach {
            assertFalse(it, HomeServices.admits(uri, lan + ip(it), Use.SOURCES))
        }
        // It survives a restart, holds no readable address, and can be taken back.
        HomeServices.initialize(context)
        assertTrue(HomeServices.isAllowed(origin, Use.SOURCES))
        assertFalse(context.getSharedPreferences("chunks-home-services-v1", Context.MODE_PRIVATE).all.toString().contains("prowlarr"))
        assertTrue(HomeServices.forget(origin, Use.SOURCES))
        assertFalse(HomeServices.admits(uri, lan, Use.SOURCES))
    }

    @Test fun anAddressThatIsNotAtHomeIsNeverOffered() {
        val loopback = URI("https://loop.example/")
        assertFalse(HomeServices.admits(loopback, listOf(ip("127.0.0.1")), Use.SOURCES))
        assertFalse(HomeServices.wasRefused("https://loop.example:443"))
        assertTrue(HomeServices.namesHome("https://192.168.1.5:32400"))
        assertTrue(HomeServices.namesHome("https://nas:443"))
        assertTrue(HomeServices.namesHome("https://[fd12::5]:443"))
        assertFalse(HomeServices.namesHome("https://[2001:db8::5]:443"))
        assertTrue(HomeServices.namesHome("https://nas.local:443"))
        assertFalse(HomeServices.namesHome("https://127.0.0.1:443"))
        assertFalse(HomeServices.namesHome("https://nas.example:443"))
    }

    @Test fun theProductionTransportReachesAnAllowedAddressAndNoOther() {
        val reached = mutableListOf<String>()
        fun http(use: Use) = PinnedServiceHttp(traffic = WebTraffic.PROWLARR, resolve = { lan }, use = use,
            transport = PinnedTorrentLinkTransport(proxies = { listOf(Proxy.NO_PROXY) }, homeUse = use,
                beforeConnect = { reached += "${it.address.hostAddress}:${it.port}"; throw IOException("stop before TCP") }))
        fun attempt(use: Use) = runCatching { http(use).get(uri, mapOf("X-Api-Key" to "k")) }.exceptionOrNull()
        assertEquals(ServiceHttpProblem.PRIVATE_ADDRESS, (attempt(Use.SOURCES) as? ServiceHttpFailure)?.problem)
        HomeServices.allow(origin, Use.SOURCES)
        assertEquals("stop before TCP", attempt(Use.SOURCES)?.message)
        assertEquals(ServiceHttpProblem.PRIVATE_ADDRESS, (attempt(Use.MEDIA) as? ServiceHttpFailure)?.problem)
        assertEquals(listOf("192.168.1.5:6969"), reached.distinct())
    }

    @Test fun anUnrelatedGrantDoesNotKeepARevokedPurposeAtConnectTime() {
        assertTrue(HomeServices.allow(origin, Use.SOURCES))
        assertTrue(HomeServices.allow(origin, Use.MEDIA))
        val transport = PinnedTorrentLinkTransport(
            proxies = { listOf(Proxy.NO_PROXY) }, homeUse = Use.SOURCES,
            observe = { assertTrue(HomeServices.forget(origin, Use.SOURCES)) },
            beforeConnect = { throw IOException("offline test witness") }
        )
        val http = PinnedServiceHttp(traffic = WebTraffic.PROWLARR, resolve = { lan }, transport = transport, use = Use.SOURCES)
        val refused = runCatching { http.get(uri, mapOf("X-Api-Key" to "fixture")) }.exceptionOrNull()
        assertEquals(TorrentLinkResult.LOCAL_NETWORK, refused?.message)
        assertTrue(HomeServices.isAllowed(origin, Use.MEDIA))
    }

    @Test fun mediaServiceRevocationStillReachesTheFinalPostBoundary() {
        val publicPeer = ip("93.184.216.34")
        var authorized = true
        var prepared = 0
        var connected = false
        val transport = PinnedTorrentLinkTransport(
            proxies = { listOf(Proxy.NO_PROXY) },
            homeUse = Use.MEDIA,
            observe = { request ->
                assertEquals("POST", request.method)
                prepared++
                authorized = false
            },
            beforeConnect = { connected = true; throw IOException("Unexpected network dispatch") }
        )
        val http = PinnedServiceHttp(resolve = { listOf(publicPeer) }, transport = transport, use = Use.MEDIA,
            traffic = WebTraffic.SONARR)
        val refused = runCatching {
            http.postJson(URI("https://manager.example/api/v3/command"), mapOf("X-Api-Key" to "fixture"),
                byteArrayOf()) { authorized }
        }.exceptionOrNull()
        assertTrue(refused is ServiceRequestNotSent)
        assertEquals(SOURCE_AUTHORITY_CHANGED, refused?.message)
        assertEquals(1, prepared)
        assertFalse(connected)
    }

    @Test fun aTorrentLinkStaysOnItsAllowedSourceAndARedirectCannotReachHome() {
        val fetched = mutableListOf<String>()
        fun fetch(link: String, redirect: String? = null): TorrentLinkResult {
            val transport = TorrentLinkTransport { at, _, _ ->
                fetched += at.host
                object : TorrentLinkHop {
                    override val status = if (redirect != null && at.toString() == link) 302 else 404
                    override val contentLength = 0L
                    override fun header(name: String) = redirect
                    override fun body() = ByteArray(0).inputStream()
                    override fun close() = Unit
                }
            }
            return TorrentLinkFetcher(resolve = { if (it == "site.example") listOf(ip("93.184.216.34")) else lan }, transport = transport)
                .fetch(TorrentLinkCheck.inspect(link) as TorrentLinkCheck.Fetchable)
        }
        val home = "https://prowlarr.example:6969/1/download?file=a.torrent"
        val refused = TorrentLinkResult.Refused(TorrentLinkResult.LOCAL_NETWORK)
        HomeServices.allow(origin, Use.MEDIA)
        assertEquals("a media server is not a source", refused, fetch(home))
        HomeServices.allow(origin, Use.SOURCES)
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.NOT_FOUND), fetch(home))
        assertEquals("a public site cannot send Chunks home", refused, fetch("https://site.example/a.torrent", redirect = home))
        assertEquals(listOf("prowlarr.example", "site.example"), fetched)
    }

    @Test fun theFormOffersARefusedAddressAndTakesItBack() {
        rule.setContent { androidx.compose.foundation.layout.Column {
            HomeServiceAccess("https://prowlarr.example:6969/base", Use.SOURCES, enabled = true) } }
        rule.onAllNodesWithTag(HOME_SERVICE_TAG).assertCountEquals(0)
        rule.runOnIdle { HomeServices.admits(uri, lan, Use.SOURCES) }
        rule.onNodeWithText("Allow this private address").performClick()
        assertTrue(HomeServices.isAllowed(origin, Use.SOURCES))
        rule.onNodeWithText("Stop allowing this address").performClick()
        assertFalse(HomeServices.isAllowed(origin, Use.SOURCES))
        rule.onNodeWithText("Allow this private address").assertExists()
    }
}
