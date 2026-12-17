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

    private val payload = ByteArray(300_001).also { java.util.Random(7).nextBytes(it) }

    private fun seeding(engine: LocalTorrentEngine, private: Boolean = false,
                        tracker: String? = null): Pair<LocalTransferStatus, ByteArray> {
        val parent = temp.newFolder()
        val file = File(parent, "shared.bin").apply { writeBytes(payload) }
        val builder = TorrentBuilder().path(file).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
        if (private) builder.setPrivate(true)
        if (tracker != null) builder.addTracker(tracker)
        val torrent = builder.generate().entry().bencode()
        val added = (engine.addStopped(torrent, parent) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.infoHash).outcome)
        waitFor(30_000, "seeding") { engine.status(added.infoHash)?.state == LocalTransferState.SEEDING }
        return requireNotNull(engine.status(added.infoHash)) to torrent
    }

    @Test fun aSharedTransferReachesAWebRtcPeerThroughWssSignalingAndStopsCleanly() {
        val signaling = SignalingService().also { closers += it }
        // An ordinary tracker already answering in the first tier must not keep browsers away.
        val ordinary = LoopbackTracker().also { closers += it }
        val seeder = engine()
        trustTestCertificate(seeder)
        val (row, torrent) = seeding(seeder, tracker = ordinary.announceUrl)
        waitFor(30_000, "ordinary announce") { ordinary.announces.get() >= 1 }
        assertEquals(LocalBrowserShareOutcome.NEEDS_ALL_TIERS, seeder.startBrowserSharing(row, signaling.url))
        assertTrue(seeder.setAnnouncePolicy(LocalAnnouncePolicy(allTiers = true)))
        assertEquals(LocalBrowserShareOutcome.STARTED, seeder.startBrowserSharing(row, signaling.url))
        waitFor(30_000, "seeder announce") { signaling.announcers.isNotEmpty() }

        val target = temp.newFolder("browser")
        val browser = SessionManager(false)
        browser.start(SessionParams(SettingsPack().listenInterfaces("127.0.0.1:0").apply {
            setEnableDht(false); setEnableLsd(false); setWebtorrentStunServer("")
            setBoolean(settings_pack.bool_types.validate_https_trackers.swigValue(), false)
        }))
        closers += AutoCloseable { browser.stop() }
        val params = AddTorrentParams()
        params.setTorrentInfo(TorrentInfo(torrent))
        params.setSavePath(target.absolutePath)
        params.setTrackers(listOf(signaling.url))
        params.setTrackerTiers(listOf(0))
        params.setFlags(torrent_flags_t())
        val error = error_code()
        val handle = browser.swig().add_torrent(params.swig(), error)
        assertEquals(0, error.value())
        waitFor(90_000, "WebRTC download") { handle.status().is_seeding }
        assertTrue(payload.contentEquals(File(target, "shared.bin").readBytes()))
        val shared = requireNotNull(seeder.browserSharing(row.infoHash))
        assertEquals("127.0.0.1", shared.host)
        assertTrue("$shared", shared.browserConnections >= 1 && shared.requestedHere)
        assertTrue(signaling.answersRelayed.get() >= 1)

        val exported = requireNotNull(seeder.exportTorrentFile(row.infoHash))
        assertFalse(String(exported, Charsets.ISO_8859_1).contains("wss://"))

        assertEquals(LocalBrowserShareOutcome.STOPPED, seeder.stopBrowserSharing(row.infoHash))
        assertNull(seeder.browserSharing(row.infoHash))
        assertEquals(1, seeder.status(row.infoHash)?.trackers?.total)
    }

    @Test fun refusedAddressesPrivateTorrentsAndProtectedNetworks() {
        val engine = engine()
        val (row, _) = seeding(engine)
        for (bad in listOf("ws://127.0.0.1:1/announce", "https://tracker.example/announce", "wss:///announce",
            "wss://user@tracker.example/announce", "wss://tracker.example/announce?k=1",
            "wss://tracker.example/announce#x", "wss://tracker.example/a b", "wss://" + "a".repeat(600)))
            assertEquals(bad, LocalBrowserShareOutcome.INVALID_ADDRESS, engine.startBrowserSharing(row, bad))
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

    @Test fun aRestartNeverResumesBrowserSharing() {
        val state = temp.newFolder("state")
        val first = engine(state)
        val (row, _) = seeding(first)
        assertEquals(LocalBrowserShareOutcome.STARTED, first.startBrowserSharing(row, "wss://tracker.example/announce"))
        assertTrue(first.saveResumeData() >= 1)
        first.close()
        val restarted = engine(state)
        assertTrue(restarted.restoreProblems.toString(), restarted.restoreProblems.isEmpty())
        assertNull(restarted.browserSharing(row.infoHash))
        assertEquals(0, restarted.status(row.infoHash)?.trackers?.total ?: 0)
    }

    /**
     * The WebTorrent signaling exchange (as bittorrent-tracker serves it) over TLS WebSockets:
     * announces carry offers, which go to the other peers of the swarm; answers go back by peer id.
     */
    private inner class SignalingService : AutoCloseable {
        private val socket: SSLServerSocket
        val announcers = CopyOnWriteArrayList<String>()
        val answersRelayed = java.util.concurrent.atomic.AtomicInteger()
        private val swarms = ConcurrentHashMap<String, ConcurrentHashMap<String, Peer>>()
        @Volatile private var open = true

        init {
            val dir = temp.newFolder("tls")
            val store = File(dir, "k.p12")
            val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
            val made = ProcessBuilder(keytool, "-genkeypair", "-alias", "s", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "1", "-dname", "CN=127.0.0.1", "-ext", "san=ip:127.0.0.1", "-storetype", "PKCS12",
                "-keystore", store.absolutePath, "-storepass", "changeit", "-keypass", "changeit")
                .redirectErrorStream(true).start()
            check(made.waitFor() == 0) { made.inputStream.readBytes().decodeToString() }
            val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, "changeit".toCharArray()) } }
            val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                .apply { init(keys, "changeit".toCharArray()) }
            val context = SSLContext.getInstance("TLS").apply { init(factory.keyManagers, null, null) }
            socket = context.serverSocketFactory.createServerSocket(0, 16, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
            Thread {
                while (open) {
                    val client = try { socket.accept() } catch (_: Exception) { break }
                    Thread { serve(client) }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }
        }

        val url = "wss://127.0.0.1:${socket.localPort}/announce"

        private inner class Peer(val socket: Socket) {
            private val out = socket.getOutputStream()
            @Synchronized fun send(text: String) {
                val body = text.toByteArray(Charsets.UTF_8)
                out.write(0x81)
                when {
                    body.size < 126 -> out.write(body.size)
                    body.size < 65_536 -> { out.write(126); out.write(body.size shr 8); out.write(body.size and 0xff) }
                    else -> { out.write(127); for (shift in 56 downTo 0 step 8) out.write((body.size.toLong() shr shift).toInt() and 0xff) }
                }
                out.write(body)
                out.flush()
            }
        }

        private fun serve(client: Socket) = client.use {
            val input = client.getInputStream().buffered()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append((input.read().takeIf { it >= 0 } ?: return).toChar())
            val key = head.lines().first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(':').trim()
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            client.getOutputStream().apply {
                write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray()); flush()
            }
            val peer = Peer(client)
            val message = java.io.ByteArrayOutputStream()
            while (open) {
                val first = input.read().takeIf { it >= 0 } ?: return
                val second = input.read().takeIf { it >= 0 } ?: return
                var length = (second and 0x7f).toLong()
                if (length == 126L) length = ((input.read() shl 8) or input.read()).toLong()
                else if (length == 127L) { length = 0; repeat(8) { length = (length shl 8) or input.read().toLong() } }
                val mask = if (second and 0x80 != 0) ByteArray(4) { input.read().toByte() } else null
                val data = ByteArray(length.toInt()).also { var at = 0; while (at < it.size) at += input.read(it, at, it.size - at) }
                if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                when (first and 0x0f) {
                    0x8 -> return
                    0x9 -> synchronized(peer) { client.getOutputStream().apply { write(0x8a); write(data.size); write(data); flush() } }
                    0x0, 0x1 -> {
                        message.write(data)
                        if (first and 0x80 != 0) { handle(peer, message.toString(Charsets.UTF_8)); message.reset() }
                    }
                }
            }
        }

        private fun handle(peer: Peer, text: String) {
            val json = JSONObject(text)
            if (json.optString("action") != "announce") return
            val hash = json.getString("info_hash")
            val id = json.getString("peer_id")
            val swarm = swarms.getOrPut(hash) { ConcurrentHashMap() }
            swarm[id] = peer
            announcers += id
            if (json.has("answer")) {
                val to = swarm[json.getString("to_peer_id")] ?: return
                to.send(JSONObject().put("action", "announce").put("answer", json.get("answer"))
                    .put("offer_id", json.get("offer_id")).put("peer_id", id).put("info_hash", hash).toString())
                answersRelayed.incrementAndGet()
                return
            }
            peer.send(JSONObject().put("action", "announce").put("interval", 120).put("info_hash", hash)
                .put("complete", 0).put("incomplete", swarm.size).toString())
            val offers = json.optJSONArray("offers") ?: return
            val others = swarm.filterKeys { it != id }.values.toList()
            for (i in 0 until minOf(offers.length(), others.size)) {
                val offer = offers.getJSONObject(i)
                others[i].send(JSONObject().put("action", "announce").put("offer", offer.get("offer"))
                    .put("offer_id", offer.get("offer_id")).put("peer_id", id).put("info_hash", hash).toString())
            }
        }

        override fun close() { open = false; socket.close() }
    }
}
