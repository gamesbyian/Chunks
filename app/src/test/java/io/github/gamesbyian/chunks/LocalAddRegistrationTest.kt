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
