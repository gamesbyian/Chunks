package io.github.gamesbyian.chunks.engine

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo

class LocalPeerDefinitionInstrumentedTest {
    @Test fun livePeerReviewRetiresOnCancelAndRouteHold() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(cache.toPath(), "peer-retirement").toFile()
        try {
            val loopback = InetAddress.getByName("127.0.0.1")
            val route = requireNotNull(LocalRequiredRoute.of(listOf("127.0.0.1")))
            val link = "magnet:?xt=urn:btmh:1220" + "ab".repeat(32)
            val request = requireNotNull(LocalPeerDefinition.parse(link))
            for (holdRoute in listOf(false, true)) {
                val scratch = File(root, "scratch-$holdRoute").apply { check(mkdir()) }
                LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", requiredRoute = route,
                    stateDirectory = File(root, "state-$holdRoute"))).use { engine ->
                    engine.start()
                    val current = AtomicBoolean(true)
                    ServerSocket(0, 1, loopback).use { peer ->
                        peer.soTimeout = 8_000
                        val lookup = CompletableFuture.supplyAsync {
                            engine.reviewPeerDefinition(request, scratch,
                                listOf(InetSocketAddress(loopback, peer.localPort))) { current.get() }
                        }
                        try {
                            peer.accept().use { accepted ->
                                accepted.soTimeout = 4_000
                                if (holdRoute) assertTrue(engine.setRequiredRoute(LocalRequiredRoute.HELD))
                                else current.set(false)
                                assertNull(lookup.get(5, TimeUnit.SECONDS))
                                var bytes = 0
                                try {
                                    while (accepted.getInputStream().read() != -1) assertTrue(++bytes <= 4096)
                                } catch (_: SocketException) {
                                    // A native abort can reset the socket instead of closing it with EOF.
                                }
                            }
                        } finally { current.set(false) }
                        assertEquals(emptyList<String>(), engine.completeIdentityInventory())
                        assertTrue(requireNotNull(scratch.list()).isEmpty())
                    }
                }
            }
        } finally { check(root.deleteRecursively()) }
    }

    @Test fun exactTopicOnlyPreservesAnExplicitTrackerAndRejectsLostOptions() {
        val uri = "magnet:?xt=urn:btmh:1220" + "ab".repeat(32)
        val tracker = "&tr=https%3A%2F%2Ftracker.example.org%2Fprivate"
        assertEquals("ab".repeat(32), LocalPeerDefinition.parse(uri)?.digest)
        val request = requireNotNull(LocalPeerDefinition.parse(uri + tracker + "&dn=sample"))
        assertEquals(listOf("tracker.example.org"), request.trackerHosts)
        val maximum = uri + (1..16).joinToString("") { "&tr=https://tracker$it.invalid/announce" }
        assertEquals(16, requireNotNull(LocalPeerDefinition.parse(maximum)).trackerHosts.size)
        assertNull(LocalPeerDefinition.parse(maximum + tracker))
        assertNull(LocalPeerDefinition.parse(uri + tracker + "&tr=udp://bad.invalid"))
        assertFalse(request.toString().contains("private"))
        for (suffix in listOf("&so=1", "&xs=https://example.org", "&x.pe=127.0.0.1:42", tracker + tracker,
            "&tr=wss://example.org", "&tr=https://user@example.org", "&xt=urn:btih:" + "1".repeat(40),
            "&xt=urn:btmh:1220" + "ab".repeat(32), "#bad", "&dn=%GG")) {
            assertNull(LocalPeerDefinition.parse(uri + suffix))
        }
    }

    @Test fun hybridReviewRequiresBothTopicsAndNeverSilentlyDropsSelection() {
        val v1 = "xt=urn:btih:" + "a".repeat(40)
        val v2 = "xt=urn:btmh:1220" + "b".repeat(64)
        val magnet = "magnet:?$v1&$v2"
        assertNull(LocalPeerDefinition.parse(magnet))
        assertEquals("a".repeat(40), LocalPeerDefinition.forLocalReview(magnet)?.requiredV1)
        assertNull(LocalPeerDefinition.forLocalReview("magnet:?$v1"))
        for (suffix in listOf("&so=2", "&$v1", "&$v2", "&xt=urn:other:x", "&xs=https://example.org")) {
            assertNull(LocalPeerDefinition.forLocalReview(magnet + suffix))
        }
    }

    @Test fun selectedFileMustProveAllHybridPiecesIncludingShortTail() {
        val parent = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "peer-layer-test").toFile()
        try {
            val payload = ByteArray(65_539).also { java.util.Random(18).nextBytes(it) }
            val source = File(parent, "tail.bin").apply { writeBytes(payload) }
            val bytes = TorrentBuilder().path(source).pieceSize(32_768).generate().entry().bencode()
            fun capture(input: ByteArray, length: Long = payload.size.toLong()): LocalPeerLayers? {
                val digest = requireNotNull(TorrentMetainfoReader.inspectV2(input).identity.v2)
                return LocalPeerLayers.capture(TorrentInfo.bdecode(input), digest, listOf(length))
            }
            val exact = requireNotNull(capture(bytes))
            assertNull(capture(bytes, payload.size - 1L))
            assertNull(capture(bytes, LocalPeerLayers.LIMIT + 1))
            val rebuilt = requireNotNull(exact.rebuild(listOf(PieceBytes.Memory(payload))))
            assertEquals(TorrentMetainfoReader.inspectV2(bytes).identity, TorrentMetainfoReader.inspectV2(rebuilt).identity)
            val privateBytes = TorrentBuilder().path(source).pieceSize(32_768).setPrivate(true).generate().entry().bencode()
            assertNull(capture(privateBytes))
            val marker = "6:pieces60:"
            val start = bytes.toString(Charsets.ISO_8859_1).indexOf(marker)
            assertTrue(start >= 0)
            val bad = bytes.copyOf()
            val last = start + marker.length + 59
            bad[last] = (bad[last].toInt() xor 1).toByte()
            // Both the v2 file root and every supplied byte still agree.
            assertNull(requireNotNull(capture(bad)).rebuild(listOf(PieceBytes.Memory(payload))))
            assertArrayEquals(payload, source.readBytes())
        } finally { check(parent.deleteRecursively()) }
    }

    @Test fun multipleCopiesProvePeerLayersBeforeStoppedAddAndColdReadback() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(cache.toPath(), "peer-members").toFile()
        try {
            val folder = File(root, "seed/bundle").apply { check(mkdirs()) }
            val copies = listOf("a.bin", "b.bin").mapIndexed { i, name ->
                ByteArray(32_771).also {
                    java.util.Random(50L + i).nextBytes(it)
                    File(folder, name).writeBytes(it)
                }
            }
            val bytes = TorrentBuilder().path(folder).pieceSize(16_384).generate().entry().bencode()
            val owner = TorrentMetainfoReader.inspectV2(bytes).identity
            val request = requireNotNull(LocalPeerDefinition.forLocalReview(
                "magnet:?xt=urn:btmh:1220${owner.v2}&xt=urn:btih:${owner.v1}"))
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true)
            val receiver = config.copy(stateDirectory = File(root, "receiver-state"))
            val place = File(root, "receive").apply { check(mkdir()) }
            val scratch = File(root, "scratch").apply { check(mkdir()) }
            LocalTorrentEngine(config.copy(stateDirectory = File(root, "seed-state"))).use { seed ->
                seed.start()
                val row = (seed.addStoppedChecked(bytes, requireNotNull(folder.parentFile), owner) as LocalAddResult.AddedStopped).status
                check(seed.recheckRegistration(row).status?.progressPpm == 1_000_000)
                assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(row.infoHash).outcome)
                LocalTorrentEngine(receiver).use { client ->
                    client.start()
                    val peers = listOf(InetSocketAddress("127.0.0.1", seed.listenPort()))
                    assertNull(client.reviewPeerDefinition(request, scratch, peers, copies.take(1).map { PieceBytes.Memory(it) }) { true })
                    val checked = requireNotNull(client.reviewPeerDefinition(request, scratch, peers, copies.reversed().map { PieceBytes.Memory(it) }) { true })
                    assertArrayEquals(request.matchDocument(bytes), checked)
                    val peerOnly = requireNotNull(client.reviewPeerDefinition(request, scratch, peers) { true })
                    assertArrayEquals(checked, peerOnly)
                    assertEquals(emptyList<String>(), client.completeIdentityInventory())
                    assertTrue(requireNotNull(scratch.list()).isEmpty())
                    assertTrue(requireNotNull(place.list()).isEmpty())
                    val added = (client.addStoppedChecked(peerOnly, place, owner) as LocalAddResult.AddedStopped).status
                    assertTrue(added.stopped)
                    assertEquals(0L, added.payloadDownloadedBytes)
                }
                LocalTorrentEngine(receiver).use { cold ->
                    cold.start()
                    val restored = requireNotNull(cold.exactStatus(owner))
                    assertTrue(restored.stopped)
                    assertEquals(0L, restored.payloadDownloadedBytes)
                    assertEquals(0L, restored.doneBytes)
                    assertArrayEquals(request.matchDocument(bytes), cold.comparisonMetainfo(owner.legacyLocator()))
                    assertEquals(2, requireNotNull(cold.readSearchFiles(owner, 4)).size)
                    assertEquals(LocalCommandOutcome.VERIFIED, cold.resume(restored.infoHash).outcome)
                    assertTrue(cold.connectPeer(restored.infoHash, InetSocketAddress("127.0.0.1", seed.listenPort())))
                    val deadline = System.nanoTime() + 20_000_000_000L
                    while (cold.status(restored.infoHash)?.progressPpm != 1_000_000 && System.nanoTime() < deadline) {
                        Thread.sleep(50)
                    }
                    assertEquals(1_000_000, cold.status(restored.infoHash)?.progressPpm)
                    assertEquals(LocalCommandOutcome.VERIFIED, cold.pause(restored.infoHash).outcome)
                    val stopped = requireNotNull(cold.exactStatus(owner))
                    assertEquals(1_000_000, cold.recheckRegistration(stopped).status?.progressPpm)
                    assertArrayEquals(copies.first(), File(place, "bundle/a.bin").readBytes())
                    assertArrayEquals(copies.last(), File(place, "bundle/b.bin").readBytes())
                }
            }
            assertArrayEquals(copies.first(), File(folder, "a.bin").readBytes())
            assertArrayEquals(copies.last(), File(folder, "b.bin").readBytes())
        } finally { check(root.deleteRecursively()) }
    }

    /** O153: an ordinary magnet's files can be read before Add, for a v1 torrent and for a hybrid found by its v1 topic. */
    @Test fun anOrdinaryMagnetIsReviewedWithoutAnAdd() {
        val parent = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "v1-review-test").toFile()
        try {
            for (hybrid in listOf(false, true)) {
                val root = File(parent, "$hybrid").apply { check(mkdir()) }
                val file = File(root, "seed/data.bin").apply {
                    check(requireNotNull(parentFile).mkdir())
                    writeBytes(ByteArray(40_000).also { java.util.Random(33).nextBytes(it) })
                }
                val bytes = TorrentBuilder().path(file).pieceSize(16_384).apply {
                    if (!hybrid) flags(TorrentBuilder.V1_ONLY)
                }.generate().entry().bencode()
                val owner = TorrentMetainfoReader.reviewLocalFile(bytes).identity
                val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true)
                LocalTorrentEngine(config.copy(stateDirectory = File(root, "seed-state"))).use { seed ->
                    seed.start()
                    val place = requireNotNull(file.parentFile)
                    val row = ((if (hybrid) seed.addStoppedChecked(bytes, place, owner) else seed.addStoppedChecked(bytes, place))
                        as LocalAddResult.AddedStopped).status
                    check(seed.recheckRegistration(row).status?.progressPpm == 1_000_000)
                    assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(row.infoHash).outcome)
                    LocalTorrentEngine(config.copy(stateDirectory = File(root, "client-state"))).use { client ->
                        client.start()
                        val cache = File(root, "scratch").apply { check(mkdir()) }
                        val request = requireNotNull(LocalPeerDefinition.forLocalDraft("magnet:?xt=urn:btih:${owner.v1}"))
                        val definition = requireNotNull(client.reviewPeerDefinition(request, cache,
                            listOf(InetSocketAddress("127.0.0.1", seed.listenPort()))) { true })
                        assertEquals(owner, TorrentMetainfoReader.reviewLocalFile(definition).identity)
                        assertTrue(client.list().isEmpty())
                        assertTrue(cache.list().isNullOrEmpty())
                    }
                }
            }
        } finally { parent.deleteRecursively() }
    }

    @Test fun isolatedPeerMetadataHasNoAddAuthorityUntilFullReview() {
        val parent = Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), "peer-review-test").toFile()
        try {
            for (hybrid in listOf(false, true)) for (size in listOf(16_384, 32_768)) {
                val root = File(parent, "$hybrid-$size").apply { check(mkdir()) }
                val file = File(root, "seed/data.bin").apply {
                    check(requireNotNull(parentFile).mkdir())
                    writeBytes(ByteArray(size).also { java.util.Random(32).nextBytes(it) })
                }
                val bytes = TorrentBuilder().path(file).pieceSize(16_384).apply {
                    if (!hybrid) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                val owner = TorrentMetainfoReader.inspectV2(bytes).identity
                val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true)
                LocalTorrentEngine(config.copy(stateDirectory = File(root, "seed-state"))).use { seed ->
                    seed.start()
                    val row = (seed.addStoppedChecked(bytes, requireNotNull(file.parentFile), owner) as LocalAddResult.AddedStopped).status
                    check(seed.recheckRegistration(row).status?.progressPpm == 1_000_000)
                    assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(row.infoHash).outcome)
                    LocalTorrentEngine(config.copy(stateDirectory = File(root, "client-state"))).use { client ->
                        client.start()
                        val cache = File(root, "scratch").apply { check(mkdir()) }
                        val peer = listOf(InetSocketAddress("127.0.0.1", seed.listenPort()))
                        val request = requireNotNull(LocalPeerDefinition.parse("magnet:?xt=urn:btmh:1220${owner.v2}"))
                        assertNull(client.reviewPeerDefinition(request, cache) { true })
                        assertNull(client.reviewPeerDefinition(request, cache, peer) { false })
                        fun paired(v1: String) = requireNotNull(LocalPeerDefinition.forLocalReview(
                            "magnet:?xt=urn:btmh:1220${owner.v2}&xt=urn:btih:$v1"))
                        val wrong = paired("0".repeat(40))
                        assertNull(wrong.matchDocument(bytes))
                        if (hybrid) {
                            val exact = paired(requireNotNull(owner.v1))
                            val matched = requireNotNull(exact.matchDocument(bytes))
                            val source = if (size > 16_384) listOf(file.readBytes()) else null
                            assertNull(client.reviewPeerDefinition(wrong, cache, peer, source?.map { PieceBytes.Memory(it) }) { true })
                            assertArrayEquals(matched, client.reviewPeerDefinition(exact, cache, peer, source?.map { PieceBytes.Memory(it) }) { true })
                            assertEquals(emptyList<String>(), client.completeIdentityInventory())
                        }
                        val definition = client.reviewPeerDefinition(request, cache, peer) { true }
                        assertEquals(emptyList<String>(), client.completeIdentityInventory())
                        if (size == 16_384) {
                            assertEquals(owner, TorrentMetainfoReader.inspectV2(requireNotNull(definition)).identity)
                            val place = File(root, "receive").apply { check(mkdir()) }
                            val added = client.addStoppedChecked(definition, place, owner)
                            assertTrue((added as LocalAddResult.AddedStopped).status.stopped)
                            assertEquals(owner, client.readVerifiedInfohashes(owner.legacyLocator())?.identity)
                            assertNull(client.reviewPeerDefinition(request, cache, peer) { true })
                        } else {
                            assertArrayEquals(request.matchDocument(bytes), definition)
                            val source = file.readBytes()
                            val corrupted = source.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
                            assertNull(client.reviewPeerDefinition(request, cache, peer, listOf(PieceBytes.Memory(corrupted))) { true })
                            assertEquals(emptyList<String>(), client.completeIdentityInventory())
                            val rebuilt = requireNotNull(client.reviewPeerDefinition(request, cache, peer, listOf(PieceBytes.Memory(source))) { true })
                            assertEquals(owner, TorrentMetainfoReader.inspectV2(rebuilt).identity)
                            assertArrayEquals(source, file.readBytes())
                            val other = requireNotNull(owner.v2).let { it.dropLast(1) + if (it.last() == 'f') '0' else 'f' }
                            assertNull(requireNotNull(LocalPeerDefinition.parse("magnet:?xt=urn:btmh:1220$other")).matchDocument(bytes))
                            val damaged = bytes.copyOf()
                            damaged[damaged.size - 3] = (damaged[damaged.size - 3].toInt() xor 1).toByte()
                            assertNull(request.matchDocument(damaged))
                            val privateBytes = TorrentBuilder().path(file).pieceSize(16_384).setPrivate(true)
                                .apply { if (!hybrid) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
                            val privateId = TorrentMetainfoReader.inspectV2(privateBytes).identity
                            assertNull(requireNotNull(LocalPeerDefinition.parse("magnet:?xt=urn:btmh:1220${privateId.v2}"))
                                .matchDocument(privateBytes))
                            val supplied = "https://unrequested.invalid/announce"
                            val withTracker = "d8:announce${supplied.length}:$supplied".toByteArray() + bytes.copyOfRange(1, bytes.size)
                            val matched = requireNotNull(request.matchDocument(withTracker))
                            assertFalse(matched.toString(Charsets.ISO_8859_1).contains(supplied))
                            val explicit = requireNotNull(LocalPeerDefinition.parse("magnet:?xt=urn:btmh:1220${owner.v2}&tr=https://requested.invalid/a"))
                            val preserved = requireNotNull(explicit.matchDocument(withTracker)).toString(Charsets.ISO_8859_1)
                            assertTrue(preserved.contains("https://requested.invalid/a"))
                            assertFalse(preserved.contains(supplied))
                            val tiers = listOf("https://requested.invalid/a", "udp://second.invalid:6969", "https://requested.invalid/b")
                            val magnet = "magnet:?xt=urn:btmh:1220${owner.v2}" + tiers.joinToString("") { "&tr=$it" }
                            val grouped = requireNotNull(LocalPeerDefinition.parse(magnet))
                            val params = requireNotNull(grouped.reviewedParameters(client))
                            assertEquals(tiers, params.trackers)
                            assertEquals(listOf(0, 1, 2), params.trackerTiers)
                            val multi = requireNotNull(grouped.matchDocument(withTracker))
                            assertEquals(owner, TorrentMetainfoReader.inspectV2(multi).identity)
                            assertEquals(tiers to listOf(0, 1, 2), client.trackerTiers(multi))
                            assertFalse(multi.toString(Charsets.ISO_8859_1).contains(supplied))
                            assertEquals(owner, TorrentMetainfoReader.inspectV2(matched).identity)
                            assertArrayEquals(matched, rebuilt)
                            assertEquals(emptyList<String>(), client.completeIdentityInventory())
                            val place = File(root, "receive").apply { check(mkdir()) }
                            val row = (client.addStoppedChecked(requireNotNull(definition), place, owner) as LocalAddResult.AddedStopped).status
                            assertTrue(row.stopped)
                            assertEquals(0L, row.payloadDownloadedBytes)
                            assertArrayEquals(matched, client.comparisonMetainfo(owner.legacyLocator()))
                        }
                        val found = requireNotNull(client.readSearchFiles(owner, 1)).single()
                        assertEquals("data.bin", found.path.substringAfterLast('/'))
                        assertEquals(size.toLong(), found.sizeBytes)
                        val suffix = requireNotNull(owner.v2).let { it.dropLast(1) + if (it.last() == '0') "1" else "0" }
                        assertNull(client.readSearchFiles(owner.copy(v2 = suffix), 1))
                        assertNull(client.readSearchFiles(io.github.gamesbyian.chunks.model.TorrentIdentity(owner.legacyLocator(), null), 1))
                        assertEquals(0L, seed.status(row.infoHash)?.payloadUploadedBytes)
                        assertTrue(requireNotNull(cache.list()).isEmpty())
                    }
                    if (size > 16_384) {
                        LocalTorrentEngine(config.copy(stateDirectory = File(root, "client-state"))).use { cold ->
                            cold.start()
                            val reopened = requireNotNull(cold.exactStatus(owner))
                            assertTrue(reopened.stopped)
                            assertEquals(0L, reopened.payloadDownloadedBytes)
                            assertEquals(File(root, "receive").path, reopened.savePath)
                            assertEquals(size.toLong(), requireNotNull(cold.readSearchFiles(owner, 1)).single().sizeBytes)
                            val retained = requireNotNull(cold.comparisonMetainfo(owner.legacyLocator()))
                            assertEquals(owner, TorrentMetainfoReader.inspectV2(retained).identity)
                            assertFalse(retained.toString(Charsets.ISO_8859_1).contains("unrequested.invalid"))
                        }
                    }
                }
            }
        } finally { check(parent.deleteRecursively()) }
    }
}
