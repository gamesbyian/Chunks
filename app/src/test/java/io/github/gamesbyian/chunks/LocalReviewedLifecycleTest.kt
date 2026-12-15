package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalReviewedLifecycleTest {
    @get:Rule val temp = TemporaryFolder()

    private fun withEngine(test: (LocalTorrentEngine, (String) -> LocalTransferStatus) -> Unit) {
        DesktopLibtorrent.ensureLoaded()
        val folder = temp.newFolder("place")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            test(engine) { name ->
                val request = TorrentMetainfoBuilder.Request(name, listOf(
                    TorrentMetainfoBuilder.Entry(listOf(name), 3) { byteArrayOf(1, 2, 3).inputStream() }))
                (engine.addStopped(TorrentMetainfoBuilder.build(request).torrent, folder) as LocalAddResult.AddedStopped).status
            }
        }
    }

    @Test fun sameLocatorAndFolderCannotTransferStartStopOrBatchApproval() = withEngine { engine, add ->
        val first = add("first")
        val old = add("second")
        val last = add("last")
        assertTrue(engine.removeKeepingData(old.infoHash))
        val replacement = add("second")
        assertEquals(old.infoHash, replacement.infoHash)
        assertEquals(old.savePath, replacement.savePath)
        assertNotEquals(old.nativeReviewToken, replacement.nativeReviewToken)
        val selection = listOf(first, old, last)
        val ids = selection.map { it.infoHash }
        assertNull(engine.runReviewedBatch(selection.dropLast(1), ids, true).first)
        assertTrue(engine.list().all { it.stopped })
        val report = requireNotNull(engine.runReviewedBatch(selection, ids, true).first)
        assertEquals(1, report.verified)
        assertEquals(old.infoHash, report.haltedOn)
        assertEquals(LocalCommandOutcome.REFUSED, report.haltedOutcome)
        assertEquals(1, report.notAttempted)
        assertTrue(engine.registrationStillStopped(last))
        assertTrue(engine.registrationStillStopped(replacement))
        val live = requireNotNull(engine.toggleReviewed(replacement).status)
        assertFalse(live.stopped)
        assertEquals(LocalCommandOutcome.REFUSED, engine.toggleReviewed(old.copy(stopped = false)).outcome)
        assertEquals(LocalCommandOutcome.REFUSED, engine.toggleReviewed(replacement).outcome)
        assertFalse(requireNotNull(engine.status(old.infoHash)).stopped)
        val running = engine.list().filterNot { it.stopped }
        val (stopped, unconfirmed) = engine.runReviewedBatch(running, running.map { it.infoHash }, false)
        assertEquals(2, stopped?.verified)
        // No state directory. Stops remain verified, their checkpoints do not.
        assertEquals(2, unconfirmed)
        assertTrue(engine.list().all { it.stopped })
    }

    @Test fun combinedAndCardRejectChangedOwnersEvenWithTheSameToken() = withEngine { engine, add ->
        val row = add("clip")
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        assertTrue(observed.matchesLocalLifecycle(row))
        for (other in listOf(row.copy(nativeReviewToken = ""), row.copy(savePath = "/other"),
            row.copy(metadataKnown = false, identityUnresolved = true), row.copy(identityUnresolved = true),
            row.copy(verifiedV2Identity = TorrentIdentity(row.infoHash, "e".repeat(64))))) {
            assertFalse(observed.matchesLocalLifecycle(other))
            assertEquals(LocalCommandOutcome.REFUSED, engine.toggleReviewed(other).outcome)
        }
        assertTrue(engine.registrationStillStopped(row))
    }
}
