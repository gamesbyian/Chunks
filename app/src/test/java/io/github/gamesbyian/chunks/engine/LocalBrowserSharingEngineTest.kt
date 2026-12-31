package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t

/**
 * O108: a Local transfer shared with browsers reaches a WebRTC peer through a wss signaling
 * service, with real native libtorrent on both sides and a minimal WebTorrent tracker here.
 * Negatives: refused addresses, private torrents and network protections; stop and restart
 * leave no signaling address and exports never carry one.
 */
class LocalBrowserSharingEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val closers = mutableListOf<AutoCloseable>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun close() = closers.asReversed().forEach { runCatching { it.close() } }

    private fun engine(state: File? = null, proxy: LocalPeerProxy? = null) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, stateDirectory = state,
        enableDht = false, enableLsd = false, peerProxy = proxy
    )).also { it.start(); closers += AutoCloseable { it.close() } }

    /** The test signaling service uses a self-signed certificate; production keeps validation on. */
    private fun trustTestCertificate(engine: LocalTorrentEngine) {
        val field = LocalTorrentEngine::class.java.getDeclaredField("session").apply { isAccessible = true }
        (field.get(engine) as SessionManager).applySettings(SettingsPack().apply {
            setBoolean(settings_pack.bool_types.validate_https_trackers.swigValue(), false)
        })
    }

    private fun waitFor(timeoutMs: Long, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for $what")
            Thread.sleep(100)
        }
    }

    private fun seeding(engine: LocalTorrentEngine, private: Boolean = false,
                        tracker: String? = null, seed: Long = 7): Pair<LocalTransferStatus, ByteArray> {
        val parent = temp.newFolder()
        val file = File(parent, "shared.bin").apply { writeBytes(ByteArray(300_001).also { java.util.Random(seed).nextBytes(it) }) }
        val builder = TorrentBuilder().path(file).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
        if (private) builder.setPrivate(true)
        if (tracker != null) builder.addTracker(tracker)
        val torrent = builder.generate().entry().bencode()
        val added = (engine.addStopped(torrent, parent) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.infoHash).outcome)
        waitFor(30_000, "seeding") { engine.status(added.infoHash)?.state == LocalTransferState.SEEDING }
        return requireNotNull(engine.status(added.infoHash)) to torrent
    }

    @Test fun aSharedTransferReachesAWebRtcPeerThroughWssSignalingAndStopsCleanly() =
        BrowserSharingFixture.run(temp)

    @Test fun refusedAddressesPrivateTorrentsAndProtectedNetworks() {
        val engine = engine()
        assertTrue(engine.setAnnouncePolicy(LocalAnnouncePolicy(allTiers = true)))
        val (row, _) = seeding(engine)
        for (bad in listOf("ws://127.0.0.1:1/announce", "https://tracker.example/announce", "wss:///announce",
            "wss://user@tracker.example/announce", "wss://tracker.example/announce?k=1",
            "wss://tracker.example/announce#x", "wss://tracker.example/a b", "wss://" + "a".repeat(600)))
            assertEquals(bad, LocalBrowserShareOutcome.INVALID_ADDRESS, engine.startBrowserSharing(row, bad))
        for (bad in listOf("stun.example", "stun.example:0", "stun.example:70000", "turn:relay.example:1", "a b:1", "u@x:1", "x?:1"))
            assertEquals(bad, LocalBrowserShareOutcome.INVALID_STUN,
                engine.startBrowserSharing(row, "wss://tracker.example/announce", bad))
        assertNull(engine.browserSharing(row.infoHash))

        val (secret, _) = seeding(engine, private = true)
        assertEquals(LocalBrowserShareOutcome.PRIVATE,
            engine.startBrowserSharing(secret, "wss://tracker.example/announce"))
        assertEquals(0, engine.status(secret.infoHash)?.trackers?.total ?: 0)

        // A share in place ends before anonymous mode applies, and none can start under it.
        assertEquals(LocalBrowserShareOutcome.STARTED, engine.startBrowserSharing(row, "wss://tracker.example/announce"))
        assertTrue(engine.setAnonymousMode(true))
        assertNull(engine.browserSharing(row.infoHash))
        assertEquals(LocalBrowserShareOutcome.NETWORK_PROTECTED,
            engine.startBrowserSharing(row, "wss://tracker.example/announce"))
        assertTrue(engine.setAnonymousMode(false))

        val proxied = engine(proxy = LocalPeerProxy("127.0.0.5", 9, kind = LocalPeerProxy.Kind.HTTP))
        val (behindProxy, _) = seeding(proxied)
        assertEquals(LocalBrowserShareOutcome.NETWORK_PROTECTED,
            proxied.startBrowserSharing(behindProxy, "wss://tracker.example/announce"))
        assertNull(proxied.browserSharing(behindProxy.infoHash))
    }

    @Test fun theStunServiceIsTheOneNamedForTheShareAndLeavesWithTheLastShare() {
        val engine = engine()
        assertTrue(engine.setAnnouncePolicy(LocalAnnouncePolicy(allTiers = true)))
        val (first, _) = seeding(engine)
        val (second, _) = seeding(engine, tracker = "http://127.0.0.1:9/announce", seed = 8)
        val signaling = "wss://tracker.example/announce"
        assertEquals(LocalBrowserShareOutcome.STARTED, engine.startBrowserSharing(first, signaling, "stun:127.0.0.1:9"))
        assertEquals("127.0.0.1:9", engine.browserSharing(first.infoHash)?.stun)
        assertEquals(LocalBrowserShareOutcome.OTHER_STUN, engine.startBrowserSharing(second, signaling))
        assertEquals(LocalBrowserShareOutcome.STARTED, engine.startBrowserSharing(second, signaling, "127.0.0.1:9"))
        assertEquals(LocalBrowserShareOutcome.STOPPED, engine.stopBrowserSharing(first.infoHash))
        assertEquals("127.0.0.1:9", engine.browserSharing(second.infoHash)?.stun)
        assertEquals(LocalBrowserShareOutcome.STOPPED, engine.stopBrowserSharing(second.infoHash))
        assertEquals(LocalBrowserShareOutcome.STARTED, engine.startBrowserSharing(first, signaling))
        assertNull(requireNotNull(engine.browserSharing(first.infoHash)).stun)
    }

    @Test fun removingASharedRegistrationReleasesItsStunChoice() {
        val engine = engine()
        assertTrue(engine.setAnnouncePolicy(LocalAnnouncePolicy(allTiers = true)))
        val (first, _) = seeding(engine, seed = 1)
        val (second, _) = seeding(engine, seed = 2)
        val signaling = "wss://127.0.0.1:9/announce"
        assertEquals(LocalBrowserShareOutcome.STARTED, engine.startBrowserSharing(first, signaling, "127.0.0.1:9"))
        assertEquals(LocalBrowserShareOutcome.OTHER_STUN, engine.startBrowserSharing(second, signaling))
        assertTrue(engine.removeKeepingData(first.infoHash))
        assertEquals(LocalBrowserShareOutcome.STARTED, engine.startBrowserSharing(second, signaling))
        val observed = requireNotNull(engine.browserSharing(second.infoHash))
        assertTrue(observed.requestedHere)
        assertNull(observed.stun)
        assertEquals(0, observed.browserConnections)
    }

    @Test fun aRestartNeverResumesBrowserSharing() {
        val state = temp.newFolder("state")
        val first = engine(state)
        assertTrue(first.setAnnouncePolicy(LocalAnnouncePolicy(allTiers = true)))
        val (row, _) = seeding(first)
        assertEquals(LocalBrowserShareOutcome.STARTED, first.startBrowserSharing(row, "wss://tracker.example/announce"))
        assertTrue(first.saveResumeData() >= 1)
        first.close()
        val restarted = engine(state)
        assertTrue(restarted.restoreProblems.toString(), restarted.restoreProblems.isEmpty())
        assertNull(restarted.browserSharing(row.infoHash))
        assertEquals(0, restarted.status(row.infoHash)?.trackers?.total ?: 0)
    }

    @Test fun aNetworkProtectionRetiresAllSharesAndKeepsOrdinaryTrackers() {
        val engine = engine()
        assertTrue(engine.setAnnouncePolicy(LocalAnnouncePolicy(allTiers = true)))
        val (first, _) = seeding(engine, tracker = "http://127.0.0.1:9/announce")
        val (second, _) = seeding(engine, tracker = "http://127.0.0.1:10/announce", seed = 8)
        val signaling = "wss://tracker.example/announce"
        for (row in listOf(first, second)) {
            assertEquals(LocalBrowserShareOutcome.STARTED,
                engine.startBrowserSharing(row, signaling, "127.0.0.1:9"))
        }

        assertTrue(engine.setAnnouncePolicy(LocalAnnouncePolicy(allTiers = false)))
        for (row in listOf(first, second)) {
            assertNull(engine.browserSharing(row.infoHash))
            assertEquals(1, engine.trackerEntries(row.infoHash)?.size)
        }

        assertTrue(engine.setAnnouncePolicy(LocalAnnouncePolicy(allTiers = true)))
        assertEquals(LocalBrowserShareOutcome.STARTED, engine.startBrowserSharing(first, signaling))
        assertNull(requireNotNull(engine.browserSharing(first.infoHash)).stun)
    }

}
