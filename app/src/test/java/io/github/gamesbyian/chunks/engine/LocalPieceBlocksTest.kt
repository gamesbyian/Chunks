package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalStoppedSwarmReview
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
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
        // The fence is process-wide and refuses this read while held. An earlier test in the same JVM may
        // have settled a change without ever listing afterwards, so start from an observed, clear fence.
        io.github.gamesbyian.chunks.LocalMutationFence.revision.let {
            it.settledMutation()
            it.acceptObservation(it.snapshot(), emptyList<LocalTransferStatus>())
        }
        val original = temp.newFile("blocks.bin").apply { writeBytes(kotlin.random.Random(12).nextBytes(524288)) }
        val torrent = TorrentBuilder().path(original).pieceSize(262144)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true)).also { it.start() }
        var seen = "nothing observed"
        // A real transfer between two native sessions; the deadline only bounds a hang.
        fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 30_000_000_000L
            while (!condition()) {
                if (System.nanoTime() > deadline) fail("Native piece evidence did not arrive: $seen")
                Thread.sleep(50)
            }
        }
        engine().use { seed ->
            seed.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 32768))
            val owner = (seed.addStopped(torrent, requireNotNull(original.parentFile)) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(owner.infoHash).outcome)
            await { seed.status(owner.infoHash)?.state == LocalTransferState.SEEDING }
            engine().use { receiver ->
                val copy = temp.newFile("donor.bin").apply { writeBytes(original.readBytes()) }
                val donor = TorrentBuilder().path(copy).pieceSize(262144)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                val stopped = (receiver.addStoppedChecked(donor, requireNotNull(copy.parentFile)) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, receiver.recheckRegistration(stopped).outcome)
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
                    seen = "requested=$requested received=$received ranges=${map?.ranges} " +
                        "receiver=${receiver.status(row.infoHash)?.state} seed=${seed.status(owner.infoHash)?.state} " +
                        "fenceBlocked=${io.github.gamesbyian.chunks.LocalMutationFence.revision.blocksMutations()}"
                    if (!requested || !received) false else {
                        val running = requireNotNull(receiver.status(row.infoHash))
                        val expected = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, running)
                        val matches = LocalStoppedSwarmReview.metadataSuggestions(receiver, expected) { true }
                        (matches?.singleOrNull()?.inProgressPieces ?: 0) > 0
                    }
                }
            }
        }
    }
}
