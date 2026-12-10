package io.github.gamesbyian.chunks.discovery

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.TorrentLinkTransport
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P6 Prowlarr adapter without a service: strict addresses, the key only in Prowlarr's header to its own origin, no
 * redirect followed, a non-Prowlarr answer refused, only ticked torrent indexers added (once), and the panel never
 * offers an unsupported indexer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h2400dp-xxhdpi")
class ProwlarrConnectTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val key = "0123456789abcdef0123456789abcdef"

    private class Keys : SealingKeys {
        private val k = SecretKeySpec(ByteArray(32) { (it + 9).toByte() }, "AES")
        override fun encryptionKey(): SecretKey = k
        override fun decryptionKey(): SecretKey = k
        override fun erase() {}
    }

    private class Gate(var on: Boolean = true) : DiscoveryGate.Store {
        override fun read() = DiscoveryGate.Settings(enabled = on)
        override fun write(settings: DiscoveryGate.Settings): Boolean { on = settings.enabled; return true }
    }

    @Before fun reset() { context.getSharedPreferences(FeedSubscriptionStore.PREFS, 0).edit().clear().commit() }

    private val status = """{"appName":"Prowlarr","version":"3.1.0.5799"}"""
    private val indexers = """[{"id":1,"name":"Public One","protocol":"torrent","enable":true,"privacy":"public"},
        {"id":2,"name":"Usenet Two","protocol":"usenet","enable":true,"privacy":"private"},
        {"id":3,"name":"Off Three","protocol":"torrent","enable":false,"privacy":"private"},
        {"id":4,"name":"Private Four","protocol":"torrent","enable":true,"privacy":"private"}]"""

    private class Http(val replies: Map<String, Pair<Int, String>>) : ServiceHttp {
        val seen = ArrayList<Pair<URI, Map<String, String>>>()
        override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
            seen += uri to headers
            val (code, body) = replies[uri.toString()] ?: throw IOException("unexpected")
            return code to body.toByteArray()
        }
    }

    private fun prowlarr(base: String = "https://prowlarr.example/base") = Http(mapOf(
        "$base/api/v1/system/status" to (200 to status), "$base/api/v1/indexer" to (200 to indexers)))

    @Test fun addressesAreStrict() {
        assertEquals("https://prowlarr.example/base", ProwlarrClient.normalBase(" https://Prowlarr.Example/base/ "))
        assertEquals("https://prowlarr.example:9696", ProwlarrClient.normalBase("https://prowlarr.example:9696"))
        listOf("http://prowlarr.example", "https://u:p@prowlarr.example", "https://prowlarr.example/?apikey=x",
            "https://prowlarr.example/#x", "https://prowlarr.example/../x", "prowlarr.example").forEach {
            assertNull(it, ProwlarrClient.normalBase(it))
        }
    }

    @Test fun theKeyGoesOnlyInProwlarrsHeaderAndTheIndexersAreRead() {
        val http = prowlarr()
        val connected = ProwlarrClient(DiscoveryGate(Gate()), http).check("https://prowlarr.example/base/", key) as ProwlarrCheck.Connected
        assertEquals("3.1.0.5799", connected.version)
        assertEquals(listOf(1, 2, 3, 4), connected.indexers.map { it.id })
        assertEquals(listOf(null, "Usenet indexer: Chunks searches torrent indexers only.", "Turned off in Prowlarr.", null),
            connected.indexers.map { it.unsupported })
        http.seen.forEach { (uri, headers) ->
            assertEquals("prowlarr.example", uri.host)
            assertNull("never in the address", uri.rawQuery)
            assertEquals(key, headers["X-Api-Key"])
        }

        val redirect = Http(mapOf("https://p.example/api/v1/system/status" to (302 to "")))
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.REDIRECTED), ProwlarrClient(DiscoveryGate(Gate()), redirect).check("https://p.example", key))
        assertEquals("no redirect is followed", 1, redirect.seen.size)
        val other = Http(mapOf("https://p.example/api/v1/system/status" to (200 to """{"appName":"Sonarr"}""")))
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.NOT_PROWLARR), ProwlarrClient(DiscoveryGate(Gate()), other).check("https://p.example", key))
        assertEquals("the indexer list is never read from something else", 1, other.seen.size)
        val off = prowlarr()
        assertEquals(ProwlarrCheck.Stopped, ProwlarrClient(DiscoveryGate(Gate(false)), off).check("https://prowlarr.example/base", key))
        assertTrue(off.seen.isEmpty())

        // Discovery turned off while the first request runs: the indexer list is not requested.
        val store = Gate(); val gate = DiscoveryGate(store)
        val midway = object : ServiceHttp {
            val seen = ArrayList<URI>()
            override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
                seen += uri; gate.setEnabled(false); return 200 to status.toByteArray()
            }
        }
        assertEquals(ProwlarrCheck.Stopped, ProwlarrClient(gate, midway).check("https://prowlarr.example", key))
        assertEquals(1, midway.seen.size)
    }

    @Test fun theProductionTransportRefusesPlainHttpAndPrivateAddressesBeforeAnyRequest() {
        var sent = 0
        val transport = TorrentLinkTransport { _, _, _ -> sent++; error("no request") }
        val local = PinnedServiceHttp(resolve = { listOf(InetAddress.getByName("192.168.1.5")) }, transport = transport)
        val e = runCatching { local.get(URI("https://prowlarr.lan/api/v1/indexer"), mapOf("X-Api-Key" to key)) }.exceptionOrNull()
        assertEquals(ProwlarrClient.LOCAL_NETWORK, e?.message)
        val plain = runCatching { local.get(URI("http://prowlarr.example/api/v1/indexer"), emptyMap()) }.exceptionOrNull()
        assertEquals(ProwlarrClient.NOT_HTTPS, plain?.message)
        assertEquals(0, sent)
        assertEquals(ProwlarrCheck.Refused(ProwlarrClient.LOCAL_NETWORK),
            ProwlarrClient(DiscoveryGate(Gate()), local).check("https://prowlarr.lan", key))
    }

    @Test fun onlyTickedTorrentIndexersAreAddedAndNeverTwice() {
        val store = FeedSubscriptionStore(context, Keys())
        val connected = ProwlarrClient(DiscoveryGate(Gate()), prowlarr()).check("https://prowlarr.example/base", key) as ProwlarrCheck.Connected
        val first = requireNotNull(connected.saveSelected(store, connected.indexers.map { it.id }.toSet(), 5L))
        assertEquals(listOf("Public One", "Private Four"), first.added)
        val saved = store.list()
        assertEquals(listOf("https://prowlarr.example/base/1/api", "https://prowlarr.example/base/4/api"), saved.map { it.url })
        assertTrue(saved.all { it.kind == FeedSubscription.Kind.TORZNAB && it.apiKey == key })
        val again = requireNotNull(connected.saveSelected(store, setOf(1), 6L))
        assertEquals(listOf("Public One"), again.alreadyThere)
        assertEquals(2, store.list().size)
        assertEquals("https://prowlarr.example/base/1/api?t=search&q=distro&apikey=$key", saved.first().searchUrl("distro"))
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun thePanelOffersOnlySupportedIndexersAndAddsTheTickedOnes() {
        val imported = ArrayList<List<Int>>()
        val client = ProwlarrClient(DiscoveryGate(Gate()), prowlarr())
        rule.setContent {
            ProwlarrConnectSection(enabled = true, check = { b, k -> client.check(b, k) },
                import = { _, picked -> imported += picked.toList(); "Added ${picked.size}." })
        }
        rule.onNodeWithTag("$PROWLARR_TAG.base").performTextInput("https://prowlarr.example/base")
        rule.onNodeWithTag("$PROWLARR_TAG.key").performTextInput(key)
        rule.onNodeWithTag("$PROWLARR_TAG.check").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Prowlarr 3.1.0.5799: 4 indexer(s). Nothing is added until you choose.")
        rule.onNodeWithTag("$PROWLARR_TAG.indexer.2").assertIsNotEnabled()
        rule.onNodeWithTag("$PROWLARR_TAG.indexer.3").assertIsNotEnabled()
        rule.onNodeWithTag("$PROWLARR_TAG.indexer.4").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag("$PROWLARR_TAG.add").performClick()
        waitText("Added 1.")
        assertEquals(listOf(listOf(4)), imported)
    }

    @Test fun withDiscoveryOffThePanelCannotConnect() {
        rule.setContent { ProwlarrConnectSection(enabled = false, check = { _, _ -> error("no") }, import = { _, _ -> error("no") }) }
        rule.onNodeWithTag("$PROWLARR_TAG.base").performTextInput("https://prowlarr.example")
        rule.onNodeWithTag("$PROWLARR_TAG.key").performTextInput(key)
        rule.onNodeWithTag("$PROWLARR_TAG.check").assertIsNotEnabled()
        waitText("Turn on Discovery to connect.")
    }

    @Test fun changingTheAddressOrKeyRetiresTheIndexersBeforeAnyImport() {
        val client = ProwlarrClient(DiscoveryGate(Gate()), prowlarr())
        val store = FeedSubscriptionStore(context, Keys())
        val root = "https://prowlarr.example/base"
        rule.setContent {
            ProwlarrConnectSection(enabled = true, check = client::check,
                import = { verified, selected -> ProwlarrImport.describe(requireNotNull(verified.saveSelected(store, selected, 5L))) })
        }
        val base = rule.onNodeWithTag("$PROWLARR_TAG.base")
        val credential = rule.onNodeWithTag("$PROWLARR_TAG.key")
        base.performTextInput(root)
        credential.performTextInput(key)
        fun review() {
            rule.onNodeWithTag("$PROWLARR_TAG.check").performClick()
            waitText("Public One")
            rule.onNodeWithTag("$PROWLARR_TAG.indexer.1").performClick()
        }
        review()
        base.performTextReplacement("https://other.example/alternate")
        rule.onNodeWithTag("$PROWLARR_TAG.add").assertDoesNotExist()
        assertTrue(store.list().isEmpty())
        base.performTextReplacement(root)
        review()
        val newKey = "changed-key-after-review"
        credential.performTextReplacement(newKey)
        rule.onNodeWithTag("$PROWLARR_TAG.add").assertDoesNotExist()
        assertTrue(store.list().isEmpty())
        review()
        rule.onNodeWithTag("$PROWLARR_TAG.add").performClick()
        waitText("Added 1: Public One.")
        val saved = store.list().single()
        assertEquals("$root/1/api", saved.url)
        assertEquals(newKey, saved.apiKey)
    }

    @Test fun switchingDiscoveryOffAndOnDoesNotReauthorizeThePreviousReview() {
        val gate = DiscoveryGate(Gate())
        val client = ProwlarrClient(gate, prowlarr())
        val store = FeedSubscriptionStore(context, Keys())
        val root = "https://prowlarr.example/base"
        val earlier = client.check(root, key) as ProwlarrCheck.Connected
        assertTrue(gate.setEnabled(false))
        assertTrue(gate.setEnabled(true))
        assertNull(earlier.saveSelected(store, setOf(1), 5L))
        assertTrue(store.list().isEmpty())
        val current = client.check(root, key) as ProwlarrCheck.Connected
        assertEquals(listOf("Public One"), current.saveSelected(store, setOf(1), 6L)?.added)
    }
}
