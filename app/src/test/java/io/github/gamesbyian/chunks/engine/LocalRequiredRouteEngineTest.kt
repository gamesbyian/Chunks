package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
 * O074 / F13.03 with real libtorrent. Loopback aliases stand in for a VPN's interface addresses: the device is
 * told to listen on 127.0.0.1 (its "physical" address), but a required route binds it to the route address, so
 * the seeder must see only that address. A held route and a route whose address the device does not own move no
 * byte and are never seen. A rotation ends connections from the old address and continues from the new one.
 */
class LocalRequiredRouteEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val closers = ArrayList<AutoCloseable>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { closers.reversed().forEach { runCatching { it.close() } } }

    private fun engine(listen: String, route: LocalRequiredRoute? = null, proxy: LocalPeerProxy? = null,
                       rateLimitLocal: Boolean = false, enablePortMapping: Boolean = false) =
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "$listen:0", allowMultipleConnectionsPerIp = true,
            minReconnectSeconds = 1, requiredRoute = route, peerProxy = proxy, rateLimitLocalPeers = rateLimitLocal,
            enablePortMapping = enablePortMapping))
            .also { it.start(); closers += AutoCloseable { it.close() } }

    private fun wait(timeoutMs: Long, what: () -> String = { "" }, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out ${what()}")
    }

    private fun route(vararg addresses: String) = requireNotNull(LocalRequiredRoute.of(addresses.toList()))

    @Test fun unverifiedRouteAllowsReadAndStopButAdmitsNoNewConnections() {
        val source = temp.newFile("route-pending.bin").apply { writeBytes(ByteArray(32_768) { 5 }) }
        val torrent = TorrentBuilder().path(source).pieceSize(16_384)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val live = engine("127.0.0.1")
        val row = (live.addStopped(torrent, temp.newFolder("route-pending")) as LocalAddResult.AddedStopped).status
        val workers = Executors.newFixedThreadPool(2)
        try {
            val routeChange = workers.submit<Boolean> { live.setRequiredRoute(route("192.0.2.7"), 4_000) }
            wait(1_500) { live.requiredRoute() == LocalRequiredRoute.HELD && !routeChange.isDone }
            workers.submit {
                assertTrue(requireNotNull(live.status(row.infoHash)).stopped)
                assertEquals(LocalCommandOutcome.VERIFIED, live.pause(row.infoHash).outcome)
                assertEquals(LocalCommandOutcome.REFUSED, live.resume(row.infoHash).outcome)
                assertFalse(live.connectPeer(row.infoHash, InetSocketAddress("127.0.0.1", 1)))
                assertEquals(LocalPeerProxyChange.REFUSED, live.setPeerProxy(LocalPeerProxy("127.0.0.1", 1)))
                assertFalse(live.setRequiredRoute(null))
            }.get(2, TimeUnit.SECONDS)
            assertFalse(routeChange.isDone)
            assertFalse(routeChange.get(5, TimeUnit.SECONDS))
            assertEquals(LocalRequiredRoute.HELD, live.requiredRoute())
            assertTrue(live.setRequiredRoute(route("127.0.0.7")))
        } finally {
            workers.shutdownNow()
        }
    }

    @Test fun peersUseOnlyTheRequiredRouteAndAHeldOrVanishedRouteNeverFallsBack() {
        val src = File(temp.newFolder("src"), "payload").apply { mkdirs() }
        File(src, "a.bin").writeBytes(ByteArray(4 * 1024 * 1024).also { Random(74).nextBytes(it) })
        val torrent = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val seeder = engine("127.0.0.2", rateLimitLocal = true)
        val seed = (seeder.addStopped(torrent, src.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        seeder.resume(seed)
        wait(30_000) { seeder.status(seed)?.state == LocalTransferState.SEEDING }
        val peer = InetSocketAddress("127.0.0.2", seeder.listenPort())
        val everSeen = HashSet<String>()
        fun seen(): Set<String> = seeder.connectedPeers(seed).orEmpty().map { it.address }.toSet().also { everSeen += it }

        // Held from the start: paused, not listening, and no byte moves however often a peer is offered.
        val held = engine("127.0.0.1", LocalRequiredRoute.HELD)
        assertEquals(LocalRequiredRoute.HELD, held.requiredRoute())
        assertEquals("nothing listens while held", 0, held.listenPort())
        val heldHash = (held.addStopped(torrent, temp.newFolder("held"), listOf(peer)) as LocalAddResult.AddedStopped)
            .status.infoHash
        val heldStart = held.resume(heldHash)
        assertEquals("Start is held while the route is", LocalCommandOutcome.REFUSED, heldStart.outcome)
        assertTrue("${heldStart.refusalReason}", heldStart.refusalReason!!.startsWith("Waiting for a VPN."))
        repeat(40) { held.connectPeer(heldHash, peer); seen(); Thread.sleep(100) }
        assertEquals(0L, held.status(heldHash)!!.doneBytes)

        // A route whose address this device does not own (a VPN that already disconnected) is held, never direct.
        val vanished = engine("127.0.0.1", route("192.0.2.7"))
        assertEquals("an address the device does not own fails closed to held",
            LocalRequiredRoute.HELD, vanished.requiredRoute())
        val vanishedHash = (vanished.addStopped(torrent, temp.newFolder("vanished"), listOf(peer)) as
            LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.REFUSED, vanished.resume(vanishedHash).outcome)
        repeat(30) { vanished.connectPeer(vanishedHash, peer); seen(); Thread.sleep(100) }
        assertEquals(0L, vanished.status(vanishedHash)!!.doneBytes)
        assertFalse("never seen from the device's physical address: $everSeen", "127.0.0.1" in everSeen)

        // Bound: the seeder sees only the route address, slowly enough to rotate mid-transfer.
        seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 256 * 1024))
        val device = engine("127.0.0.1", route("127.0.0.7"))
        assertEquals(route("127.0.0.7"), device.requiredRoute())
        assertTrue("listening on the route address", device.listenPort() > 0)
        val hash = (device.addStopped(torrent, temp.newFolder("dl"), listOf(peer)) as LocalAddResult.AddedStopped)
            .status.infoHash
        device.resume(hash)
        wait(30_000, { "seen=${seen()} done=${device.status(hash)?.doneBytes}" }) {
            device.connectPeer(hash, peer); "127.0.0.7" in seen() && device.status(hash)!!.doneBytes > 0 }
        // Held mid-transfer (the VPN went away): connections end at once and no byte moves while held.
        assertTrue(device.setRequiredRoute(LocalRequiredRoute.HELD))
        assertEquals(0, device.listenPort())
        wait(10_000, { "seen=${seen()}" }) { "127.0.0.7" !in seen() }
        val frozen = device.status(hash)!!.doneBytes
        val seenWhileHeld = HashSet<String>()
        repeat(30) { device.connectPeer(hash, peer); seenWhileHeld += seen(); Thread.sleep(100) }
        assertEquals("no byte while held", frozen, device.status(hash)!!.doneBytes)
        assertFalse("not seen while held: $seenWhileHeld", seenWhileHeld.any { it.startsWith("127.0.0.") && it != "127.0.0.2" })
        val beforeRotation = frozen

        // Rotation onto the VPN's new address: the transfer continues only from the new one.
        assertTrue(device.setRequiredRoute(route("127.0.0.8")))
        assertEquals(route("127.0.0.8"), device.requiredRoute())
        wait(20_000, { "seen=${seen()}" }) { device.connectPeer(hash, peer); val now = seen()
            "127.0.0.8" in now && "127.0.0.7" !in now }
        val afterRotationSeen = HashSet<String>()
        wait(90_000, { "state=${device.status(hash)?.state} seen=${seen()}" }) {
            device.connectPeer(hash, peer); afterRotationSeen += seen(); device.status(hash)?.state == LocalTransferState.SEEDING
        }
        assertFalse("no connection from the old address after rotation: $afterRotationSeen", "127.0.0.7" in afterRotationSeen)
        val verified = device.status(hash)!!.doneBytes
        assertTrue("moved bytes before and after rotation", beforeRotation > 0 && verified > beforeRotation)

        // The held device is released onto a route and completes from that address alone.
        // Still slowed down: at full speed the whole file can arrive between two looks at the connected addresses.
        seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 2 * 1024 * 1024))
        assertTrue(held.setRequiredRoute(route("127.0.0.9")))
        assertEquals(LocalCommandOutcome.VERIFIED, held.resume(heldHash).outcome)
        wait(60_000, { "state=${held.status(heldHash)?.state}" }) {
            held.connectPeer(heldHash, peer); seen(); held.status(heldHash)?.state == LocalTransferState.SEEDING
        }
        assertTrue("came from the route address: $everSeen", "127.0.0.9" in everSeen)
        assertFalse("the physical address was never used: $everSeen", "127.0.0.1" in everSeen)

        // Holding a running transfer stops every byte at once.
        assertTrue(held.setRequiredRoute(LocalRequiredRoute.HELD))
        assertEquals(0, held.listenPort())
        wait(10_000, { "seen=${seen()}" }) { "127.0.0.9" !in seen() }

        // A peer proxy and a required route are never composed, in either order.
        val proxy = LocalPeerProxy("127.0.0.5", 1)
        assertFalse("a route is refused while a proxy is set", engine("127.0.0.3", proxy = proxy).setRequiredRoute(route("127.0.0.3")))
        val bound = engine("127.0.0.1", route("127.0.0.4"), enablePortMapping = true)
        assertEquals("a proxy is refused while a route is required", LocalPeerProxyChange.REFUSED, bound.setPeerProxy(proxy))
        val boundHash = (bound.addStopped(torrent, temp.newFolder("bound")) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalPeerProxyChange.VERIFIED, bound.setPeerProxy(null))
        assertEquals(route("127.0.0.4"), bound.requiredRoute())
        assertFalse("clearing an absent proxy must leave VPN port mapping off",
            requireNotNull(bound.reachability(boundHash)).portMappingEnabled)
        assertTrue(runCatching { LocalEngineConfig(requiredRoute = LocalRequiredRoute.HELD, peerProxy = proxy) }.isFailure)

        // Clearing the requirement reads back and listens on the device's own address again.
        assertTrue(held.setRequiredRoute(null))
        assertNull(held.requiredRoute())
        wait(10_000, { "listen=${held.listenPort()}" }) { held.listenPort() > 0 }
        println("CHUNKS_LOCAL_REQUIRED_ROUTE: verified_through_route=$verified bytes_before_rotation=$beforeRotation " +
            "held_mid_transfer_bytes=0 held_bytes=0 vanished_bytes=0 physical_seen=false old_after_rotation=false released_seen=true " +
            "proxy_refused=true cleared_listens=true")
    }

    @Test fun onlyExactLiteralAddressesMakeARoute() {
        assertNull(LocalRequiredRoute.of(listOf("vpn.example")))
        assertNull(LocalRequiredRoute.of(listOf("0.0.0.0")))
        assertNull(LocalRequiredRoute.of(listOf("::")))
        assertNull(LocalRequiredRoute.of(listOf("224.0.0.1")))
        assertNull(LocalRequiredRoute.of(listOf("fe80::1%tun0")))
        assertNull("the hold address itself is never a route", LocalRequiredRoute.of(listOf(LocalRequiredRoute.UNOWNED)))
        assertNull(LocalRequiredRoute.of((1..9).map { "10.0.0.$it" }))
        val r = requireNotNull(LocalRequiredRoute.of(listOf("10.8.0.2", "FD00::2", "10.8.0.2")))
        assertEquals(listOf("10.8.0.2", "fd00:0:0:0:0:0:0:2"), r.addresses)
        assertEquals("10.8.0.2:6881,[fd00:0:0:0:0:0:0:2]:6881", r.listenInterfaces(6881))
        assertEquals("10.8.0.2,fd00:0:0:0:0:0:0:2", r.outgoingInterfaces)
        assertTrue(LocalRequiredRoute.HELD.held)
        assertEquals("", LocalRequiredRoute.HELD.listenInterfaces(6881))
        assertEquals(LocalRequiredRoute.UNOWNED, LocalRequiredRoute.HELD.outgoingInterfaces)
        assertEquals(6881, LocalRequiredRoute.portOf("0.0.0.0:6881,[::]:6881"))
        assertEquals(0, LocalRequiredRoute.portOf("garbage"))
    }
}
