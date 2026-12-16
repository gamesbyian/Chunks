package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.FinishInOrderRecord
import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalAddRegistrationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun explicitV2FileRejectsChangedTopicsAndNeverFallsBackToV1OrUnboundRegistration() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val request = TorrentMetainfoBuilder.Request("clip", listOf(
            TorrentMetainfoBuilder.Entry(listOf("clip"), 3) { byteArrayOf(1, 2, 3).inputStream() }))
        val v2 = TorrentMetainfoBuilder.buildForShare(request, true)
        val v1 = TorrentMetainfoBuilder.build(request)
        val identity = TorrentIdentity(null, requireNotNull(v2.infoHashV2))
        val folder = temp.newFolder("place")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            suspend fun tryAdd(bytes: ByteArray, expected: TorrentIdentity?) =
                LocalAddExecution.torrent(engine, bytes, folder, false, { null }, true,
                    reviewedFileIdentity = expected).added as LocalAddResult.Refused
            val hash = requireNotNull(identity.v2)
            val wrong = identity.copy(v2 = hash.dropLast(1) + if (hash.last() == '0') "1" else "0")
            assertTrue(tryAdd(v2.torrent, wrong).reason.contains("review"))
            assertTrue(tryAdd(v1.torrent, identity).reason.contains("review"))
            assertTrue(tryAdd(v2.torrent, null).reason.contains("review"))
            assertTrue(tryAdd(v2.torrent, identity).reason.contains("Verified resume storage"))
            assertTrue(engine.list().isEmpty())
            assertTrue(requireNotNull(folder.list()).isEmpty())
        }
    }

    @Test fun addStartChecksCapacityAtDispatchAndNeverDisplacesAnotherJob() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("capacity")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            fun cap(downloads: Int, total: Int) = engine.restoreQueueLimits(mapOf(
                io.github.gamesbyian.chunks.engine.LocalSlot.DOWNLOADS to downloads,
                io.github.gamesbyian.chunks.engine.LocalSlot.OVERALL to total))
            suspend fun add(name: String, before: () -> Unit = {}): LocalAddExecution.TorrentResult {
                val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name, listOf(
                    TorrentMetainfoBuilder.Entry(listOf(name), 32768) { ByteArrayInputStream(ByteArray(32768)) })))
                return LocalAddExecution.torrent(engine, torrent.torrent, root, false, { null }, true,
                    beforeStart = { before() })
            }
            cap(2, -1)
            val first = add("one.bin")
            assertEquals(LocalCommandOutcome.VERIFIED, first.start?.outcome)
            val active = (first.added as LocalAddResult.AddedStopped).status
            kotlinx.coroutines.withTimeout(10000) {
                while (engine.status(active.infoHash)?.state !=
                    io.github.gamesbyian.chunks.engine.LocalTransferState.DOWNLOADING) kotlinx.coroutines.delay(25)
            }
            val second = add("two.bin") { cap(1, 1) }
            val held = (second.added as LocalAddResult.AddedStopped).status
            val refused = requireNotNull(second.start)
            assertEquals(LocalCommandOutcome.REFUSED, refused.outcome)
            assertTrue(localAddStartRefusal(refused).contains("Downloads 1/1"))
            assertTrue(localAddStartRefusal(refused).contains("Overall 1/1"))
            assertTrue(requireNotNull(engine.status(held.infoHash)).stopped)
            assertFalse(requireNotNull(engine.status(active.infoHash)).stopped)
            cap(2, -1)
            val pending = "b".repeat(40)
            assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$pending", temp.newFolder("metadata"))
                is LocalAddResult.FetchingMetadata)
            kotlinx.coroutines.withTimeout(10000) {
                while (engine.status(pending)?.state !=
                    io.github.gamesbyian.chunks.engine.LocalTransferState.DOWNLOADING_METADATA) kotlinx.coroutines.delay(25)
            }
            val duringFetch = add("four.bin")
            val pendingHold = requireNotNull(duringFetch.start)
            assertEquals(LocalCommandOutcome.REFUSED, pendingHold.outcome)
            assertTrue(localAddStartRefusal(pendingHold).contains("Downloads 2/2"))
            assertFalse(requireNotNull(engine.status(pending)).stopped)
            assertTrue(requireNotNull(engine.status((duringFetch.added as LocalAddResult.AddedStopped).status.infoHash)).stopped)
            cap(-1, -1)
            assertEquals(LocalCommandOutcome.VERIFIED, add("three.bin").start?.outcome)
            assertTrue(requireNotNull(engine.status(held.infoHash)).stopped)
        }
    }

    @Test fun reviewedAddWithAnUnconfirmedCheckpointDoesNotCallStartOrApplyPolicy() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val state = temp.newFolder("state")
        val place = temp.newFolder("place")
        val bytes = ByteArray(32768) { it.toByte() }
        val definition = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("set",
            listOf("a", "b").map { name ->
                TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { ByteArrayInputStream(bytes) }
            }))
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            var policy = false
            val result = LocalAddExecution.torrent(engine, definition.torrent, place, true,
                reviewedSkips = { listOf(it.last()) }, startNow = true, beforeStart = { policy = true },
                onAdded = {
                    val hash = (it as LocalAddResult.AddedStopped).status.infoHash
                    val records = io.github.gamesbyian.chunks.engine.LocalPendingMagnets(java.io.File(state, "pending-magnets"))
                    assertTrue(records.record(hash, "magnet:?xt=urn:btih:$hash&so=1", place))
                })
            assertEquals(LocalFileBatchOutcome.UNCERTAIN, result.skipOutcome)
            assertFalse(result.skipsConfirmed)
            assertFalse(policy)
            assertNull(result.start)
            assertTrue(engine.list().single().stopped)
        }
    }

    @Test fun onlyTheStoppedRegistrationCanReceiveReviewedFilesAndStart() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val bytes = ByteArray(32_768) { it.toByte() }
            val definition = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("set",
                listOf("a", "b").map { name ->
                    TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { ByteArrayInputStream(bytes) }
                }))
            val result = LocalAddExecution.torrent(engine, definition.torrent, temp.newFolder("place"),
                skipsRequested = true, reviewedSkips = { listOf(it.last()) }, startNow = false,
                reviewedPriorities = { mapOf(it.first().index to 7) })
            val row = (result.added as LocalAddResult.AddedStopped).status
            val hash = row.infoHash
            assertEquals(LocalFileBatchOutcome.VERIFIED, result.skipOutcome)
            assertEquals(LocalFileBatchOutcome.VERIFIED, result.priorityOutcome)
            val files = requireNotNull(engine.files(hash))
            assertEquals(7, files.first().priority)
            assertFalse(files.last().wanted)
            val policy = FinishInOrderRecord(FinishInOrderPlanner.Policy(FinishInOrderPlanner.Mode.BALANCED,
                files.map { FinishInOrderPlanner.OrderedFile(it.index, it.path, it.sizeBytes) }))
            val change = FinishInOrderPlanner.Change(files.first().index, 7, 1)
            assertTrue(engine.registrationCurrent(row))
            for (stale in listOf(row.copy(nativeReviewToken = "removed"),
                row.copy(verifiedV2Identity = TorrentIdentity(hash, "b".repeat(64))))) {
                assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
                    engine.setFilePriority(hash, files.first(), 1, registration = stale))
                assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
                    engine.setFilesWantedBatch(hash, listOf(files.last()), true, registration = stale))
                assertFalse(engine.registrationCurrent(stale))
                assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
                    engine.applyFinishInOrder(hash, policy, listOf(change), registration = stale))
                assertFalse(engine.setSequentialDownload(hash, true, registration = stale))
                assertFalse(engine.beginStoppedVerification(hash, stale))
                assertEquals(LocalCommandOutcome.REFUSED, engine.setRegisteredStarted(stale, true).outcome)
            }
            assertTrue(engine.registrationStillStopped(row))
            assertEquals(files.map { it.priority }, requireNotNull(engine.files(hash)).map { it.priority })
            assertEquals(LocalCommandOutcome.VERIFIED, engine.setRegisteredStarted(row, true).outcome)
        } finally { engine.close() }
    }
}
