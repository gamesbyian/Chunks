package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.LocalReachability
import io.github.gamesbyian.chunks.model.LocalReachability.AddressKind
import io.github.gamesbyian.chunks.model.localReachabilityLines
import java.io.File
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F08.07 against real libtorrent on loopback. The seeder is reached on its listen port, so it reports one
 * INCOMING peer from a private (loopback) address, which is reachability from this host only, never "from the
 * internet". The leecher connected OUT, so it reports no incoming peer, and that is unknown, not blocked.
 */
class LocalReachabilityTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = NativeEngineFixtures()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() = engines.close()

    private fun engine() = engines.start(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true))

    private fun wait(timeoutMs: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out")
    }

    @Test fun listenerAndRouterReportsAreShownWithoutAClaimOfReachability() {
        val lines = localReachabilityLines(LocalReachability(6881, true, 0, 0, 0, 0, false,
            listeners = listOf(LocalReachability.Listener("TCP", "IPv4"), LocalReachability.Listener("uTP", "IPv6", "address in use")),
            mappings = listOf(LocalReachability.Mapping("UPnP", "TCP", 6881),
                LocalReachability.Mapping("NAT-PMP", null, null, "unsupported"))))
        assertTrue("Listening sockets the engine opened: TCP IPv4." in lines)
        assertTrue("The engine could not open a uTP IPv6 socket: address in use" in lines)
        assertTrue("The router reported UPnP mapping of TCP port 6881." in lines)
        assertTrue("NAT-PMP port mapping failed: unsupported" in lines)
        assertTrue("A router mapping does not prove that the internet can reach this device." in lines)
        assertTrue("Automatic port mapping (UPnP/NAT-PMP) is on. No router answer has been reported." in
            localReachabilityLines(LocalReachability(6881, true, 0, 0, 0, 0, false)))
    }

    @Test fun startupFailureStillRetiresTheAcquiredNativeListener() {
        val startupFailure = IllegalStateException("Fixture setup failed after native startup")
        var startedEngine: LocalTorrentEngine? = null
        var primaryFailure: Throwable? = null
        try {
            val failure = assertThrows(IllegalStateException::class.java) {
                engines.start(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")) { engine ->
                    startedEngine = engine
                    engine.start()
                    wait(5_000) { engine.listenPort() > 0 }
                    throw startupFailure
                }
            }
            assertSame(startupFailure, failure)
            val peer = InetSocketAddress("127.0.0.1", requireNotNull(startedEngine).listenPort())
            Socket().use { it.connect(peer, 1_000) }
            engines.close()
            assertThrows(ConnectException::class.java) { Socket().use { it.connect(peer, 1_000) } }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            // Also retire the real socket if the ownership assertion detects a regression.
            runCatching { startedEngine?.close() }.exceptionOrNull()?.let { cleanupFailure ->
                primaryFailure?.addSuppressed(cleanupFailure) ?: throw cleanupFailure
            }
        }
    }

    @Test fun reachabilityAndImportedPeerAddressesRetainTheirOwnLiteralRules() {
        assertEquals(LocalReachability.AddressKind.UNKNOWN, LocalReachability.addressKind("001.002.003.004"))
        assertEquals("1.2.3.4", LocalPeerAddress.canonical("001.002.003.004"))
        assertEquals(0x01020304L, LocalPeerBlocklist.parseV4("001.002.003.004"))
        assertEquals(51413, LocalPeerAddress.endpoint("[::1]:51413")?.port)
        assertNull(LocalPeerAddress.endpoint("peer.example:51413"))
    }

    @Test fun addressKindsNeverLookUpANameAndCarrierNatIsNotPublic() {
        assertEquals(AddressKind.PUBLIC, LocalReachability.addressKind("8.8.8.8:6881"))
        assertEquals(AddressKind.PRIVATE, LocalReachability.addressKind("192.168.1.20:6881"))
        assertEquals(AddressKind.PRIVATE, LocalReachability.addressKind("10.0.0.5:1"))
        assertEquals(AddressKind.PRIVATE, LocalReachability.addressKind("127.0.0.1:51413"))
        assertEquals(AddressKind.PRIVATE, LocalReachability.addressKind("169.254.3.4:1"))
        assertEquals("carrier-grade NAT", AddressKind.PRIVATE, LocalReachability.addressKind("100.64.1.1:1"))
        assertEquals(AddressKind.PUBLIC, LocalReachability.addressKind("100.128.0.1:1"))
        assertEquals(AddressKind.PUBLIC, LocalReachability.addressKind("[2001:4860::8888]:6881"))
        assertEquals("unique local", AddressKind.PRIVATE, LocalReachability.addressKind("[fd12:3456::1]:6881"))
        assertEquals(AddressKind.PRIVATE, LocalReachability.addressKind("[::1]:6881"))
        assertEquals("a name is never resolved", AddressKind.UNKNOWN, LocalReachability.addressKind("example.com:80"))
        assertEquals(AddressKind.UNKNOWN, LocalReachability.addressKind(""))
        for (invalid in listOf("1", "127.1", "dead.beef", "256.0.0.1", "127.000.0.1", "[:::]"))
            assertEquals(invalid, AddressKind.UNKNOWN, LocalReachability.addressKind(invalid))
        // libtorrent4j's own TcpEndpoint format, seen from the real engine below.
        assertEquals(AddressKind.PRIVATE, LocalReachability.addressKind("tcp://127.0.0.1:39229"))
        assertEquals(AddressKind.PUBLIC, LocalReachability.addressKind("tcp://[2001:4860::8888]:6881"))
        assertEquals(AddressKind.UNKNOWN, LocalReachability.addressKind("tcp://"))
    }

    @Test fun linesSeparateTestedFromUnknownAndNeverClaimTheInternetFromLocalSuccess() {
        val local = localReachabilityLines(LocalReachability(6881, false, 3, 0, 2, 0, true))
        assertTrue(local.any { it.startsWith("Tested: 2 of them connected from a private or local address") })
        assertFalse(local.any { it.contains("from the internet for this transfer") })
        val public = localReachabilityLines(LocalReachability(6881, true, 1, 1, 0, 0, true))
        assertTrue(public.any { it.contains("accepted a connection from the internet for this transfer") })
        val none = localReachabilityLines(LocalReachability(null, false, 2, 0, 0, 0, false))
        assertEquals("This device is not listening for incoming peer connections right now.", none[0])
        assertTrue(none.any { it.startsWith("Unknown: no incoming connection has been seen.") })
        val earlier = localReachabilityLines(LocalReachability(6881, false, 0, 0, 0, 0, true))
        assertTrue(earlier.any { it.startsWith("Tested earlier:") })
    }

    @Test fun aBoundPortDoesNotOverrideDisabledIncomingConnections() {
        val lines = localReachabilityLines(LocalReachability(6881, false, 0, 0, 0, 0, false, incomingAllowed = false))
        assertTrue(lines.contains("Port 6881 is bound. Incoming TCP and uTP peers are disabled."))
        assertFalse(lines.any { "listening for peers" in it })
    }

    @Test fun theSeederSeesAnIncomingLoopbackPeerAndTheLeecherSeesNone() {
        val root = File(temp.newFolder("seed"), "payload").apply { mkdirs() }
        File(root, "a.bin").writeBytes(ByteArray(2 * 1024 * 1024).also { Random(907).nextBytes(it) })
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val seeder = engine()
        seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 64 * 1024))
        val hash = (seeder.addStopped(torrent, requireNotNull(root.parentFile)) as LocalAddResult.AddedStopped).status.infoHash
        seeder.resume(hash)
        wait(30_000) { seeder.status(hash)?.state == LocalTransferState.SEEDING }
        val alone = requireNotNull(seeder.reachability(hash))
        assertEquals(0, alone.incomingNow)
        assertFalse("no peer has connected in yet", alone.acceptedIncomingBefore)
        assertEquals(seeder.listenPort(), alone.listenPort)
        wait(30_000) { seeder.reachability(hash)?.listeners.orEmpty().any { it.transport == "TCP" && it.family == "IPv4" && it.error == null } }

        val leecher = engine()
        leecher.addStopped(torrent, temp.newFolder("leech"), listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())))
        leecher.resume(hash)
        wait(30_000) { (seeder.reachability(hash)?.incomingNow ?: 0) >= 1 && (leecher.reachability(hash)?.connectedPeers ?: 0) >= 1 }
        val seen = requireNotNull(seeder.reachability(hash))
        assertEquals(1, seen.connectedPeers)
        assertEquals(1, seen.traffic.single().incoming)
        assertEquals(0, seen.traffic.single().outgoing)
        assertTrue(seen.traffic.single().transport in listOf("TCP", "uTP"))
        assertTrue(localReachabilityLines(seen).any { "1 incoming · 0 outgoing" in it })
        assertFalse(localReachabilityLines(seen).any { "127.0.0.1" in it })
        assertEquals("loopback is private, never public", 1, seen.incomingFromPrivate)
        assertEquals(0, seen.incomingFromPublic)
        assertTrue(seen.acceptedIncomingBefore)
        val out = requireNotNull(leecher.reachability(hash))
        assertEquals(1, out.connectedPeers)
        assertEquals(1, out.traffic.single().outgoing)
        assertEquals(seen.traffic.single().transport, out.traffic.single().transport)
        assertEquals("the leecher connected out", 0, out.incomingNow)
        assertFalse(out.acceptedIncomingBefore)
        assertNull("an unregistered transfer has no reading", seeder.reachability("00".repeat(20)))
        println("CHUNKS_LOCAL_REACHABILITY: seeder incoming_private=${seen.incomingFromPrivate} " +
            "incoming_public=${seen.incomingFromPublic} leecher_incoming=${out.incomingNow}")
    }
}
