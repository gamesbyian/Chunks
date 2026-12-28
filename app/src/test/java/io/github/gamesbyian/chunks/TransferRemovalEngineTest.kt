package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The shared Remove against the real engine and real files. Plain JVM: link counts are not readable under Robolectric. */
class TransferRemovalEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private fun withJob(test: (LocalTorrentEngine, LocalTransferStatus, File) -> Unit) {
        DesktopLibtorrent.ensureLoaded()
        val folder = temp.newFolder("place")
        val payload = File(folder, "film.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        File(folder, "unrelated.txt").writeText("keep me")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("film.bin", listOf(
                TorrentMetainfoBuilder.Entry(listOf("film.bin"), 3) { byteArrayOf(1, 2, 3).inputStream() }))).torrent
            test(engine, (engine.addStopped(torrent, folder) as LocalAddResult.AddedStopped).status, payload)
            assertEquals("keep me", File(folder, "unrelated.txt").readText())
        }
    }

    private fun remove(engine: LocalTorrentEngine, shown: LocalTransferStatus, files: Boolean, owned: Boolean = true): RemovalResult {
        LocalMutationFence.revision.let { it.acceptObservation(it.snapshot(), engine.list()) }
        val row = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, shown)
        val target = RemovalTarget(TypedRemoveTarget("This device", { null }) { owned }, local = { EngineLocalDetailsPort(engine) })
        return runBlocking { removeTransfer(row, target, files, ProtocolOperationReceiptOwner()) { _, _ -> } }
    }

    @Test fun keepingFilesRemovesOnlyTheJob() = withJob { engine, shown, payload ->
        assertEquals(RemovalPhase.REMOVED, remove(engine, shown, files = false).phase)
        assertNull(engine.status(shown.infoHash))
        assertArrayEquals(byteArrayOf(1, 2, 3), payload.readBytes())
    }

    @Test fun deletingFilesIsReportedOnlyWithTheFilesGone() = withJob { engine, shown, payload ->
        val result = remove(engine, shown, files = true)
        assertEquals(result.text, RemovalPhase.REMOVED_WITH_FILES, result.phase)
        assertNull(engine.status(shown.infoHash))
        assertFalse(payload.exists())
    }

    @Test fun aReplacedOrDisownedTransferIsLeftAlone() = withJob { engine, shown, payload ->
        assertEquals(RemovalPhase.NOT_REMOVED, remove(engine, shown, files = true, owned = false).phase)
        assertEquals(RemovalPhase.NOT_REMOVED, remove(engine, shown.copy(savePath = shown.savePath + "/moved"), files = true).phase)
        assertNotNull(engine.status(shown.infoHash))
        assertArrayEquals(byteArrayOf(1, 2, 3), payload.readBytes())
    }
}
