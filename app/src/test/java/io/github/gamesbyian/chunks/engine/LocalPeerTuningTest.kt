package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.PeerTuningDraft
import org.junit.Assert.*
import org.junit.Test

class LocalPeerTuningTest {
    @Test fun rejectDisabledDialingInvalidTimeoutsAndOverflow() {
        val draft = PeerTuningDraft(LocalPeerTuning())
        assertEquals(LocalPeerTuning(), draft.target())
        assertNull(draft.copy(incomingRequests = "0").target())
        assertNull(draft.copy(incomingRequests = "99999999999").target())
        assertNull(draft.copy(outgoingRequests = "0").target())
        assertNull(draft.copy(outgoingRequests = "99999999999").target())
        assertNull(draft.copy(pieceSeconds = "0").target())
        assertNull(draft.copy(pieceSeconds = "99999999999").target())
        assertNull(draft.copy(handshakeSeconds = "0").target())
        assertNull(draft.copy(inactiveSeconds = "0").target())
        assertNull(draft.copy(unchokeSeconds = "0").target())
        assertNull(draft.copy(optimisticSeconds = "0").target())
        assertNull(draft.copy(minimumKiB = "0").target())
        assertNull(draft.copy(maximumKiB = "0").target())
        for (value in listOf("9", "601", "010", "99999999999")) assertNull(draft.copy(reconnectSeconds = value).target())
        for (value in listOf("0", "11", "03")) assertNull(draft.copy(failureLimit = value).target())
        for ((a, b) in listOf(0 to 1024, 1023 to 2048, 4000 to 4014, 5000 to 0, 65520 to 65536))
            assertNull(draft.copy(portFirst = a.toString(), portLast = b.toString()).target())
        assertNull(draft.copy(dscp = "64").target())
        assertNull(draft.copy(dhtBytes = "1023").target())
        assertNull(draft.copy(bufferFactor = "0").target())
        assertNull(draft.copy(minimumKiB = "32", maximumKiB = "16").target())
        assertNull(draft.copy(requestSeconds = "0").target())
        assertNull(draft.copy(requestSeconds = "99999999999").target())
        for (bad in listOf("499", "10001", "0500")) assertNull(draft.copy(known = bad, paused = "50").target())
        for (bad in listOf("0", "49", "3001")) assertNull(draft.copy(paused = bad).target())
        assertNull(draft.copy(known = "500", paused = "501").target())
        assertEquals(500, draft.copy(known = "500", paused = "500").target()?.pausedPeers)
        for (bad in listOf("0", "11", "3.0")) assertNull(draft.copy(queue = bad).target())
        for (bad in listOf("-1", "61", "020")) assertNull(draft.copy(whole = bad).target())
        for (bad in listOf("0", "101", "1.5", "9999999999", "-1", " 30")) {
            assertNull(draft.copy(attempts = bad).target())
        }
        for (bad in listOf("4", "61")) assertNull(draft.copy(connect = bad).target())
        for (bad in listOf("59", "601")) assertNull(draft.copy(idle = bad).target())
    }

    @Test fun loopbackOverridePreservesFailureLimitAndVerifiesEffectiveDelay() {
        DesktopLibtorrent.ensureLoaded()
        val policy = LocalPeerTuning(reconnectSeconds = 90, failureLimit = 4)
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", minReconnectSeconds = 1,
            peerTuning = policy)).use { engine ->
            engine.start()
            assertEquals(policy.copy(reconnectSeconds = 1), engine.peerTuning())
        }
    }

    @Test fun allSeedPreferencesRoundTripAndPresetsKeepTheRatePolicy() {
        DesktopLibtorrent.ensureLoaded()
        for (rotation in LocalSeedRotation.entries) {
            val tuning = LocalPeerTuning(rateBased = true, rotation = rotation)
            assertEquals(tuning, PeerTuningDraft(tuning).target())
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", peerTuning = tuning)).use { engine ->
                engine.start()
                assertEquals(tuning, engine.peerTuning())
                val observed = engine.setConnectionLimits(LocalConnectionLimits(60, 4))
                assertEquals(LocalConnectionLimits(60, 4, true), observed)
                assertEquals(tuning, engine.peerTuning())
            }
        }
    }

    @Test fun everyHandshakeModeReadsBackAcrossRealSessions() {
        DesktopLibtorrent.ensureLoaded()
        for (mode in LocalHandshake.entries) {
            val transports = LocalPeerTransports(handshake = mode)
            assertEquals(mode, transports.constrained(true).handshake)
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", transports = transports)).use {
                it.start()
                assertEquals(transports, it.transportStatus()?.effective)
            }
        }
    }

    @Test fun nativeSettingsAtBothBoundsLeaveTransportPermissionsAlone() {
        DesktopLibtorrent.ensureLoaded()
        val transports = LocalPeerTransports(acceptTcp = false, dialUtp = false)
        for (policy in listOf(LocalPeerTuning(1, 5, 60, false, true, strictEndGame = false, groupPieces = true, queueSeconds = 1, wholeSeconds = 0, knownPeers = 500, pausedPeers = 50,
            incomingRequests = 64, outgoingRequests = 16, pieceSeconds = 5, requestSeconds = 10,
            handshakeSeconds = 5, inactiveSeconds = 60, unchokeSeconds = 10, optimisticSeconds = 10,
            minimumKiB = 4, maximumKiB = 16, bufferFactor = 1, reconnectSeconds = 10, failureLimit = 1,
            portFirst = 1024, portLast = 1039, dscp = 0, dhtBytes = 1024, countOverhead = false, limitLan = true),
            LocalPeerTuning(100, 60, 600, true, false, queueSeconds = 10, wholeSeconds = 60, knownPeers = 10000, pausedPeers = 3000,
            incomingRequests = 4000, outgoingRequests = 1000, pieceSeconds = 120, requestSeconds = 180,
            handshakeSeconds = 60, inactiveSeconds = 1800, unchokeSeconds = 120, optimisticSeconds = 180,
            minimumKiB = 256, maximumKiB = 2048, bufferFactor = 100, reconnectSeconds = 600, failureLimit = 10,
            portFirst = 65520, portLast = 65535, dscp = 63, dhtBytes = 1048576), LocalPeerTuning())) {
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                transports = transports, peerTuning = policy)).use { engine ->
                assertNull(engine.peerTuning())
                assertEquals(policy, PeerTuningDraft(policy).target())
                engine.start()
                assertEquals(policy, engine.peerTuning())
                assertEquals(transports, engine.transportStatus()?.effective)
            }
        }
    }

    @Test fun outgoingPeerUsesReviewedTcpSourcePortRange() {
        DesktopLibtorrent.ensureLoaded()
        val folder = java.nio.file.Files.createTempDirectory("tcp-source").toFile()
        try {
            val file = java.io.File(folder, "sample.bin").apply { writeBytes(ByteArray(65536)) }
            val meta = org.libtorrent4j.TorrentBuilder().path(file).pieceSize(16384)
                .flags(org.libtorrent4j.TorrentBuilder.V1_ONLY).generate().entry().bencode()
            assertTrue(file.delete())
            val loopback = java.net.InetAddress.getByName("127.0.0.1")
            java.net.ServerSocket(0, 1, loopback).use { server ->
                val first = java.net.ServerSocket(0, 1, loopback).use { it.localPort.coerceAtMost(65520) }
                val policy = LocalPeerTuning(portFirst = first, portLast = first + 15)
                LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", peerTuning = policy,
                    transports = LocalPeerTransports(dialUtp = false))).use { engine ->
                    engine.start()
                    val job = engine.addStopped(meta, folder) as LocalAddResult.AddedStopped
                    val hash = job.status.infoHash
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                    val deadline = System.nanoTime() + 30_000_000_000L
                    while (engine.status(hash)?.state != LocalTransferState.DOWNLOADING) {
                        check(System.nanoTime() < deadline)
                        Thread.sleep(50)
                    }
                    assertTrue(engine.connectPeer(hash, java.net.InetSocketAddress(loopback, server.localPort)))
                    server.soTimeout = 15_000
                    server.accept().use { peer ->
                        assertEquals(loopback, peer.inetAddress)
                        assertTrue(peer.port in policy.portFirst..policy.portLast)
                        assertEquals(policy, engine.peerTuning())
                    }
                }
            }
        } finally { folder.deleteRecursively() }
    }

    @Test fun silentIncomingPeerIsDisconnectedByTheConfiguredHandshakeTimer() {
        DesktopLibtorrent.ensureLoaded()
        val folder = java.nio.file.Files.createTempDirectory("handshake").toFile()
        try {
            val file = java.io.File(folder, "test.bin").apply { writeBytes(ByteArray(65536)) }
            val meta = org.libtorrent4j.TorrentBuilder().path(file).pieceSize(16384)
                .flags(org.libtorrent4j.TorrentBuilder.V1_ONLY).generate().entry().bencode()
            for (seconds in listOf(5, 30)) {
                LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                    peerTuning = LocalPeerTuning(handshakeSeconds = seconds))).use { engine ->
                    engine.start()
                    val job = engine.addStopped(meta, folder) as LocalAddResult.AddedStopped
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(job.status.infoHash).outcome)
                    val deadline = System.nanoTime() + 30_000_000_000L
                    while (engine.status(job.status.infoHash)?.state != LocalTransferState.SEEDING) {
                        check(System.nanoTime() < deadline)
                        Thread.sleep(50)
                    }
                    java.net.Socket("127.0.0.1", engine.listenPort()).use { socket ->
                        socket.soTimeout = 9000
                        val start = System.nanoTime()
                        try {
                            assertEquals(-1, socket.getInputStream().read())
                            assertEquals(5, seconds)
                            assertTrue(System.nanoTime() - start >= 4_000_000_000L)
                        } catch (_: java.net.SocketTimeoutException) {
                            assertEquals(30, seconds)
                        }
                    }
                }
            }
        } finally { folder.deleteRecursively() }
    }
}
