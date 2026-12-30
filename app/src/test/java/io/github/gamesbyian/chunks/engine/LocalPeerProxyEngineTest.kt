package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F13.01 with real libtorrent and a real SOCKS5 relay: a proxied device reaches its peer only through the proxy
 * (the seeder sees the relay's outbound address, never the device's), a wrong sign-in or a stopped proxy moves no
 * byte and never falls back to a direct connection, nothing listens for incoming peers, DHT stays off, and the
 * proxy is refused while a direct transfer is running.
 */
class LocalPeerProxyEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val closers = ArrayList<AutoCloseable>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { closers.reversed().forEach { runCatching { it.close() } } }

    private fun engine(address: String, proxy: LocalPeerProxy? = null) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "$address:0", allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1,
        peerProxy = proxy, announcePolicy = LocalAnnouncePolicy(allTiers = true))).also { it.start(); closers += AutoCloseable { it.close() } }

    private fun wait(timeoutMs: Long, what: () -> String = { "" }, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out ${what()}")
    }

    @Test fun proxyNeverBroadensPeerChoicesAndClearingRestoresOnlyStartupPermissions() {
        val saved = LocalPeerTransports(acceptTcp = false, dialTcp = false)
        val live = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", transports = saved))
        closers += AutoCloseable { live.close() }
        live.start()
        val original = LocalTransportStatus(saved, false, saved)
        assertEquals(original, live.transportStatus())
        assertEquals(LocalPeerProxyChange.VERIFIED, live.setPeerProxy(LocalPeerProxy("127.0.0.5", 1080)))
        assertEquals(LocalTransportStatus(saved, true, LocalPeerTransports(false, false, false, false)),
            live.transportStatus())
        assertEquals(LocalPeerProxyChange.VERIFIED, live.setPeerProxy(null))
        assertEquals(original, live.transportStatus())
    }

    @Test fun peersGoOnlyThroughTheProxyAndNeverDirect() {
        val src = File(temp.newFolder("src"), "payload").apply { mkdirs() }
        File(src, "a.bin").writeBytes(ByteArray(2 * 1024 * 1024).also { Random(13).nextBytes(it) })
        val torrent = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val seeder = engine("127.0.0.2")
        val seed = (seeder.addStopped(torrent, src.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        seeder.resume(seed)
        wait(30_000) { seeder.status(seed)?.state == LocalTransferState.SEEDING }
        val peer = InetSocketAddress("127.0.0.2", seeder.listenPort())
        fun seenBySeeder() = seeder.connectedPeers(seed).orEmpty().map { it.address }.toSet()

        val relay = TestSocks5Server("127.0.0.5", outbound = "127.0.0.6", user = "chunks", password = "right")
            .also { closers += it }

        // A wrong password: the relay refuses the sign-in, and the device never connects to the seeder directly.
        val refused = engine("127.0.0.1", LocalPeerProxy("127.0.0.5", relay.port, "chunks", "wrong"))
        val refusedHash = (refused.addStopped(torrent, temp.newFolder("refused"), listOf(peer)) as LocalAddResult.AddedStopped)
            .status.infoHash
        refused.resume(refusedHash)
        wait(20_000, { "refusals=${relay.refusedAuth.get()}" }) { refused.connectPeer(refusedHash, peer); relay.refusedAuth.get() > 0 }
        repeat(30) { refused.connectPeer(refusedHash, peer); Thread.sleep(100) }
        assertFalse("no direct fallback after a refused sign-in", "127.0.0.1" in seenBySeeder())
        assertEquals(0L, refused.status(refusedHash)!!.doneBytes)
        refused.close()

        val proxy = LocalPeerProxy("127.0.0.5", relay.port, "chunks", "right")
        val device = engine("127.0.0.1", proxy)
        assertEquals(proxy, device.peerProxy())
        assertEquals("no listen socket: incoming peers cannot reach this device directly", 0, device.listenPort())
        assertFalse(device.isDhtEnabled())
        assertFalse("DHT is refused while proxied", device.setDhtEnabled(true, readbackTimeoutMs = 500))
        assertFalse("toString never prints the password", proxy.toString().contains("right"))

        val hash = (device.addStopped(torrent, temp.newFolder("dl"), listOf(peer)) as LocalAddResult.AddedStopped).status.infoHash
        device.resume(hash)
        wait(60_000, { "state=${device.status(hash)?.state} seen=${seenBySeeder()}" }) {
            device.connectPeer(hash, peer); device.status(hash)?.state == LocalTransferState.SEEDING
        }
        assertTrue("the relay carried the connection: ${relay.connects}", relay.connects.any { it.endsWith(":${peer.port}") })
        val seen = seenBySeeder()
        assertFalse("the seeder never saw the device's own address: $seen", "127.0.0.1" in seen)
        val verified = device.status(hash)!!.doneBytes

        // The proxy stops: another proxied device moves nothing and still never goes direct.
        val relayPort = relay.port
        relay.close()
        val down = engine("127.0.0.4", LocalPeerProxy("127.0.0.5", relayPort))
        val stranded = (down.addStopped(torrent, temp.newFolder("dl2"), listOf(peer)) as LocalAddResult.AddedStopped)
            .status.infoHash
        down.resume(stranded)
        repeat(50) { down.connectPeer(stranded, peer); Thread.sleep(100) }
        assertFalse("no direct fallback with the proxy down", "127.0.0.4" in seenBySeeder())
        assertEquals(0L, down.status(stranded)!!.doneBytes)

        // A proxy is refused while a direct transfer runs here; clearing one reads back and listens again.
        val direct = engine("127.0.0.3")
        val running = (direct.addStopped(torrent, temp.newFolder("direct"), listOf(peer)) as LocalAddResult.AddedStopped)
            .status.infoHash
        direct.resume(running)
        assertEquals("refused while a transfer is running", LocalPeerProxyChange.ACTIVE_TRANSFERS, direct.setPeerProxy(proxy))
        assertNull(direct.peerProxy())
        device.pause(hash)
        assertEquals(LocalPeerProxyChange.VERIFIED, device.setPeerProxy(null))
        assertNull(device.peerProxy())
        wait(10_000, { "listen=${device.listenPort()}" }) { device.listenPort() > 0 }
        println("CHUNKS_LOCAL_PEER_PROXY: verified_through_proxy=$verified relay_connects=${relay.connects.size} " +
            "wrong_password_refusals=${relay.refusedAuth.get()} direct_seen=false proxy_down_bytes=0 listen_while_proxied=0 " +
            "dht_refused=true refused_while_running=true cleared_listens=true")
    }

    /** O072: each choice sends exactly its own kind of connection through the relay, and the other directly. */
    @Test fun peersAndTrackersTakeTheRouteChosenForEach() {
        val src = File(temp.newFolder("split"), "payload").apply { mkdirs() }
        File(src, "a.bin").writeBytes(ByteArray(256 * 1024).also { Random(72).nextBytes(it) })
        val trackerSaw = java.util.concurrent.CopyOnWriteArraySet<String>()
        val webSeedSaw = java.util.concurrent.CopyOnWriteArraySet<String>()
        val udpSaw = java.util.concurrent.CopyOnWriteArraySet<String>()
        val http = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.2", 0), 0)
        http.createContext("/announce") { exchange ->
            trackerSaw += exchange.remoteAddress.address.hostAddress
            val body = "d8:intervali1800e5:peers0:e".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        http.createContext("/seed") { exchange ->
            webSeedSaw += exchange.remoteAddress.address.hostAddress
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        http.executor = java.util.concurrent.Executors.newCachedThreadPool()
        http.start()
        closers += AutoCloseable { http.stop(0) }
        val udp = java.net.DatagramSocket(InetSocketAddress("127.0.0.2", 0))
        closers += AutoCloseable { udp.close() }
        kotlin.concurrent.thread(isDaemon = true) {
            val packet = java.net.DatagramPacket(ByteArray(2048), 2048)
            try { while (true) { udp.receive(packet); udpSaw += packet.address.hostAddress } } catch (_: java.io.IOException) { }
        }
        val base = "http://127.0.0.2:${http.address.port}"
        val torrent = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addTracker("$base/announce", 0).addTracker("udp://127.0.0.2:${udp.localPort}/announce", 1)
            .generate().entry().bencode()
        // No peer has this one, so the engine must ask its web seed.
        val other = File(temp.newFolder("web"), "other").apply { mkdirs() }
        File(other, "b.bin").writeBytes(ByteArray(64 * 1024).also { Random(73).nextBytes(it) })
        val webOnly = TorrentBuilder().path(other).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addUrlSeed("$base/seed/").generate().entry().bencode()
        // Stands in for a peer: it only notes who connects.
        val peerSaw = java.util.concurrent.CopyOnWriteArraySet<String>()
        val listener = java.net.ServerSocket().apply { bind(InetSocketAddress("127.0.0.2", 0)) }
        closers += AutoCloseable { listener.close() }
        kotlin.concurrent.thread(isDaemon = true) {
            try { while (true) listener.accept().use { peerSaw += it.inetAddress.hostAddress } } catch (_: java.io.IOException) { }
        }
        val peer = InetSocketAddress("127.0.0.2", listener.localPort)
        val relay = TestSocks5Server("127.0.0.5", outbound = "127.0.0.6").also { closers += it }

        for (carries in LocalPeerProxy.Carries.entries) {
            val proxy = LocalPeerProxy("127.0.0.5", relay.port, carries = carries)
            val device = engine("127.0.0.1", proxy)
            assertEquals(proxy, device.peerProxy())
            if (carries.peers) assertEquals("nothing listens for $carries", 0, device.listenPort())
            assertEquals("incoming peers stay off for $carries",
                LocalTransportStatus(LocalPeerTransports(), true, LocalPeerTransports(false, false, true, false)),
                device.transportStatus())
            assertFalse(device.isDhtEnabled())
            peerSaw.clear(); trackerSaw.clear(); webSeedSaw.clear(); udpSaw.clear()
            val hash = (device.addStopped(torrent, temp.newFolder("dl-$carries"), listOf(peer)) as LocalAddResult.AddedStopped)
                .status.infoHash
            device.resume(hash)
            device.resume((device.addStopped(webOnly, temp.newFolder("web-$carries")) as LocalAddResult.AddedStopped).status.infoHash)
            wait(60_000, { "$carries peers=$peerSaw tracker=$trackerSaw web=$webSeedSaw udp=$udpSaw" }) {
                device.connectPeer(hash, peer)
                peerSaw.isNotEmpty() && trackerSaw.isNotEmpty() && webSeedSaw.isNotEmpty()
            }
            Thread.sleep(3_000)
            println("CHUNKS_PROXY_CARRIES: $carries peers=$peerSaw tracker=$trackerSaw web=$webSeedSaw udp=$udpSaw")
            val proxied = setOf("127.0.0.6")
            val direct = setOf("127.0.0.1")
            assertEquals("$carries peers", if (carries.peers) proxied else direct, peerSaw.toSet())
            assertEquals("$carries web seed", if (carries.peers) proxied else direct, webSeedSaw.toSet())
            assertEquals("$carries tracker", if (carries.trackers) proxied else direct, trackerSaw.toSet())
            device.close()
        }
    }
}
