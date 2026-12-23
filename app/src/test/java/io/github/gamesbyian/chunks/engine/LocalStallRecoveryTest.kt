package io.github.gamesbyian.chunks.engine

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalStallRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun stalledPeerPausesOnlyAfterContinuousRequestsAndFreshConsent() {
        DesktopLibtorrent.ensureLoaded()
        StalledPeerFixture.exercise(temp)
    }

    @Test fun aStalledManagedDownloadYieldsItsPlaceAndNothingElseMoves() {
        DesktopLibtorrent.ensureLoaded()
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val added = (1..3).map { index ->
                val file = temp.newFile("queued-$index.bin").apply { writeBytes(ByteArray(65536) { index.toByte() }) }
                val meta = org.libtorrent4j.TorrentBuilder().path(file).pieceSize(16384)
                    .flags(org.libtorrent4j.TorrentBuilder.V1_ONLY).generate().entry().bencode()
                (engine.addStopped(meta, temp.newFolder()) as LocalAddResult.AddedStopped).status
            }
            assertEquals("an unmanaged job has no automatic place", LocalCommandOutcome.REFUSED,
                engine.requeueStalled(added[0]) { true })
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added[0].infoHash).outcome)
            val running = requireNotNull(engine.status(added[0].infoHash))
            assertEquals(LocalCommandOutcome.VERIFIED, engine.returnToQueueIfMatching(running) { true })
            fun order() = requireNotNull(engine.queueActivity()).jobs.sortedBy { it.position }.map { it.registration }
            val before = order()
            val managed = requireNotNull(engine.status(added[0].infoHash))
            assertEquals(LocalCommandOutcome.REFUSED, engine.requeueStalled(managed) { false })
            assertEquals(before, order())
            assertEquals(LocalCommandOutcome.VERIFIED, engine.requeueStalled(managed) { true })
            assertEquals(before.drop(1) + before[0], order())
        }
    }
}
