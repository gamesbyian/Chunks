package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.CommandEvidence
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import kotlinx.coroutines.runBlocking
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

    @Test fun fileSelectionAndPriorityStayWithTheReviewedHandle() = withEngine { engine, add ->
        val old = add("sample")
        val hash = old.infoHash
        fun current() = requireNotNull(engine.files(hash)).single()
        val stale = current()
        val owner = requireNotNull(stale.registration)
        assertTrue(owner.confirmsFileReadback(current().registration, rebinding = false))
        assertFalse(owner.confirmsFileReadback(current().registration, rebinding = true))
        assertFalse(owner.confirmsFileReadback(owner.copy(place = "/moved"), rebinding = false))
        assertFalse(owner.confirmsFileReadback(null, rebinding = false))
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, old)
        assertTrue(stale.belongsTo(observed))
        assertTrue(stale.belongsTo(old))
        assertFalse(stale.belongsTo(old.copy(savePath = "/other")))
        assertFalse(stale.belongsTo(old.copy(identityUnresolved = true)))
        assertFalse(stale.belongsTo(observed.copy(localIdentityUnresolved = true)))
        assertFalse(stale.belongsTo(observed.copy(reportedSaveFolder = "/other")))
        assertTrue(engine.removeKeepingData(hash))
        val replacement = add("sample")
        assertNotEquals(old.nativeReviewToken, replacement.nativeReviewToken)
        assertEquals(stale.path, current().path)
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW, engine.setFilePriority(hash, stale, 7))
        assertEquals(LocalCommandOutcome.REFUSED, engine.setFileWanted(hash, stale, false))
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW, engine.setFilesWantedBatch(hash, listOf(stale), false))
        val fresh = current()
        assertFalse(owner.confirmsFileReadback(fresh.registration, rebinding = false))
        assertFalse(fresh.belongsTo(old))
        assertFalse(fresh.belongsTo(observed))
        assertTrue(fresh.belongsTo(replacement))
        assertTrue(fresh.wanted)
        assertEquals(stale.priority, fresh.priority)
        assertEquals(LocalFileBatchOutcome.VERIFIED, engine.setFilePriority(hash, fresh, 7))
        assertEquals(LocalCommandOutcome.REFUSED, engine.setFileWanted(hash, fresh, false))
        assertEquals(LocalCommandOutcome.VERIFIED, engine.setFileWanted(hash, current(), false))
        assertFalse(current().wanted)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.setFileWanted(hash, current(), true))
        assertTrue(current().wanted)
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

    @Test fun combinedStopRejectsReplacementAndKeepsPendingMetadataOnly() = withEngine { engine, _ ->
        val dir = temp.newFolder("pending")
        runBlocking {
            val hash = "a".repeat(40)
            val magnet = "magnet:?xt=urn:btih:$hash"
            fun add(): LocalTransferStatus {
                // Native removal finishes on its own thread, and until then the same hash is still taken.
                val deadline = System.nanoTime() + 10_000_000_000L
                var added = engine.addMagnet(magnet, dir)
                while (added !is LocalAddResult.FetchingMetadata && System.nanoTime() < deadline) {
                    Thread.sleep(20)
                    added = engine.addMagnet(magnet, dir)
                }
                check(added is LocalAddResult.FetchingMetadata) { "Not admitted: $added" }
                return checkNotNull(engine.status(hash)).also { check(!it.metadataKnown && !it.stopped && it.uploadOnly) }
            }
            val local = EnvironmentSnapshots.LOCAL
            val checkpoints = mutableListOf<String>()
            suspend fun apply(row: LocalTransferStatus, desired: Boolean): CommandEvidence {
                val obs = UnifiedTransferObservations.fromLocal(local, row)
                val source = EnvironmentTransferSnapshot(local, EnvironmentAvailability.LIVE, true, System.currentTimeMillis(), listOf(obs))
                val report = runCombinedLifecycle(setOf(obs.key), desired, listOf(source), null, null, localEngine = { engine },
                    onLocalStopCheckpointUnconfirmed = { checkpoints += it })
                val fence = LocalMutationFence.revision
                check(fence.blocksMutations())
                check(fence.acceptObservation(fence.snapshot(), engine.list()))
                return report.environments.single().items.single().evidence
            }
            val old = add()
            check(engine.removeKeepingData(hash))
            val fresh = add()
            check(old.nativeReviewToken != fresh.nativeReviewToken)
            check(apply(old, false) == CommandEvidence.REFUSED)
            check(!checkNotNull(engine.status(hash)).stopped && checkpoints.isEmpty())
            check(apply(fresh, false) == CommandEvidence.VERIFIED)
            check(checkpoints == listOf(hash))
            val stopped = checkNotNull(engine.status(hash))
            check(stopped.stopped && !stopped.metadataKnown)
            check(apply(stopped, true) == CommandEvidence.VERIFIED)
            val fetching = checkNotNull(engine.status(hash))
            check(!fetching.stopped && fetching.uploadOnly && !fetching.metadataKnown)
            assertTrue(requireNotNull(dir.listFiles()).none { it.isFile })
        }
    }
}
