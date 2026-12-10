package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O073 with real libtorrent and a real HTTP proxy: peers and the HTTP tracker are reached only through the proxy
 * (`CONNECT`, Basic sign-in), a wrong sign-in or a stopped proxy moves no byte and never falls back to a direct
 * connection, nothing listens for incoming peers, and a UDP tracker, which an HTTP proxy cannot carry, is never
 * contacted directly.
 */
class LocalHttpPeerProxyEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val closers = ArrayList<AutoCloseable>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { closers.reversed().forEach { runCatching { it.close() } } }

    private fun engine(address: String, proxy: LocalPeerProxy? = null) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "$address:0", allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1,
        peerProxy = proxy)).also { it.start(); closers += AutoCloseable { it.close() } }

    private fun wait(timeoutMs: Long, what: () -> String = { "" }, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out ${what()}")
    }

    /** Records who opens a TCP connection to it, answering nothing useful. */
    private class TcpWitness(address: String) : AutoCloseable {
        val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(address, 0)) }
        val from = CopyOnWriteArrayList<String>()
        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = try { server.accept() } catch (_: Exception) { break }
                    from += s.inetAddress.hostAddress
                    runCatching { s.getInputStream().read(ByteArray(4096)); s.close() }
                }
            }
        }
        override fun close() = server.close()
    }

    /** Records every datagram that reaches it. */
    private class UdpWitness(address: String) : AutoCloseable {
        val socket = DatagramSocket(InetSocketAddress(address, 0))
        val from = CopyOnWriteArrayList<String>()
        init {
            thread(isDaemon = true) {
                val buffer = ByteArray(2048)
                while (!socket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try { socket.receive(packet) } catch (_: Exception) { break }
                    from += packet.address.hostAddress
                }
            }
        }
        override fun close() = socket.close()
    }

    @Test fun peersAndTrackersGoOnlyThroughTheHttpProxyAndUdpNeverLeaves() {
        val httpTracker = TcpWitness("127.0.0.8").also { closers += it }
        val udpTracker = UdpWitness("127.0.0.7").also { closers += it }
        val src = File(temp.newFolder("src"), "payload").apply { mkdirs() }
        File(src, "a.bin").writeBytes(ByteArray(2 * 1024 * 1024).also { Random(17).nextBytes(it) })
        val torrent = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addTracker("http://127.0.0.8:${httpTracker.server.localPort}/announce", 0)
            .addTracker("udp://127.0.0.7:${udpTracker.socket.localPort}/announce", 1)
            .generate().entry().bencode()
        // The seeder runs direct, so it gets the same info dictionary without trackers: every tracker contact is the device's.
        val trackerless = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val seeder = engine("127.0.0.2")
        val seed = (seeder.addStopped(trackerless, src.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        seeder.resume(seed)
        wait(30_000) { seeder.status(seed)?.state == LocalTransferState.SEEDING }
        val peer = InetSocketAddress("127.0.0.2", seeder.listenPort())
        fun seenBySeeder() = seeder.connectedPeers(seed).orEmpty().map { it.address }.toSet()

        val relay = TestHttpProxyServer("127.0.0.5", outbound = "127.0.0.6", user = "chunks", password = "right")
            .also { closers += it }

        val refused = engine("127.0.0.1", LocalPeerProxy("127.0.0.5", relay.port, "chunks", "wrong", LocalPeerProxy.Kind.HTTP))
        val refusedHash = (refused.addStopped(torrent, temp.newFolder("refused"), listOf(peer)) as LocalAddResult.AddedStopped)
            .status.infoHash
        refused.resume(refusedHash)
        wait(20_000, { "refusals=${relay.refusedAuth.get()}" }) { refused.connectPeer(refusedHash, peer); relay.refusedAuth.get() > 0 }
        repeat(30) { refused.connectPeer(refusedHash, peer); Thread.sleep(100) }
        assertFalse("no direct fallback after a refused sign-in", "127.0.0.1" in seenBySeeder())
        assertEquals(0L, refused.status(refusedHash)!!.doneBytes)
        refused.close()

        val proxy = LocalPeerProxy("127.0.0.5", relay.port, "chunks", "right", LocalPeerProxy.Kind.HTTP)
        val device = engine("127.0.0.1", proxy)
        assertEquals(proxy, device.peerProxy())
        assertEquals("no listen socket: incoming peers cannot reach this device directly", 0, device.listenPort())
        assertFalse(device.isDhtEnabled())
        assertFalse("toString never prints the password", proxy.toString().contains("right"))

        val hash = (device.addStopped(torrent, temp.newFolder("dl"), listOf(peer)) as LocalAddResult.AddedStopped).status.infoHash
        device.resume(hash)
        wait(60_000, { "state=${device.status(hash)?.state} seen=${seenBySeeder()} requests=${relay.requests}" }) {
            device.connectPeer(hash, peer); device.status(hash)?.state == LocalTransferState.SEEDING
        }
        val verified = device.status(hash)!!.doneBytes
        assertTrue("the relay tunnelled the peer: ${relay.connects}", relay.connects.any { it.endsWith(":${peer.port}") })
        assertFalse("the seeder never saw the device's own address", "127.0.0.1" in seenBySeeder())
        wait(20_000, { "tracker=${httpTracker.from} requests=${relay.requests}" }) { "127.0.0.6" in httpTracker.from }
        Thread.sleep(2_000)
        assertFalse("the HTTP tracker was never reached directly: ${httpTracker.from}", "127.0.0.1" in httpTracker.from)
        assertTrue("no datagram reached the UDP tracker: ${udpTracker.from}", udpTracker.from.isEmpty())

        // The proxy stops: another proxied device moves nothing and still never goes direct.
        val relayPort = relay.port
        relay.close()
        val down = engine("127.0.0.4", LocalPeerProxy("127.0.0.5", relayPort, kind = LocalPeerProxy.Kind.HTTP))
        val stranded = (down.addStopped(torrent, temp.newFolder("dl2"), listOf(peer)) as LocalAddResult.AddedStopped)
            .status.infoHash
        down.resume(stranded)
        repeat(50) { down.connectPeer(stranded, peer); Thread.sleep(100) }
        assertFalse("no direct fallback with the proxy down", "127.0.0.4" in seenBySeeder())
        assertFalse("127.0.0.4" in httpTracker.from)
        assertEquals(0L, down.status(stranded)!!.doneBytes)
        assertTrue("still no datagram to the UDP tracker: ${udpTracker.from}", udpTracker.from.isEmpty())

        println("CHUNKS_LOCAL_HTTP_PEER_PROXY: verified_through_proxy=$verified tunnels=${relay.connects.size} " +
            "wrong_password_refusals=${relay.refusedAuth.get()} direct_seen=false http_tracker_direct=false " +
            "udp_tracker_datagrams=0 proxy_down_bytes=0 listen_while_proxied=0")
    }
    /** Only a UDP tracker: proxied, it is skipped; the same torrent direct reaches it, so the witness can see one. */
    @Test fun aUdpOnlyTrackerIsSkippedThroughAnHttpProxyNotReachedDirectly() {
        val udpTracker = UdpWitness("127.0.0.7").also { closers += it }
        val src = File(temp.newFolder("src"), "payload").apply { mkdirs() }
        File(src, "a.bin").writeBytes(ByteArray(64 * 1024).also { Random(19).nextBytes(it) })
        val torrent = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addTracker("udp://127.0.0.7:${udpTracker.socket.localPort}/announce", 0)
            .generate().entry().bencode()
        val relay = TestHttpProxyServer("127.0.0.5", outbound = "127.0.0.6").also { closers += it }
        val device = engine("127.0.0.1", LocalPeerProxy("127.0.0.5", relay.port, kind = LocalPeerProxy.Kind.HTTP))
        val hash = (device.addStopped(torrent, temp.newFolder("dl")) as LocalAddResult.AddedStopped).status.infoHash
        device.resume(hash)
        Thread.sleep(8_000)
        assertTrue("no datagram while proxied: ${udpTracker.from}", udpTracker.from.isEmpty())

        val direct = engine("127.0.0.3")
        val control = (direct.addStopped(torrent, temp.newFolder("direct")) as LocalAddResult.AddedStopped).status.infoHash
        direct.resume(control)
        wait(20_000, { "datagrams=${udpTracker.from}" }) { "127.0.0.3" in udpTracker.from }
        assertFalse("the proxied device never sent one: ${udpTracker.from}", "127.0.0.1" in udpTracker.from)
        println("CHUNKS_LOCAL_HTTP_PROXY_UDP_TRACKER: proxied_datagrams=0 direct_control_reached=true")
    }
}
