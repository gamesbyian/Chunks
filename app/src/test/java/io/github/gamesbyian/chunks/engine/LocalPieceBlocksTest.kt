package io.github.gamesbyian.chunks.engine

import java.net.InetSocketAddress
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalPieceBlocksTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun aSingleNativePeerSuppliesBlocksBeforeThePieceVerifies() {
        DesktopLibtorrent.ensureLoaded()
        val original = temp.newFile("blocks.bin").apply { writeBytes(kotlin.random.Random(12).nextBytes(524288)) }
        val torrent = TorrentBuilder().path(original).pieceSize(262144)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true)).also { it.start() }
        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 30000000000L
            while (!condition()) {
                if (System.nanoTime() > deadline) fail("Native piece evidence did not arrive")
                Thread.sleep(50)
            }
        }
        engine().use { seed ->
            seed.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 32768))
            val owner = (seed.addStopped(torrent, requireNotNull(original.parentFile)) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(owner.infoHash).outcome)
            await { seed.status(owner.infoHash)?.state == LocalTransferState.SEEDING }
            engine().use { receiver ->
                val row = (receiver.addStopped(torrent, temp.newFolder("receiver"),
                    listOf(InetSocketAddress("127.0.0.1", seed.listenPort()))) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(row.infoHash).outcome)
                var requested = false
                var received = false
                await {
                    val map = receiver.readVerifiedPieceMap(row.infoHash, row.nativeReviewToken, row.savePath)
                    for (range in map?.ranges.orEmpty()) {
                        if (range.verified != 0 || range.missingWithOnePeer != 1) continue
                        assertEquals(1, range.selectedWithOnePeer)
                        assertEquals(0, range.selectedWithoutPeer)
                        requested = requested || (range.blocksRequested ?: 0L) > 0
                        received = received || (range.blocksFinished ?: 0L) > 0
                    }
                    requested && received
                }
            }
        }
    }
}
