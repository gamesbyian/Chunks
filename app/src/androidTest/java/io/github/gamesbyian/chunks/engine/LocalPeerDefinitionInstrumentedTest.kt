package io.github.gamesbyian.chunks.engine

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.TorrentBuilder

class LocalPeerDefinitionInstrumentedTest {
    @Test fun exactTopicOnlyPreservesAnExplicitTrackerAndRejectsLostOptions() {
        val uri = "magnet:?xt=urn:btmh:1220" + "ab".repeat(32)
        val tracker = "&tr=https%3A%2F%2Ftracker.example.org%2Fprivate"
        assertEquals("ab".repeat(32), LocalPeerDefinition.parse(uri)?.digest)
        val request = requireNotNull(LocalPeerDefinition.parse(uri + tracker + "&dn=sample"))
        assertEquals("tracker.example.org", request.trackerHost)
        assertFalse(request.toString().contains("private"))
        for (suffix in listOf("&so=1", "&xs=https://example.org", "&x.pe=127.0.0.1:42", tracker + tracker,
            "&tr=wss://example.org", "&tr=https://user@example.org", "&xt=urn:btih:" + "1".repeat(40),
            "&xt=urn:btmh:1220" + "ab".repeat(32), "#bad", "&dn=%GG")) {
            assertNull(LocalPeerDefinition.parse(uri + suffix))
        }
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
                        val definition = client.reviewPeerDefinition(request, cache, peer) { true }
                        assertEquals(emptyList<String>(), client.completeIdentityInventory())
                        if (size == 16_384) {
                            assertEquals(owner, TorrentMetainfoReader.inspectV2(requireNotNull(definition)).identity)
                            val place = File(root, "receive").apply { check(mkdir()) }
                            val added = client.addStoppedChecked(definition, place, owner)
                            assertTrue((added as LocalAddResult.AddedStopped).status.stopped)
                            assertEquals(owner, client.readVerifiedInfohashes(owner.legacyLocator())?.identity)
                            assertNull(client.reviewPeerDefinition(request, cache, peer) { true })
                        } else assertNull(definition)
                        assertEquals(0L, seed.status(row.infoHash)?.payloadUploadedBytes)
                        assertTrue(requireNotNull(cache.list()).isEmpty())
                    }
                }
            }
        } finally { check(parent.deleteRecursively()) }
    }
}
