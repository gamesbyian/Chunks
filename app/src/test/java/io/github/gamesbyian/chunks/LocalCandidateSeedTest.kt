package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalCandidateSeedTest {
    @get:Rule val temp = TemporaryFolder()

    private val bytes = ByteArray(100_003) { (it * 31).toByte() }

    private fun torrent(piece: Int) = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("a.bin", listOf(
        TorrentMetainfoBuilder.Entry(listOf("a.bin"), bytes.size.toLong()) { bytes.inputStream() }), pieceLength = piece)).torrent

    @Test fun aVerifiedCopySeedsAsItsOwnJobAndABadOneNeverStarts() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val from = temp.newFolder("from").canonicalFile
            File(from, "a.bin").writeBytes(bytes)
            val first = (engine.addStoppedChecked(torrent(16384), from) as LocalAddResult.AddedStopped).status
            engine.recheckRegistration(first)
            fun copy(name: String, piece: Int, data: ByteArray): LocalCandidateSeed.Copy {
                val folder = temp.newFolder(name).canonicalFile
                File(folder, "a.bin").writeBytes(data)
                val definition = torrent(piece)
                return LocalCandidateSeed.Copy(definition, TorrentMetainfoReader.reviewLocalFile(definition).identity, folder)
            }
            fun row(copy: LocalCandidateSeed.Copy) = engine.list().single { it.savePath == copy.folder.path }

            val good = copy("good", 32768, bytes)
            assertEquals(LocalCandidateSeed.Result.SEEDING, LocalCandidateSeed.run(engine, good, true, 20_000))
            assertEquals(LocalTransferState.SEEDING, row(good).state)
            assertEquals(0L, row(good).payloadDownloadedBytes)
            assertEquals("one attempt cannot add it twice", LocalCandidateSeed.Result.REFUSED,
                LocalCandidateSeed.run(engine, good, true, 20_000))

            val bad = copy("bad", 65536, bytes.clone().also { it[70_000]++ })
            assertEquals(LocalCandidateSeed.Result.INCOMPLETE, LocalCandidateSeed.run(engine, bad, true, 20_000))
            assertTrue(row(bad).stopped)

            val quiet = copy("quiet", 131072, bytes)
            assertEquals(LocalCandidateSeed.Result.VERIFIED, LocalCandidateSeed.run(engine, quiet, false, 20_000))
            assertTrue(row(quiet).stopped)

            val source = requireNotNull(engine.exactStatus(first.infoHash))
            assertTrue(source.stopped)
            assertEquals(first.nativeReviewToken, source.nativeReviewToken)
            assertArrayEquals(bytes, File(from, "a.bin").readBytes())
        }
    }
}
