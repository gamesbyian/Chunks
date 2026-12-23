package io.github.gamesbyian.chunks

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalPeerProxy
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.TestHttpProxyServer
import io.github.gamesbyian.chunks.engine.TestSocks5Server
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F13.01: the proxy's sign-in is sealed and a lost key fails closed (never direct); the proxy is saved only after
 * the engine reads it back, refused while DHT is on or a transfer runs; stopping is saved before the engine goes
 * direct; and Test proxy only greets and signs in, never connecting anywhere through it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h2400dp-xxhdpi")
class LocalPeerProxySettingsTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    private class Keys : SealingKeys {
        var secret: SecretKey? = SecretKeySpec(ByteArray(32) { (it * 5 + 3).toByte() }, "AES")
        override fun encryptionKey(): SecretKey = secret ?: throw IllegalStateException("no key")
        override fun decryptionKey(): SecretKey? = secret
        override fun erase() { secret = null }
    }

    private class Engine(var proxy: LocalPeerProxy? = null, var confirms: Boolean = true,
                         var running: List<LocalTransferStatus> = emptyList()) : LocalPeerProxyAccess {
        val sets = ArrayList<LocalPeerProxy?>()
        override fun current() = proxy
        override fun set(proxy: LocalPeerProxy?): Boolean { sets += proxy; this.proxy = proxy; return confirms || proxy == null }
        override fun observed() = running
    }

    private class Journal(var saved: LocalPeerProxy? = null, var writable: Boolean = true) : LocalPeerProxyJournal {
        val writes = ArrayList<LocalPeerProxy?>()
        override fun read() = saved?.let { SavedPeerProxy.Usable(it) }
        override fun write(proxy: LocalPeerProxy?): Boolean { writes += proxy; if (writable) saved = proxy; return writable }
    }

    private val proxy = LocalPeerProxy("127.0.0.5", 1080, "me", "secret-pass")

    @Before fun clear() { context.getSharedPreferences("chunks_local_peer_proxy_v1", Context.MODE_PRIVATE).edit().clear().commit() }

    @Test fun theSignInIsSealedAndALostKeyFailsClosed() {
        val keys = Keys()
        val store = LocalPeerProxyStore(context, keys)
        assertNull(LocalPeerProxySettings.startProxy(store))
        assertTrue(store.write(proxy))
        val raw = context.getSharedPreferences("chunks_local_peer_proxy_v1", Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse("the password is never stored in plain text", raw.contains("secret-pass"))
        assertEquals(SavedPeerProxy.Usable(proxy), store.read())
        assertEquals(proxy, LocalPeerProxySettings.startProxy(store))

        keys.secret = null
        assertEquals(SavedPeerProxy.Unreadable("127.0.0.5", 1080), store.read())
        assertEquals("an unreadable sign-in starts on an endpoint nothing answers, never direct",
            LocalPeerProxy.UNREACHABLE, LocalPeerProxySettings.startProxy(store))
        assertTrue(LocalPeerProxySettings.describe(store.read()).contains("cannot be read"))
        assertTrue(store.write(null)); assertNull(store.read())
    }

    @Test fun aProxyIsSavedOnlyAfterReadbackAndRefusedWhileDhtOrATransferRuns() {
        val engine = Engine(); val journal = Journal()
        assertTrue(LocalPeerProxySettings.use(engine, journal, proxy, dhtOn = true) is LocalPeerProxySettings.Result.Refused)
        assertTrue("nothing applied while DHT is on", engine.sets.isEmpty() && journal.writes.isEmpty())

        engine.running = listOf(LocalTransferStatus("a".repeat(40), "x", LocalTransferState.DOWNLOADING, false, 0, 10, 0, 0, 0, 0, "/d", null))
        assertTrue(LocalPeerProxySettings.use(engine, journal, proxy, dhtOn = false) is LocalPeerProxySettings.Result.Refused)
        assertTrue("nothing applied while a transfer runs", engine.sets.isEmpty() && journal.writes.isEmpty())
        engine.running = emptyList()

        engine.confirms = false
        assertTrue(LocalPeerProxySettings.use(engine, journal, proxy, dhtOn = false) is LocalPeerProxySettings.Result.Refused)
        assertTrue("an unconfirmed proxy is not saved", journal.writes.isEmpty())
        assertNull("and the engine is set back to what was saved", engine.proxy)

        engine.confirms = true
        assertTrue(LocalPeerProxySettings.use(engine, journal, proxy, dhtOn = false) is LocalPeerProxySettings.Result.Applied)
        assertEquals(proxy, journal.saved); assertEquals(proxy, engine.proxy)

        val unsaved = Engine(); val stuck = Journal(writable = false)
        assertTrue(LocalPeerProxySettings.use(unsaved, stuck, proxy, dhtOn = false) is LocalPeerProxySettings.Result.Refused)
        assertNull("a proxy that could not be saved is not left running", unsaved.proxy)

        val idle = Journal()
        assertTrue(LocalPeerProxySettings.use(null, idle, proxy, dhtOn = false) is LocalPeerProxySettings.Result.Applied)
        assertEquals("with no engine it is saved for the next start", proxy, idle.saved)
    }

    @Test fun dhtCannotBeTurnedOnWhileAProxyIsSaved() {
        context.getSharedPreferences("local-engine", Context.MODE_PRIVATE).edit().clear().commit()
        assertTrue(LocalPeerProxyStore(context, Keys()).write(LocalPeerProxy("127.0.0.5", 1080)))
        assertTrue(LocalEngineHolder.peerProxySaved(context))
        assertFalse("refused while a proxy is saved", LocalEngineHolder.setDhtPreferred(context, true))
        assertFalse(LocalEngineHolder.dhtPreferred(context))
        assertTrue(LocalPeerProxyStore(context, Keys()).write(null))
        assertTrue("allowed again once the proxy is gone", LocalEngineHolder.setDhtPreferred(context, true))
        assertTrue(LocalEngineHolder.setDhtPreferred(context, false))
    }

    @Test fun stoppingIsSavedBeforeTheEngineGoesDirect() {
        val engine = Engine(proxy); val stuck = Journal(proxy, writable = false)
        assertTrue(LocalPeerProxySettings.stop(engine, stuck) is LocalPeerProxySettings.Result.Refused)
        assertEquals("an unsaved stop leaves the proxy in use", proxy, engine.proxy)
        assertTrue(engine.sets.isEmpty())
        val journal = Journal(proxy)
        assertTrue(LocalPeerProxySettings.stop(engine, journal) is LocalPeerProxySettings.Result.Applied)
        assertNull(journal.saved); assertNull(engine.proxy)
    }

    @Test fun testProxyOnlyGreetsAndSignsIn() {
        TestSocks5Server("127.0.0.1", "127.0.0.1", "me", "secret-pass").use { relay ->
            val ok = LocalPeerProxyProbe.test(LocalPeerProxy("127.0.0.1", relay.port, "me", "secret-pass"))
            assertTrue(ok, ok.contains("accepted the sign-in"))
            val bad = LocalPeerProxyProbe.test(LocalPeerProxy("127.0.0.1", relay.port, "me", "wrong"))
            assertTrue(bad, bad.contains("refused this username"))
            val none = LocalPeerProxyProbe.test(LocalPeerProxy("127.0.0.1", relay.port))
            assertTrue(none, none.contains("requires a sign-in"))
            assertTrue("Test proxy never asks the proxy to connect anywhere", relay.connects.isEmpty())
        }
        val gone = LocalPeerProxyProbe.test(LocalPeerProxy("127.0.0.1", 1), timeoutMs = 1_000)
        assertTrue(gone, gone.contains("Could not reach"))
    }

    @Test fun theKindIsSavedAndAnOlderOrUnknownRecordIsReadSafely() {
        val keys = Keys()
        val store = LocalPeerProxyStore(context, keys)
        val http = LocalPeerProxy("proxy.example", 3128, "me", "secret-pass", LocalPeerProxy.Kind.HTTP)
        assertTrue(store.write(http))
        assertEquals(SavedPeerProxy.Usable(http), LocalPeerProxyStore(context, keys).read())
        assertEquals("Set: HTTP proxy proxy.example:3128 with sign-in. Peers, web seeds and trackers go only through proxy.example:3128. UDP trackers are skipped.",
            LocalPeerProxySettings.describe(store.read()))
        assertTrue(store.write(proxy))
        assertEquals(LocalPeerProxy.Kind.SOCKS5, (store.read() as SavedPeerProxy.Usable).proxy.kind)

        val prefs = context.getSharedPreferences("chunks_local_peer_proxy_v1", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("host", "127.0.0.5").putInt("port", 1080).commit()
        assertEquals("a record saved before kinds existed is SOCKS5",
            SavedPeerProxy.Usable(LocalPeerProxy("127.0.0.5", 1080)), store.read())
        prefs.edit().putString("kind", "socks4").commit()
        assertEquals(SavedPeerProxy.Unreadable("127.0.0.5", 1080), store.read())
        assertEquals("an unknown kind starts on an endpoint nothing answers, never direct",
            LocalPeerProxy.UNREACHABLE, LocalPeerProxySettings.startProxy(store))
    }

    @Test fun testHttpProxyOnlyAsksAboutItself() {
        TestHttpProxyServer("127.0.0.1", "127.0.0.1", "me", "secret-pass").use { relay ->
            fun probe(user: String?, password: String?) = LocalPeerProxyProbe.test(
                LocalPeerProxy("127.0.0.1", relay.port, user, password, LocalPeerProxy.Kind.HTTP))
            val ok = probe("me", "secret-pass")
            assertTrue(ok, ok.contains("The proxy answered.") && ok.contains("No connection was made through it."))
            val bad = probe("me", "wrong")
            assertTrue(bad, bad.contains("did not accept this username"))
            val none = probe(null, null)
            assertTrue(none, none.contains("requires a sign-in"))
            assertTrue("Test proxy never asks the proxy to connect anywhere", relay.connects.isEmpty())
            assertTrue(relay.requests.all { it == "OPTIONS *" })
        }
        TestSocks5Server("127.0.0.1", "127.0.0.1").use { socks ->
            val wrongKind = LocalPeerProxyProbe.test(LocalPeerProxy("127.0.0.1", socks.port, kind = LocalPeerProxy.Kind.HTTP), 1_000)
            assertFalse(wrongKind, wrongKind.contains("answered without"))
            assertTrue(socks.connects.isEmpty())
        }
    }

    @Test fun thePanelOffersOnlyQualifiedKindsAndAppliesTheChosenOne() {
        val port = Port(Engine(), Journal())
        rule.setContent { LocalPeerProxyOptions(portFactory = { port }) }
        waitText("Not offered: SOCKS4, proxies reached over HTTPS, and Tor or I2P.")
        rule.onNodeWithTag("$PEER_PROXY_TAG.kind.socks5").assertHeightIsAtLeast(48.dp).assertIsSelected()
        rule.onNodeWithTag("$PEER_PROXY_TAG.kind.http").assertHeightIsAtLeast(48.dp).assertIsNotSelected().performClick()
        rule.onNodeWithTag("$PEER_PROXY_TAG.kind.http").assertIsSelected()
        rule.onNodeWithTag("$PEER_PROXY_TAG.host").performTextInput("127.0.0.5")
        rule.onNodeWithTag("$PEER_PROXY_TAG.port").performTextInput("3128")
        rule.onNodeWithTag("$PEER_PROXY_TAG.use").performClick()
        waitText("Peers, web seeds and trackers go only through 127.0.0.5:3128. UDP trackers are skipped.")
        assertEquals(LocalPeerProxy("127.0.0.5", 3128, kind = LocalPeerProxy.Kind.HTTP), port.engine.proxy)
        waitText("Set: HTTP proxy 127.0.0.5:3128.")
    }

    @Test fun whatTheProxyCarriesIsChosenDisclosedAndKeptAndAnUnknownChoiceFailsClosed() {
        val port = Port(Engine(), Journal())
        rule.setContent { LocalPeerProxyOptions(portFactory = { port }) }
        waitText("What the proxy carries")
        rule.onNodeWithTag("$PEER_PROXY_TAG.carries.all").assertIsSelected()
        rule.onNodeWithTag("$PEER_PROXY_TAG.carries.peers").assertHeightIsAtLeast(48.dp).performClick()
        waitText("The other kind connects directly")
        rule.onNodeWithTag("$PEER_PROXY_TAG.host").performTextInput("127.0.0.5")
        rule.onNodeWithTag("$PEER_PROXY_TAG.port").performTextInput("1080")
        rule.onNodeWithTag("$PEER_PROXY_TAG.use").performClick()
        waitText("Trackers are reached directly and see this device's own address.")
        val chosen = LocalPeerProxy("127.0.0.5", 1080, carries = LocalPeerProxy.Carries.PEERS)
        assertEquals(chosen, port.engine.proxy)

        val store = LocalPeerProxyStore(context, Keys())
        assertTrue(store.write(chosen))
        assertEquals(SavedPeerProxy.Usable(chosen), store.read())
        context.getSharedPreferences("chunks_local_peer_proxy_v1", Context.MODE_PRIVATE).edit().putString("carries", "OTHER").commit()
        assertEquals(LocalPeerProxy.UNREACHABLE, LocalPeerProxySettings.startProxy(store))
    }

    private class Port(val engine: Engine, val journal: Journal, var dht: Boolean = false) : LocalPeerProxyPort {
        override fun saved() = journal.read()
        override fun use(proxy: LocalPeerProxy) = LocalPeerProxySettings.use(engine, journal, proxy, dht)
        override fun stop() = LocalPeerProxySettings.stop(engine, journal)
        override fun test(proxy: LocalPeerProxy) = "tested ${proxy.host}"
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun thePanelNamesWhatIsNotCoveredAndAppliesWithReadback() {
        val port = Port(Engine(), Journal(), dht = true)
        rule.setContent { LocalPeerProxyOptions(portFactory = { port }) }
        waitText("Not set: peers and trackers are reached directly.")
        waitText("Not covered: downloading .torrent files or links you add, Discover feeds and indexers")
        rule.onNodeWithTag("$PEER_PROXY_TAG.host").performTextInput("127.0.0.5")
        rule.onNodeWithTag("$PEER_PROXY_TAG.port").performTextInput("1080")
        rule.onNodeWithTag("$PEER_PROXY_TAG.user").performTextInput("me")
        rule.onNodeWithTag("$PEER_PROXY_TAG.use").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Enter both a username and a password, or neither.")
        rule.onNodeWithTag("$PEER_PROXY_TAG.password").performTextInput("secret-pass")
        rule.onNodeWithTag("$PEER_PROXY_TAG.test").assertHeightIsAtLeast(48.dp).performClick()
        waitText("tested 127.0.0.5")
        rule.onNodeWithTag("$PEER_PROXY_TAG.use").performClick()
        waitText("Turn off DHT first")
        assertNull(port.journal.saved)
        port.dht = false
        rule.onNodeWithTag("$PEER_PROXY_TAG.use").performClick()
        waitText("The engine confirms this route. Peers, web seeds and trackers go only through 127.0.0.5:1080")
        waitText("Set: SOCKS5 proxy 127.0.0.5:1080 with sign-in.")
        assertEquals(proxy, port.engine.proxy)
        rule.onNodeWithTag("$PEER_PROXY_TAG.stop").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Connections now go direct")
        assertNull(port.engine.proxy)
    }

    @Test fun copyUsesTheSavedLiteralAndPortWithoutSignInOrDraftValues() {
        val saved = LocalPeerProxy("2001:DB8::A", 1080, "private-fixture-user", "private-fixture-password")
        val port = Port(Engine(saved), Journal(saved), dht = true)
        rule.setContent { LocalPeerProxyOptions(portFactory = { port }) }
        val copyLabel = "Copy saved proxy address"
        waitText(copyLabel)
        rule.onNodeWithTag("$PEER_PROXY_TAG.host").performTextReplacement("Different.Example")
        rule.onNodeWithTag("$PEER_PROXY_TAG.port").performTextReplacement("1090")
        rule.onNodeWithTag("$PEER_PROXY_TAG.password").performTextInput("new-fixture-password")
        rule.onNodeWithText(copyLabel).assertHeightIsAtLeast(48.dp).performClick()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        rule.runOnIdle {
            assertEquals("[2001:DB8::A]:1080", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            assertTrue(port.engine.sets.isEmpty())
            assertTrue(port.journal.writes.isEmpty())
        }
        rule.onNodeWithTag("$PEER_PROXY_TAG.use").performClick()
        waitText("Turn off DHT first")
        rule.onNodeWithText(copyLabel).assertDoesNotExist()
        assertEquals(saved, port.journal.saved)
        assertEquals("[2001:DB8::A]:1080", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }
}
