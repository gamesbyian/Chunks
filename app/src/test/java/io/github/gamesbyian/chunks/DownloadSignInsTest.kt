package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F01.18: a download sign-in is sealed per site, sent only to its own origin, never carried across a redirect to
 * another site, and an expired, unreadable or refused one stops the fetch with a clear message instead of fetching
 * without it. Messages never contain the secret or the link's query.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h2400dp-xxhdpi")
class DownloadSignInsTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val torrent = TorrentLinkFixtures.singleFileV1("linux.iso", 1_048_576)
    // RFC 5737 documentation address. The request witnesses use a fake transport or stop before connecting.
    private val publicIp = InetAddress.getByName("192.0.2.1")
    private val secret = "offline-test-fixture-value"

    private class Keys : SealingKeys {
        var key: SecretKey? = SecretKeySpec(ByteArray(32) { (it * 11 + 1).toByte() }, "AES")
        override fun encryptionKey(): SecretKey = key ?: throw IllegalStateException("no key")
        override fun decryptionKey(): SecretKey? = key
        override fun erase() { key = null }
    }

    @Before fun clear() { context.getSharedPreferences("chunks_download_signins_v1", Context.MODE_PRIVATE).edit().clear().commit() }

    @Test fun linkReadersAndSettingsShareTheApplicationOwner() {
        val linkReader = DownloadSignInSource.current
        val settings = DownloadSignInSource.shared(ContextWrapper(context))
        assertSame(settings, linkReader)
        assertSame(settings, DownloadSignInSource.shared(context))
    }

    @Test fun connectionOwnersOpenTheirPreferencesWhenFirstUsed() {
        val opened = mutableListOf<String>()
        val application = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                opened += name
                return super.getSharedPreferences(name, mode)
            }
        }
        val downloads = DownloadSignInStore(application, Keys())
        val signIns = ProxySignInStore(application, Keys())
        val routes = ClientProxyStore(application)
        val certificates = PrivateCertificateStore(application)
        assertTrue(opened.isEmpty())

        assertEquals(DownloadSignInLookup.None, downloads.lookup("https://example.test:443", 0))
        assertEquals(io.github.gamesbyian.chunks.rpc.ProxySignInLookup.None, signIns.lookup("example.test:1080"))
        assertEquals(io.github.gamesbyian.chunks.rpc.ClientRouteLookup.None, routes.lookup("https://example.test:443"))
        val account = requireNotNull(io.github.gamesbyian.chunks.rpc.ClientAccount.of("https://example.test", ""))
        assertEquals(io.github.gamesbyian.chunks.rpc.ClientTrustLookup.None, certificates.lookup(account))
        assertEquals(listOf("chunks_download_signins_v1", "chunks_proxy_sign_ins_v1",
            "chunks_client_proxies_v1", "chunks_client_certificates_v1"), opened)
        downloads.lookup("https://example.test:443", 0)
        assertEquals(4, opened.size)
    }

    /** Records each request and the headers it carried; replies from [routes] by exact URI. */
    private class Recorder(val routes: Map<String, Pair<Int, Map<String, String>>>, val body: ByteArray) : TorrentLinkTransport {
        val requests = ArrayList<Pair<String, Map<String, String>>>()
        override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int) = getSigned(uri, addresses, timeoutMs, emptyMap())
        override fun getSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>): TorrentLinkHop {
            requests += uri.toString() to headers
            val (code, replyHeaders) = routes[uri.toString()] ?: error("unexpected $uri")
            return object : TorrentLinkHop {
                override val status = code
                override val contentLength = if (code == 200) body.size.toLong() else 0L
                override fun header(name: String) = replyHeaders[name]
                override fun body() = ByteArrayInputStream(if (code == 200) body else ByteArray(0))
                override fun close() {}
            }
        }
    }

    private fun link(text: String) = TorrentLinkCheck.inspect(text) as TorrentLinkCheck.Fetchable
    private fun fetch(recorder: Recorder, source: DownloadSignInSource, url: String, now: Long = 1_000L) =
        TorrentLinkFetcher(resolve = { listOf(publicIp) }, transport = recorder, signIns = source, clock = { now }).fetch(link(url))

    private val tracker = DownloadSignIn("https://tracker.example", DownloadSignIn.Kind.HEADER, "Authorization", "Bearer $secret")

    @Test fun originsAndFieldsAreStrict() {
        assertEquals("https://tracker.example", DownloadSignIn.origin("https://Tracker.Example/dl?id=1"))
        assertEquals("https://tracker.example", DownloadSignIn.origin("https://tracker.example:443/"))
        assertEquals("https://tracker.example:8443", DownloadSignIn.origin("https://tracker.example:8443/x"))
        assertNull(DownloadSignIn.origin("http://tracker.example/"))
        assertNull(DownloadSignIn.origin("https://u:p@tracker.example/"))
        listOf("Host", "Cookie", "Content-Length", "Proxy-Authorization", "Bad Name").forEach {
            assertTrue(it, DownloadSignIn.problem(DownloadSignIn.Kind.HEADER, it, "x") != null)
        }
        assertNull(DownloadSignIn.problem(DownloadSignIn.Kind.HEADER, "X-Api-Key", "abc"))
        assertTrue(DownloadSignIn.problem(DownloadSignIn.Kind.HEADER, "X-Api-Key", "a\r\nHost: evil") != null)
        assertTrue(DownloadSignIn.problem(DownloadSignIn.Kind.COOKIE, "uid", "1; pass=2") != null)
        assertNull(DownloadSignIn.problem(DownloadSignIn.Kind.COOKIE, "uid", "12345"))
        assertFalse("toString never prints the secret", tracker.toString().contains(secret))
    }

    @Test fun theSecretIsSealedPerSiteAndALostKeyFailsClosedForThatSite() {
        val keys = Keys(); val store = DownloadSignInStore(context, keys)
        assertTrue(store.save(tracker))
        assertTrue(store.save(DownloadSignIn("https://other.example", DownloadSignIn.Kind.COOKIE, "uid", "42", expiresAt = 5_000L)))
        val raw = context.getSharedPreferences("chunks_download_signins_v1", Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse("never stored in plain text", raw.contains(secret))
        assertEquals(DownloadSignInLookup.Usable(tracker), store.lookup("https://tracker.example", 1_000L))
        assertEquals(DownloadSignInLookup.Expired("https://other.example", 5_000L), store.lookup("https://other.example", 5_000L))
        assertEquals(DownloadSignInLookup.None, store.lookup("https://nobody.example", 0L))
        assertEquals(listOf("https://tracker.example", "https://other.example"), store.entries().map { it.origin })

        val replaced = tracker.copy(value = "Bearer new")
        assertTrue("saving again replaces that site only", store.save(replaced))
        assertEquals(DownloadSignInLookup.Usable(replaced), store.lookup("https://tracker.example", 0L))
        assertEquals(2, store.entries().size)

        keys.key = null
        assertEquals(DownloadSignInLookup.Unreadable("https://tracker.example"), store.lookup("https://tracker.example", 0L))
        assertFalse(store.entries().first().readable)
        assertTrue(store.remove("https://tracker.example"))
        assertEquals(DownloadSignInLookup.None, store.lookup("https://tracker.example", 0L))
    }

    @Test fun aSignInIsSentOnlyToItsOwnSiteAndNeverAcrossARedirect() {
        val source = DownloadSignInSource { origin, _ ->
            if (origin == tracker.origin) DownloadSignInLookup.Usable(tracker) else DownloadSignInLookup.None }
        val same = Recorder(mapOf(
            "https://tracker.example/dl?id=7" to (302 to mapOf("Location" to "/files/7.torrent")),
            "https://tracker.example/files/7.torrent" to (200 to emptyMap())), torrent)
        assertTrue(fetch(same, source, "https://tracker.example/dl?id=7") is TorrentLinkResult.Fetched)
        assertEquals("both hops on the same site carry it", listOf(mapOf("Authorization" to "Bearer $secret"),
            mapOf("Authorization" to "Bearer $secret")), same.requests.map { it.second })

        val away = Recorder(mapOf("https://tracker.example/dl?id=7" to (302 to mapOf("Location" to "https://cdn.example/7.torrent"))), torrent)
        val result = fetch(away, source, "https://tracker.example/dl?id=7")
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.signInCrossSite("tracker.example")), result)
        assertEquals("the other site is never asked, with or without the sign-in", 1, away.requests.size)

        val plain = Recorder(mapOf("https://public.example/a.torrent" to (200 to emptyMap())), torrent)
        assertTrue(fetch(plain, source, "https://public.example/a.torrent") is TorrentLinkResult.Fetched)
        assertEquals("another site's link carries nothing", emptyMap<String, String>(), plain.requests.single().second)

        val portOther = Recorder(mapOf("https://tracker.example:8443/a.torrent" to (200 to emptyMap())), torrent)
        fetch(portOther, source, "https://tracker.example:8443/a.torrent")
        assertEquals("a different port is a different site", emptyMap<String, String>(), portOther.requests.single().second)
    }

    @Test fun expiredUnreadableOrRefusedStopsWithoutFetchingAnonymously() {
        val expired = Recorder(emptyMap(), torrent)
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.signInExpired("tracker.example")),
            fetch(expired, { o, _ -> DownloadSignInLookup.Expired(o, 10L) }, "https://tracker.example/dl?id=7"))
        assertTrue("no request at all", expired.requests.isEmpty())

        val unreadable = Recorder(emptyMap(), torrent)
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.signInUnreadable("tracker.example")),
            fetch(unreadable, { _, _ -> throw IllegalStateException("keystore") }, "https://tracker.example/dl?id=7"))
        assertTrue(unreadable.requests.isEmpty())

        val refused = Recorder(mapOf("https://tracker.example/dl?id=7&passkey=PK" to (403 to emptyMap())), torrent)
        val result = fetch(refused, { _, _ -> DownloadSignInLookup.Usable(tracker) }, "https://tracker.example/dl?id=7&passkey=PK")
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.signInRefused("tracker.example")), result)
        assertEquals("one request, no retry without the sign-in", 1, refused.requests.size)
        val text = (result as TorrentLinkResult.Refused).message
        assertFalse(text.contains(secret) || text.contains("PK") || text.contains("id=7"))
    }

    @Test fun theProductionRequestCarriesTheHeaderAndStopsBeforeAnyConnection() {
        val seen = ArrayList<okhttp3.Request>()
        val transport = PinnedTorrentLinkTransport(proxies = { listOf(Proxy.NO_PROXY) },
            beforeConnect = { throw IOException("offline test witness") }, observe = { seen += it })
        TorrentLinkFetcher(resolve = { listOf(publicIp) }, transport = transport,
            signIns = { _, _ -> DownloadSignInLookup.Usable(tracker.copy(kind = DownloadSignIn.Kind.COOKIE, name = "uid", value = "42")) })
            .fetch(link("https://tracker.example/dl?id=7"))
        assertEquals("uid=42", seen.single().header("Cookie"))
        TorrentLinkFetcher(resolve = { listOf(publicIp) }, transport = transport, signIns = DownloadSignInSource.NONE)
            .fetch(link("https://tracker.example/dl?id=7"))
        assertNull("an unsigned fetch sends no sign-in header", seen.last().header("Cookie") ?: seen.last().header("Authorization"))
    }

    private class Port : DownloadSignInPort {
        val saved = LinkedHashMap<String, DownloadSignIn>()
        override fun entries() = saved.values.map { DownloadSignInEntry(it.origin, it.kind, it.name, it.expiresAt, true) }
        override fun hasUniqueOrigin(origin: String) = saved.containsKey(origin)
        override fun save(signIn: DownloadSignIn): Boolean { saved[signIn.origin] = signIn; return true }
        override fun remove(origin: String) = saved.remove(origin) != null
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun thePanelSavesListsWithoutTheSecretAndRemoves() {
        val port = Port()
        rule.setContent { DownloadSignInOptions(portFactory = { port }, clock = { 0L }) }
        waitText("No sign-ins saved.")
        rule.onNodeWithTag("$DOWNLOAD_SIGNIN_TAG.site").performTextInput("https://Tracker.Example:8443/login?transient=1")
        rule.onNodeWithTag("$DOWNLOAD_SIGNIN_TAG.name").performTextInput("Host")
        rule.onNodeWithTag("$DOWNLOAD_SIGNIN_TAG.value").performTextInput(secret)
        rule.onNodeWithTag("$DOWNLOAD_SIGNIN_TAG.save").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Host, Cookie and connection headers cannot be set here.")
        assertTrue(port.saved.isEmpty())
        rule.onNodeWithTag("$DOWNLOAD_SIGNIN_TAG.kind.cookie").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag("$DOWNLOAD_SIGNIN_TAG.save").performClick()
        waitText("Saved for tracker.example:8443.")
        val origin = "https://tracker.example:8443"
        assertEquals(DownloadSignIn(origin, DownloadSignIn.Kind.COOKIE, "Host", secret), port.saved.values.single())
        waitText("cookie Host · no end date")
        rule.onNodeWithText("Copy site address for tracker.example:8443").assertHeightIsAtLeast(48.dp).performClick()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        rule.waitUntil(5_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == origin }
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        assertTrue("the secret is never shown", rule.onAllNodesWithText(secret, substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().isEmpty())
        rule.onNodeWithTag("$DOWNLOAD_SIGNIN_TAG.remove.tracker.example:8443").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Removed the sign-in for tracker.example:8443.")
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Copy site address for tracker.example:8443").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(port.saved.isEmpty())
    }

    @Test fun theLinkPanelSaysWhichSignInItWillUse() {
        val check = TorrentLinkCheck.inspect("https://tracker.example/dl?id=7")
        rule.setContent { TorrentLinkPanel(check, fetching = false, enabled = true, onFetch = {},
            signIns = { _, _ -> DownloadSignInLookup.Usable(tracker) }) }
        waitText("Uses your saved sign-in for tracker.example. It is sent only to tracker.example.")
    }
}
