package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.*
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** O178/O180: a file past the 2 GiB signed 32-bit boundary is rebuilt from another transfer and verified on disk. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalFilmSizedRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    private val piece = 32 * 1024 * 1024
    private val size = Int.MAX_VALUE + 2L * piece + 123

    /** Mostly holes, with a different mark in every 16 MiB, so neither the disk nor any two pieces are full of the same bytes. */
    private fun film(file: File, upTo: Long = size) = java.io.RandomAccessFile(file, "rw").use { out ->
        out.setLength(0)
        out.setLength(size)
        for (at in 0 until upTo step piece / 2L) { out.seek(at + 77); out.writeLong(at xor 0x5eed_5eed_5eedL) }
    }

    private fun mark(file: File, at: Long) = java.io.RandomAccessFile(file, "r").use { it.seek(at + 77); it.readLong() }

    @Test fun aFilePastTwoGibibytesIsRebuiltFromAnotherTransfer() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("app-state").canonicalFile
        val donorPlace = temp.newFolder("donor").canonicalFile
        val targetPlace = temp.newFolder("target").canonicalFile
        val donorFile = File(donorPlace, "film.bin").also { film(it) }
        val targetFile = File(targetPlace, "film.bin").also { film(it) }
        fun definition(file: File, width: Int) =
            TorrentBuilder().path(file).pieceSize(width).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val definitions = listOf(donorFile to piece / 2, targetFile to piece).parallelStream().map { (file, width) -> definition(file, width) }.toList()
        // Everything from here on is missing in the destination, on both sides of the boundary.
        val missingFrom = 62L * piece
        film(targetFile, missingFrom)
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            fun add(meta: ByteArray, place: File) = (engine.addStoppedChecked(meta, place) as LocalAddResult.AddedStopped).status
            val donor = add(definitions[0], donorPlace)
            val added = add(definitions[1], targetPlace)
            for (row in listOf(donor, added)) assertEquals(LocalCommandOutcome.VERIFIED, 
                // The wait for the largest allowed file must be one the engine accepts.
                engine.recheckRegistration(row, engine.checkTime(StoppedPieceComparison.SEARCH_LIMIT)).outcome)
            val target = requireNotNull(engine.status(added.infoHash))
            assertEquals(missingFrom, target.doneBytes)
            val source = requireNotNull(LocalStoppedSwarmReview.source(engine, donor.infoHash))
            val destination = requireNotNull(LocalStoppedSwarmReview.job(target))
            val hint = requireNotNull(LocalStoppedSwarmReview.suggestions(engine, destination) { true })
            assertTrue("found without reading a byte: ${hint.size}", hint.isEmpty() || hint.single().source == source)
            val review = requireNotNull(LocalStoppedSwarmReview.review(engine, source, destination, { true }) {})
            assertEquals(size - missingFrom, review.evidence.compatible)
            assertTrue(review.completeTarget)
            val result = LocalStoppedReconstruction.run(engine, review, root, LocalStoppedReconstruction.newId(), { false }) {}
            assertTrue(result.message, "Every piece verified." in result.message)
            val moved = requireNotNull(engine.status(target.infoHash))
            assertEquals(1_000_000, moved.progressPpm)
            val rebuilt = File(moved.savePath, "film.bin")
            assertEquals(size, rebuilt.length())
            for (at in listOf(0L, missingFrom, 128L * (piece / 2))) {
                assertEquals(at xor 0x5eed_5eed_5eedL, mark(rebuilt, at))
                assertEquals(at xor 0x5eed_5eed_5eedL, mark(donorFile, at))
            }
            assertEquals("the original keeps its gap", 0L, mark(targetFile, missingFrom))
        }
    }
}
