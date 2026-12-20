package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.EngineLocalDetailsPort
import io.github.gamesbyian.chunks.reviewShareMode
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O217 with the real native library: entry records every original file choice durably before the
 * flag, file-choice changes are refused while held, and Exit restores the exact choices across
 * restarts, including after an interrupted exit.
 */
class LocalShareModeEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = mutableListOf<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun close() = engines.forEach { runCatching { it.close() } }

    private fun engine(state: File?) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", stateDirectory = state, enableDht = false, enableLsd = false
    )).also { it.start(); engines += it }

    private fun restart(old: LocalTorrentEngine, state: File): LocalTorrentEngine {
        assertTrue(old.saveResumeData() >= 1)
        old.close(); engines.remove(old)
        return engine(state).also { assertTrue(it.restoreProblems.toString(), it.restoreProblems.isEmpty()) }
    }

    private fun added(engine: LocalTorrentEngine): LocalTransferStatus {
        val parent = temp.newFolder()
        val root = File(parent, "pack").apply { mkdirs() }
        File(root, "a.bin").writeBytes(ByteArray(40_000) { 1 })
        File(root, "b.bin").writeBytes(ByteArray(40_000) { 2 })
        File(root, "c.bin").writeBytes(ByteArray(40_000) { 3 })
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        // Added stopped beside empty storage: nothing downloads during the test.
        return (engine.addStopped(torrent, temp.newFolder()) as LocalAddResult.AddedStopped).status
    }

    private fun priorities(engine: LocalTorrentEngine, hash: String) = engine.files(hash)!!.sortedBy { it.index }.map { it.priority }

    @Test fun detailsShareModePinsTheFullOwnerAndRestoresChoicesForBothBep52Kinds() {
        for (pure in listOf(true, false)) {
            val state = temp.newFolder()
            var engine = engine(state)
            val file = temp.newFile().apply { writeBytes(ByteArray(65536) { 42 }) }
            val bytes = TorrentBuilder().path(file).pieceSize(16384)
                .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val id = TorrentMetainfoReader.inspectV2(bytes).identity
            val added = (engine.addStoppedChecked(bytes, temp.newFolder(), id) as LocalAddResult.AddedStopped).status
            val key = added.infoHash
            assertEquals(LocalFileBatchOutcome.VERIFIED, engine.setFilePriority(key, requireNotNull(engine.files(key)).single(), 1))
            fun observation() = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL,
                requireNotNull(engine.exactStatus(id)))
            val row = observation()
            val port = EngineLocalDetailsPort(engine)
            val hash = row.key.infoHash
            assertEquals(if (pure) 64 else 40, hash.length)
            assertEquals(null, port.reviewShareMode(hash, row.copy(localRegistration = "stale")))
            assertEquals(null, port.reviewShareMode(hash, row.copy(reportedSaveFolder = state.path)))
            val before = requireNotNull(port.reviewShareMode(hash, row))
            assertFalse(before.second.live)
            assertEquals(LocalShareModeOutcome.ENTERED, port.enterShareMode(before.first))
            assertTrue(requireNotNull(port.reviewShareMode(hash, row)).second.recorded)
            engine = restart(engine, state)
            val reopened = EngineLocalDetailsPort(engine)
            assertEquals(null, reopened.reviewShareMode(hash, row))
            assertEquals(LocalShareModeOutcome.NOT_STOPPED, reopened.exitShareMode(before.first))
            val after = requireNotNull(reopened.reviewShareMode(hash, observation()))
            assertTrue(after.second.live && after.second.recorded)
            assertEquals(LocalShareModeOutcome.EXITED, reopened.exitShareMode(after.first))
            engine = restart(engine, state)
            assertEquals(listOf(1), priorities(engine, key))
            assertEquals(LocalShareModeStatus(false, false, true), engine.shareMode(key))
            assertTrue(observation().started == false)
        }
    }

    @Test fun entryRecordsChoicesRefusesEditsAndExitRestoresThemAcrossRestarts() {
        val state = temp.newFolder("state")
        var engine = engine(state)
        val row = added(engine)
        val hash = row.infoHash
        val files = engine.files(hash)!!.sortedBy { it.index }
        assertEquals(LocalFileBatchOutcome.VERIFIED, engine.setFilePriority(hash, files[0], 1))
        assertEquals(LocalCommandOutcome.VERIFIED, engine.setFileWanted(hash, engine.files(hash)!!.first { it.index == 2 }, false))
        val original = priorities(engine, hash)
        assertEquals(listOf(1, 4, 0), original)

        val current = engine.status(hash)!!
        assertEquals(LocalShareModeOutcome.ENTERED, engine.enterShareMode(current))
        assertEquals(LocalShareModeStatus(live = true, recorded = true, durable = true), engine.shareMode(hash))
        assertTrue(File(state.parentFile, "state-share-mode/$hash.share").isFile)
        // A second entry, and any file-choice change, is refused while held.
        assertEquals(LocalShareModeOutcome.CHANGED, engine.enterShareMode(engine.status(hash)!!))
        val now = engine.files(hash)!!.first { it.index == 1 }
        assertEquals(LocalCommandOutcome.REFUSED, engine.setFileWanted(hash, now, true))

        engine = restart(engine, state)
        assertEquals(LocalShareModeStatus(live = true, recorded = true, durable = true), engine.shareMode(hash))
        assertTrue(engine.status(hash)!!.stopped)

        assertEquals(LocalShareModeOutcome.EXITED, engine.exitShareMode(engine.status(hash)!!))
        assertEquals(original, priorities(engine, hash))
        assertEquals(LocalShareModeStatus(live = false, recorded = false, durable = true), engine.shareMode(hash))
        assertFalse(File(state.parentFile, "state-share-mode/$hash.share").exists())

        engine = restart(engine, state)
        assertEquals(original, priorities(engine, hash))
        assertEquals(LocalShareModeStatus(live = false, recorded = false, durable = true), engine.shareMode(hash))
        assertEquals(LocalShareModeOutcome.NO_RECORD, engine.exitShareMode(engine.status(hash)!!))
    }

    @Test fun anInterruptedExitIsCompletedFromTheRecord() {
        val state = temp.newFolder("state")
        var engine = engine(state)
        val row = added(engine)
        val hash = row.infoHash
        assertEquals(LocalFileBatchOutcome.VERIFIED,
            engine.setFilePriority(hash, engine.files(hash)!!.first { it.index == 1 }, 7))
        val original = priorities(engine, hash)
        assertEquals(LocalShareModeOutcome.ENTERED, engine.enterShareMode(engine.status(hash)!!))
        // Simulate a crash after the flag cleared but before choices were restored and the record removed.
        val field = LocalTorrentEngine::class.java.getDeclaredField("handles").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val handle = (field.get(engine) as Map<String, org.libtorrent4j.TorrentHandle>).getValue(hash)
        handle.unsetFlags(org.libtorrent4j.TorrentFlags.SHARE_MODE)
        engine = restart(engine, state)
        val status = assertNotNull(engine.shareMode(hash)).let { engine.shareMode(hash)!! }
        assertTrue(status.recorded)
        // Still held: the record alone blocks other file-choice changes.
        assertEquals(LocalCommandOutcome.REFUSED,
            engine.setFileWanted(hash, engine.files(hash)!!.first { it.index == 0 }, true))
        assertEquals(LocalShareModeOutcome.EXITED, engine.exitShareMode(engine.status(hash)!!))
        assertEquals(original, priorities(engine, hash))
    }

    @Test fun entryIsRefusedWhileRunningOrWithoutDurableState() {
        val memory = engine(null)
        val row = added(memory)
        assertEquals(LocalShareModeOutcome.UNAVAILABLE, memory.enterShareMode(row))
        val state = temp.newFolder("state")
        val durable = engine(state)
        val second = added(durable)
        assertEquals(LocalCommandOutcome.VERIFIED, durable.resume(second.infoHash).outcome)
        assertEquals(LocalShareModeOutcome.NOT_STOPPED, durable.enterShareMode(durable.status(second.infoHash)!!))
        assertFalse(durable.shareMode(second.infoHash)!!.live)
    }

    private fun handle(engine: LocalTorrentEngine, hash: String): org.libtorrent4j.TorrentHandle {
        val field = LocalTorrentEngine::class.java.getDeclaredField("handles").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return (field.get(engine) as Map<String, org.libtorrent4j.TorrentHandle>).getValue(hash)
    }

    @Test fun aRecordFromAnEarlierRegistrationNeitherHoldsNorRestores() {
        val state = temp.newFolder("state")
        val engine = engine(state)
        val hash = added(engine).infoHash
        assertEquals(LocalShareModeOutcome.ENTERED, engine.enterShareMode(engine.status(hash)!!))
        handle(engine, hash).unsetFlags(org.libtorrent4j.TorrentFlags.SHARE_MODE)
        // Rewrite the record as one left by an earlier registration (another added time).
        val file = File(state.parentFile, "state-share-mode/$hash.share")
        val lines = file.readLines().toMutableList()
        lines[4] = "1"
        file.writeText(lines.joinToString("\n"))
        val status = engine.shareMode(hash)!!
        assertFalse(status.live || status.recorded)
        assertEquals(LocalShareModeOutcome.NO_RECORD, engine.exitShareMode(engine.status(hash)!!))
        assertEquals(LocalCommandOutcome.VERIFIED,
            engine.setFileWanted(hash, engine.files(hash)!!.first { it.index == 0 }, true))
    }

    @Test fun unrecordedShareModeCanBeTurnedOffWithoutInventingChoices() {
        val state = temp.newFolder("state")
        val engine = engine(state)
        val hash = added(engine).infoHash
        handle(engine, hash).setFlags(org.libtorrent4j.TorrentFlags.SHARE_MODE)
        Thread.sleep(200)
        assertEquals(LocalShareModeStatus(live = true, recorded = false, durable = true), engine.shareMode(hash))
        assertEquals(LocalCommandOutcome.REFUSED,
            engine.setFileWanted(hash, engine.files(hash)!!.first { it.index == 0 }, true))
        assertEquals(LocalShareModeOutcome.NO_RECORD, engine.exitShareMode(engine.status(hash)!!))
        assertEquals(LocalShareModeOutcome.CLEARED, engine.clearUnrecordedShareMode(engine.status(hash)!!))
        assertFalse(engine.shareMode(hash)!!.live)
        assertEquals(LocalCommandOutcome.VERIFIED,
            engine.setFileWanted(hash, engine.files(hash)!!.first { it.index == 0 }, true))
    }
}
