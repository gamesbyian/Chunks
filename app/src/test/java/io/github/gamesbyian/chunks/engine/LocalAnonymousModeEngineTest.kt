package io.github.gamesbyian.chunks.engine

import com.sun.net.httpserver.HttpServer
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.lang.ref.Reference
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.HexFormat
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runners.model.MultipleFailureException
import org.libtorrent4j.Entry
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
    @After fun stop() {
        val failures = mutableListOf<Throwable>()
        // Stop all owned engines even if one close or readback throws. JUnit retains
        // the original test failure together with any cleanup failures.
        engines.asReversed().forEach { engine ->
            runCatching {
                engine.close()
                requireStopped(engine)
            }.exceptionOrNull()?.let(failures::add)
        }
        runCatching { tracker?.stop(0) }.exceptionOrNull()?.let(failures::add)
        MultipleFailureException.assertEmpty(failures)
    }

    private fun requireStopped(engine: LocalTorrentEngine) {
        assertEquals("Owned native session is still readable", null, engine.anonymousMode())
        assertEquals("Owned native listener remains active", 0, engine.listenPort())
    }

    private fun engine(anonymous: Boolean = false) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, anonymousMode = anonymous
    )).also { engines += it; it.start() }

    private fun waitFor(timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for engine state")
            Thread.sleep(50)
        }
    }

    private fun startTracker(): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        tracker = server
        server.createContext("/announce") { exchange ->
            announces += (exchange.requestHeaders.getFirst("User-Agent") ?: "<none>") to exchange.requestURI.rawQuery
            val body = "d8:intervali1800e5:peers0:e".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        return "http://127.0.0.1:${server.address.port}/announce"
    }

    private fun payload(name: String, trackerUrl: String? = null, private: Boolean = false,
                        bytes: Int = 64 * 1024): Pair<File, ByteArray> {
        val root = File(temp.newFolder("seed-$name"), name).apply { mkdirs() }
        File(root, "data.bin").writeBytes(ByteArray(bytes).also { Random(name.hashCode().toLong()).nextBytes(it) })
        val builder = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).setPrivate(private)
        if (trackerUrl != null) builder.addTracker(trackerUrl)
        return root to builder.generate().entry().bencode()
    }

    /** The client name a separate leecher engine reports for [seeder] while connected. */
    private fun clientSeenByPeer(seeder: LocalTorrentEngine, name: String): String {
        val (root, torrent) = payload(name, bytes = 256 * 1024)
        val seed = (seeder.addStopped(torrent, root.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed).outcome)
        waitFor { seeder.status(seed)?.state == LocalTransferState.SEEDING }
        assertTrue(seeder.setUploadLimit(seed, 16L * 1024))
        val leecher = engine()
        val target = temp.newFolder("leech-$name")
        val hash = (leecher.addStopped(torrent, target) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
        assertTrue(leecher.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        // Observe after actual payload progress, not the first nonempty peer
        // identifier during initial connection. Do not wait for the expected
        // identity: the predicate is identical for ordinary and anonymous arms.
        var seen: String? = null
        var lastProgress = 0
        var lastPeers = 0
        var partial = false
        try {
            waitFor {
                val status = leecher.status(hash)
                lastProgress = status?.progressPpm?.coerceIn(0, 1_000_000) ?: 0
                val peers = leecher.connectedPeers(hash).orEmpty()
                lastPeers = peers.size.coerceAtMost(3)
                partial = status != null && status.error == null &&
                    status.doneBytes >= 16 * 1024L && lastProgress in 1..999_999
                if (partial) seen = peers.singleOrNull()?.client?.takeIf { it.isNotEmpty() }
                seen != null
            }
            waitFor { leecher.status(hash)?.progressPpm == 1_000_000 }
        } catch (failure: AssertionError) {
            throw AssertionError("CHUNKS_SAFE_DIAG anonymous-peer progress=$lastProgress peers=$lastPeers partial=$partial observed=${seen != null}", failure)
        }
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
        val ordinaryVersion = ordinary.startsWith("libtorrent/")
        val anonymousVersionHidden = !hidden.contains('/') && hidden != ordinary
        val anonymousIdentifiable = hidden.startsWith("libtorrent")
        assertTrue("CHUNKS_SAFE_DIAG anonymous-identity ordinaryVersion=$ordinaryVersion anonymousVersionHidden=$anonymousVersionHidden anonymousIdentifiable=$anonymousIdentifiable",
            ordinaryVersion && anonymousVersionHidden && anonymousIdentifiable)

        val ordinaryWire = extensionHandshakeVersion(engine(), "OrdinaryWire")
        val anonymousWire = extensionHandshakeVersion(engine(anonymous = true), "AnonymousWire")
        val ordinaryWireVersion = ordinaryWire?.startsWith("libtorrent/") == true
        val anonymousVersionOmitted = anonymousWire == null
        assertTrue("CHUNKS_SAFE_DIAG anonymous-wire ordinaryVersion=$ordinaryWireVersion anonymousVersionOmitted=$anonymousVersionOmitted",
            ordinaryWireVersion && anonymousVersionOmitted)
    }

    private fun extensionHandshakeVersion(seeder: LocalTorrentEngine, label: String): String? {
        val (root, torrent) = payload(label)
        val hash = (seeder.addStopped(torrent, root.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(hash).outcome)
        waitFor { seeder.status(hash)?.state == LocalTransferState.SEEDING }
        val infoHash = HexFormat.of().parseHex(hash)
        val protocol = "BitTorrent protocol".toByteArray(Charsets.US_ASCII)
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", seeder.listenPort()), 5_000)
            socket.soTimeout = 5_000
            val output = DataOutputStream(socket.getOutputStream())
            output.writeByte(protocol.size)
            output.write(protocol)
            // Advertise BEP 10 and leave all other extension bits clear.
            output.write(byteArrayOf(0, 0, 0, 0, 0, 0x10, 0, 0))
            output.write(infoHash)
            output.write("-QA0001-000000000001".toByteArray(Charsets.US_ASCII))
            output.flush()

            val input = DataInputStream(socket.getInputStream())
            assertEquals("Base handshake protocol length", protocol.size, input.readUnsignedByte())
            assertArrayEquals(protocol, ByteArray(protocol.size).also(input::readFully))
            val reserved = ByteArray(8).also(input::readFully)
            assertTrue("Base handshake advertises the extension protocol", reserved[5].toInt() and 0x10 != 0)
            assertArrayEquals(infoHash, ByteArray(infoHash.size).also(input::readFully))
            val peerId = ByteArray(20).also(input::readFully).toString(Charsets.US_ASCII)
            assertTrue("The base peer ID still identifies libtorrent", peerId.startsWith("-LT"))

            // Read the actual extension handshake after the base peer ID is available.
            // A missing extension handshake must fail even when testing the anonymous arm.
            repeat(8) {
                val length = input.readInt()
                assertTrue("Bounded loopback peer frame", length in 0..65_536)
                val message = ByteArray(length).also(input::readFully)
                if (message.size > 2 && message[0] == 20.toByte() && message[1] == 0.toByte()) {
                    val decoded = Entry.bdecode(message.copyOfRange(2, message.size))
                    try {
                        val dictionary = decoded.dictionary()
                        assertTrue("Extension handshake contains its message map", dictionary.containsKey("m"))
                        return dictionary["v"]?.string()
                    } finally {
                        Reference.reachabilityFence(decoded)
                    }
                }
            }
            throw AssertionError("Expected an extension handshake from the loopback seeder")
        }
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
        assertThrows(AssertionError::class.java) { requireStopped(engine) }
        assertTrue(engine.setAnonymousMode(true))
        assertEquals(true, engine.anonymousMode())
        assertTrue(engine.setAnonymousMode(false))
        assertEquals(false, engine.anonymousMode())
        assertEquals(true, engine(anonymous = true).anonymousMode())
        val stopped = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        assertEquals(null, stopped.anonymousMode())
        assertEquals(false, stopped.setAnonymousMode(true))
        if (System.getenv("CHUNKS_JVM_DIAGNOSTIC_NEGATIVE") == "anonymous-setting") {
            fail("Controlled negative at verified anonymous-mode readback")
        }
    }
}
