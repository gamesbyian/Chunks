package io.github.gamesbyian.chunks.engine

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.Collections
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O224 (NATIVE-ENGINE-CAPABILITIES): what libtorrent anonymous mode actually changes on the pinned native
 * engine, observed from outside the engine: the client name a separate peer engine is told, and the
 * User-Agent and peer id a loopback HTTP tracker receives, for a public and a private torrent.
 */
class LocalAnonymousModeEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()
    private var tracker: HttpServer? = null
    private val announces: MutableList<Pair<String, String>> = Collections.synchronizedList(ArrayList())

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } }; tracker?.stop(0) }

    private fun engine(anonymous: Boolean = false) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, anonymousMode = anonymous
    )).also { it.start(); engines += it }

    private fun waitFor(timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for engine state")
            Thread.sleep(50)
        }
    }

    private fun startTracker(): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/announce") { exchange ->
            announces += (exchange.requestHeaders.getFirst("User-Agent") ?: "<none>") to exchange.requestURI.rawQuery
            val body = "d8:intervali1800e5:peers0:e".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        tracker = server
        return "http://127.0.0.1:${server.address.port}/announce"
    }

    private fun payload(name: String, trackerUrl: String? = null, private: Boolean = false): Pair<File, ByteArray> {
        val root = File(temp.newFolder("seed-$name"), name).apply { mkdirs() }
        File(root, "data.bin").writeBytes(ByteArray(64 * 1024).also { Random(name.hashCode().toLong()).nextBytes(it) })
        val builder = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).setPrivate(private)
        if (trackerUrl != null) builder.addTracker(trackerUrl)
        return root to builder.generate().entry().bencode()
    }

    /** The client name a separate leecher engine reports for [seeder] while connected. */
    private fun clientSeenByPeer(seeder: LocalTorrentEngine, name: String): String {
        val (root, torrent) = payload(name)
        val seed = (seeder.addStopped(torrent, root.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed).outcome)
        waitFor { seeder.status(seed)?.state == LocalTransferState.SEEDING }
        assertTrue(seeder.setUploadLimit(seed, 16L * 1024))
        val leecher = engine()
        val target = temp.newFolder("leech-$name")
        val hash = (leecher.addStopped(torrent, target) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
        assertTrue(leecher.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        var seen: String? = null
        waitFor { leecher.connectedPeers(hash).orEmpty().firstOrNull()?.client?.takeIf { it.isNotEmpty() || seen != null }
            ?.let { seen = it } != null || leecher.status(hash)?.progressPpm == 1_000_000 }
        waitFor { leecher.status(hash)?.progressPpm == 1_000_000 }
        assertTrue(leecher.flushCompletedForLibraryRead(hash, timeoutMs = 20_000L))
        assertArrayEquals(File(root, "data.bin").readBytes(), File(target, "$name/data.bin").readBytes())
        return requireNotNull(seen) { "the peer was never observed connected" }
    }

    /**
     * Peers: anonymous mode drops the client version string from the extension handshake, but the
     * peer id still carries libtorrent's fingerprint, which a peer decodes into the client name.
     * The Options wording states exactly this limit; a native change that alters it fails here.
     */
    @Test fun peersNoLongerGetTheVersionStringButStillIdentifyLibtorrentFromThePeerId() {
        val ordinary = clientSeenByPeer(engine(anonymous = false), "Ordinary")
        val hidden = clientSeenByPeer(engine(anonymous = true), "Anonymous")
        assertTrue("ordinary handshake version string: $ordinary", ordinary.startsWith("libtorrent/"))
        assertTrue("no handshake version string: $hidden", !hidden.contains('/') && hidden != ordinary)
        assertTrue("still identifiable from the peer id: $hidden", hidden.startsWith("libtorrent"))
    }

    /**
     * Trackers: a public torrent's announce uses a generic User-Agent once anonymous mode is on (here
     * switched on at runtime, for torrents announced afterwards); a private torrent keeps the real
     * User-Agent; the peer id keeps its libtorrent prefix in every case.
     */
    @Test fun publicAnnouncesUseAGenericUserAgentWhilePrivateOnesAndThePeerIdStillIdentifyTheClient() {
        val url = startTracker()
        fun announce(engine: LocalTorrentEngine, label: String, private: Boolean): Pair<String, String> {
            announces.clear()
            val (root, torrent) = payload(label, url, private)
            val hash = (engine.addStopped(torrent, root.parentFile) as LocalAddResult.AddedStopped).status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            waitFor { announces.isNotEmpty() }
            val (agent, query) = announces.first()
            return agent to requireNotNull(Regex("peer_id=([^&]*)").find(query)).groupValues[1]
        }
        val engine = engine(anonymous = false)
        val (ordinaryAgent, ordinaryId) = announce(engine, "public-ordinary", private = false)
        assertTrue(ordinaryAgent, ordinaryAgent.startsWith("libtorrent/"))
        assertTrue(engine.setAnonymousMode(true))
        val (publicAgent, publicId) = announce(engine, "public-anonymous", private = false)
        assertTrue("generic User-Agent: $publicAgent", !publicAgent.contains("libtorrent", ignoreCase = true))
        val (privateAgent, privateId) = announce(engine(anonymous = true), "private-anonymous", private = true)
        assertTrue("private trackers still get the real User-Agent: $privateAgent", privateAgent.startsWith("libtorrent/"))
        for (id in listOf(ordinaryId, publicId, privateId)) assertTrue("peer id keeps the client prefix: $id", id.startsWith("-LT"))
    }

    @Test fun theSettingReadsBackAtStartAndAtRuntime() {
        val engine = engine()
        assertEquals(false, engine.anonymousMode())
        assertTrue(engine.setAnonymousMode(true))
        assertEquals(true, engine.anonymousMode())
        assertTrue(engine.setAnonymousMode(false))
        assertEquals(false, engine.anonymousMode())
        assertEquals(true, engine(anonymous = true).anonymousMode())
        val stopped = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        assertEquals(null, stopped.anonymousMode())
        assertEquals(false, stopped.setAnonymousMode(true))
    }
}
