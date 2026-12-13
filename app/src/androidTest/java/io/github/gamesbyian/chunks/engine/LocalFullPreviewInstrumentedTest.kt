package io.github.gamesbyian.chunks.engine

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.media.inspection.FileMediaByteSource
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalFullPreviewInstrumentedTest {
    @get:Rule val temp = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
    @Test fun pureV2SeekChecksFileLayerAndShortTail() = exercise(true)
    @Test fun hybridSeekChecksBothDigestsAndVirtualPadding() = exercise(false)

    private fun exercise(pure: Boolean) {
        val root = temp.newFolder("original")
        val files = File(root, "set").apply { check(mkdir()) }
        val bytes = Random(302).nextBytes(6 * 1024 * 1024 + 37)
        File(files, "a.bin").writeBytes(bytes)
        File(files, "z.bin").writeBytes(Random(104).nextBytes(90_003))
        val torrent = TorrentBuilder().path(files).pieceSize(65_536)
            .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
        val owner = TorrentMetainfoReader.inspectV2(torrent).identity
        val key = owner.legacyLocator()
        fun engine(address: String) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "$address:0",
            allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true, minReconnectSeconds = 1,
            stateDirectory = temp.newFolder())).also { it.start() }
        fun awaitState(engine: LocalTorrentEngine, state: LocalTransferState) {
            val end = System.nanoTime() + 30_000_000_000L
            while (engine.status(key)?.state != state) {
                if (System.nanoTime() >= end) fail("Missing state $state")
                Thread.sleep(100)
            }
        }
        engine("127.0.0.2").use { seed ->
            seed.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 384 * 1024))
            val first = seed.addStoppedChecked(torrent, root, owner) as LocalAddResult.AddedStopped
            seed.setVerifiedStarted(owner, first.status.nativeReviewToken, true)
            awaitState(seed, LocalTransferState.SEEDING)
            engine("127.0.0.1").use { client ->
                val target = temp.newFolder("copy")
                val added = client.addStoppedChecked(torrent, target, owner,
                    listOf(InetSocketAddress("127.0.0.2", seed.listenPort()))) as LocalAddResult.AddedStopped
                val selected = requireNotNull(client.files(key)).single { it.path.endsWith("a.bin") }
                val index = selected.index
                assertNull(client.previewSource(key, index))
                client.setVerifiedStarted(owner, added.status.nativeReviewToken, true)
                awaitState(client, LocalTransferState.DOWNLOADING)
                val binding = requireNotNull(client.previewSource(key, index))
                assertEquals(owner, binding.definition?.identity)
                assertNull(client.previewSource(key, index, requireNotNull(seed.previewSource(key, index))))
                val last = requireNotNull(binding.filePieces).last
                val tail = bytes.takeLast(37).toByteArray()
                assertTrue(binding.matches(last, tail))
                assertFalse(binding.matches(last, tail.copyOf().apply { this[0]++ }))
                val port = EngineLocalPreviewPort(client, key, index, binding)
                LocalPreviewReader(port, { FileMediaByteSource(File(target, it.path)) }).use { reader ->
                    val read = reader.read(bytes.size - 128L, 240, 45_000)
                    assertTrue("$read", read is LocalPreviewReader.Read.Bytes)
                    assertArrayEquals(bytes.takeLast(128).toByteArray(), (read as LocalPreviewReader.Read.Bytes).bytes)
                    assertTrue(requireNotNull(client.status(key)).doneBytes < bytes.size)
                }
                assertTrue(client.previewDemandedPieces(key).isEmpty())
            }
        }
    }
}
