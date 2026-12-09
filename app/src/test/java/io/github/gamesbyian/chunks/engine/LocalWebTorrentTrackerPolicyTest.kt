package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.torrent_flags_t

/**
 * Dependency assurance #2660: libtorrent4j 2.1.0-39 compiles in WebTorrent (ws/wss trackers that
 * signal WebRTC data channels over DTLS) against an embedded OpenSSL 3.5.5 that lacks the 3.5.8 and
 * 3.5.9 DTLS fixes. The oracle proves the unfiltered native session really dials a magnet's ws://
 * tracker; the engine tests prove Chunks never hands one to the native session, from a magnet or
 * from resume data, while its http tracker still announces.
 */
class LocalWebTorrentTrackerPolicyTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = mutableListOf<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun close() = engines.forEach { it.close() }

    /** Loopback TCP listener that records the first request line block of every connection. */
    private class WebSocketProbe : AutoCloseable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 250 }
        val requests = CopyOnWriteArrayList<String>()
        @Volatile private var open = true
        private val thread = Thread {
            while (open) {
                try {
                    socket.accept().use { client ->
                        client.soTimeout = 2_000
                        val head = StringBuilder()
                        val input = client.getInputStream()
                        try {
                            while (!head.endsWith("\r\n\r\n") && head.length < 8_192) {
                                val next = input.read()
                                if (next < 0) break
                                head.append(next.toChar())
                            }
                        } catch (_: SocketTimeoutException) {}
                        requests += head.toString()
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: java.io.IOException) { if (open) throw IllegalStateException("probe failed") }
            }
        }.apply { isDaemon = true; start() }
        val url = "ws://127.0.0.1:${socket.localPort}/announce"
        override fun close() { open = false; socket.close(); thread.join(2_000) }
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting")
            Thread.sleep(100)
        }
    }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, stateDirectory = state
    )).also { it.start(); engines += it }

    private fun magnet(vararg trackers: String) = "magnet:?xt=urn:btih:" + "7".repeat(40) +
        trackers.joinToString("") { "&tr=" + java.net.URLEncoder.encode(it, "UTF-8") }

    @Test fun theUnfilteredNativeSessionDialsAMagnetsWebSocketTracker() {
        WebSocketProbe().use { probe ->
            val manager = SessionManager(false)
            manager.start(SessionParams(SettingsPack().listenInterfaces("127.0.0.1:0").also {
                it.setEnableDht(false); it.setEnableLsd(false)
            }))
            try {
                val params = AddTorrentParams.parseMagnetUri(magnet(probe.url))
                params.setSavePath(temp.newFolder("oracle").absolutePath)
                params.setFlags(torrent_flags_t())
                val error = error_code()
                val handle = manager.swig().add_torrent(params.swig(), error)
                assertEquals(0, error.value())
                assertTrue(handle.is_valid)
                waitFor(30_000) { probe.requests.isNotEmpty() }
                assertTrue("libtorrent opens a WebTorrent (WebSocket) tracker session: ${probe.requests}",
                    probe.requests.any { it.contains("websocket", ignoreCase = true) })
            } finally {
                manager.stop()
            }
        }
    }

    @Test fun aMagnetsWebSocketTrackersNeverReachTheNativeSessionWhileItsHttpTrackerAnnounces() {
        WebSocketProbe().use { probe ->
            LoopbackTracker().use { tracker ->
                val engine = engine()
                val added = engine.addMagnet(magnet(probe.url, tracker.announceUrl,
                    probe.url.replace("ws://", "wss://")), temp.newFolder("magnet"))
                assertTrue("$added", added is LocalAddResult.FetchingMetadata)
                waitFor(30_000) { tracker.announces.get() >= 1 }
                Thread.sleep(3_000)
                assertEquals("No WebTorrent tracker connection may be opened", emptyList<String>(), probe.requests)
                assertEquals(1, engine.status("7".repeat(40))?.trackers?.total)
            }
        }
    }

    @Test fun resumeDataCarryingAWebSocketTrackerIsRestoredWithoutIt() {
        WebSocketProbe().use { probe ->
            LoopbackTracker().use { tracker ->
                val state = temp.newFolder("state")
                val first = engine(state)
                val parent = temp.newFolder("seed")
                val root = File(parent, "WebTorrent policy fixture").apply { mkdirs() }
                File(root, "payload.bin").writeBytes(ByteArray(64_000) { (it % 251).toByte() })
                val torrent = org.libtorrent4j.TorrentBuilder().path(root).pieceSize(16 * 1024)
                    .flags(org.libtorrent4j.TorrentBuilder.V1_ONLY).addTracker(tracker.announceUrl)
                    .generate().entry().bencode()
                val status = (first.addStopped(torrent, parent) as LocalAddResult.AddedStopped).status
                assertTrue(first.saveResumeData() >= 1)
                first.close()
                // Rewrite the saved record as an earlier build would have kept a magnet's ws:// tracker.
                LocalResumeStore.open(state, LocalResumeDirectoryInventory.prepare(state)).use { store ->
                    val key = status.infoHash
                    val error = error_code()
                    val raw = org.libtorrent4j.swig.libtorrent.read_resume_data_ex(
                        org.libtorrent4j.Vectors.bytes2byte_vector(requireNotNull(store.current(key))), error)
                    assertEquals(0, error.value())
                    val params = AddTorrentParams(raw)
                    params.trackers = params.trackers + probe.url
                    params.trackerTiers = params.trackerTiers.let { if (it.isEmpty()) listOf(0, 1) else it + 1 }
                    store.save(key, AddTorrentParams.writeResumeDataBuf(params))
                }

                val restarted = engine(state)
                assertTrue(restarted.restoreProblems.toString(), restarted.restoreProblems.isEmpty())
                assertEquals(1, restarted.status(status.infoHash)?.trackers?.total)
                val before = tracker.announces.get()
                assertEquals(LocalCommandOutcome.VERIFIED, restarted.resume(status.infoHash).outcome)
                waitFor(30_000) { tracker.announces.get() > before }
                Thread.sleep(3_000)
                assertEquals(emptyList<String>(), probe.requests)
            }
        }
    }

    @Test fun admissionKeepsOnlyHttpAndUdpTrackersWithTheirTiers() {
        val engine = engine()
        val params = AddTorrentParams()
        params.trackers = listOf("ws://a/x", "http://b/announce", "wss://c/x", "udp://d:80/announce",
            "WSS://e/x", "https://f/announce")
        params.trackerTiers = listOf(0, 0, 1, 1, 2, 2)
        engine.admitNativeTrackersOnly(params)
        assertEquals(listOf("http://b/announce", "udp://d:80/announce", "https://f/announce"), params.trackers)
        assertEquals(listOf(0, 1, 2), params.trackerTiers)
        assertFalse(engine.nativeTrackerUrlAdmitted("ws://127.0.0.1/announce"))
        assertFalse(engine.nativeTrackerUrlAdmitted("wss://tracker.example.invalid/announce"))
        assertTrue(engine.nativeTrackerUrlAdmitted("udp://tracker.example.invalid:6969/announce"))
    }
}
