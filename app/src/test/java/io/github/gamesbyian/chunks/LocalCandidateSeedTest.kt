package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalPayloadCopy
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

    /** Three files, one of them empty, joined into one and cut again at other places. */
    @Test fun joinedAndSplitLayoutsAreProposedCopiedAndSeededWithoutChangingTheSource() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        fun define(name: String, sizes: List<Pair<String, Int>>, piece: Int, data: ByteArray = bytes): ByteArray {
            var from = 0
            val entries = sizes.map { (file, size) ->
                val part = data.copyOfRange(from, from + size)
                from += size
                TorrentMetainfoBuilder.Entry(listOf(file), size.toLong()) { part.inputStream() }
            }
            return TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name, entries, pieceLength = piece)).torrent
        }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val from = temp.newFolder("from").canonicalFile
            val sizes = listOf("1.part" to 40_000, "2.empty" to 0, "3.part" to 60_003)
            var at = 0
            for ((name, size) in sizes) {
                File(from, "set/$name").apply { parentFile!!.mkdirs() }.writeBytes(bytes.copyOfRange(at, at + size))
                at += size
            }
            val first = (engine.addStoppedChecked(define("set", sizes, 16384), from) as LocalAddResult.AddedStopped).status
            engine.recheckRegistration(first)
            val hash = first.infoHash
            val port = EngineLocalDetailsPort(engine)
            val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
            fun ticket(definition: ByteArray) = LocalCrossSeedComparison.compareReport(port, hash, source,
                SharedTorrentDocument.comparisonStream(definition.inputStream()))
            fun cut(definition: ByteArray, folder: File): LocalPayloadCopy.Result {
                val ticket = requireNotNull(ticket(definition).verification)
                assertTrue(ticket.recut != null && ticket.mappingRequired && LocalCandidateCopy.supported(ticket))
                assertNull("Never a one-to-one rename", LocalCandidateCopy.renamed(ticket))
                val files = ticket.candidateMembers.map { it.path to it.sizeBytes }
                return engine.copyReviewedPayload(hash, folder, { false }, {}, source.owner(),
                    recut = LocalPayloadCopy.Recut(requireNotNull(port.files(hash)).map { it.path }, files)).second
            }
            suspend fun seeds(definition: ByteArray, folder: File) = LocalCandidateSeed.run(engine, LocalCandidateSeed.Copy(
                definition, TorrentMetainfoReader.reviewLocalFile(definition).identity, folder), true, 20_000)

            // Same piece length: the piece hashes already agree. Another length: only a full check can tell.
            for (piece in listOf(16384, 32768)) {
                val definition = define("whole.bin", listOf("whole.bin" to bytes.size), piece)
                assertEquals(LocalCrossSeedComparison.Result.RECUT_LAYOUT, ticket(definition).result)
                val folder = temp.newFolder("joined$piece").canonicalFile
                val copied = cut(definition, folder) as LocalPayloadCopy.Result.Copied
                assertArrayEquals(bytes, folder.walk().single { it.isFile }.readBytes())
                assertTrue(copied.originals.all { LocalPayloadCopy.originalIntact(from.toPath(), it) })
                assertEquals(LocalCandidateSeed.Result.SEEDING, seeds(definition, folder))
            }
            val split = define("cut", listOf("x" to 10, "y" to 39_990, "z" to 60_000, "tail" to 3), 65536)
            assertEquals(listOf("1.part 0 10 false", "1.part 10 39990 false", "3.part 0 60000 false", "3.part 60000 3 false"),
                requireNotNull(ticket(split).verification).parts().map { it.single().run { "${path.substringAfter('/')} $offset $length $whole" } })
            val folder = temp.newFolder("split").canonicalFile
            assertTrue(cut(split, folder) is LocalPayloadCopy.Result.Copied)
            assertEquals(LocalCandidateSeed.Result.SEEDING, seeds(split, folder))
            assertTrue("An existing name is never written to", cut(split, folder) is LocalPayloadCopy.Result.Refused)

            // Equal piece lengths with other hashes are already contradicted. So is another total size.
            val changed = bytes.clone().also { it[70_000]++ }
            assertNull(ticket(define("whole.bin", listOf("whole.bin" to bytes.size), 16384, changed)).verification)
            assertNull(ticket(define("whole.bin", listOf("whole.bin" to bytes.size - 1), 32768)).verification)
            assertTrue(requireNotNull(engine.exactStatus(hash)).stopped)
            assertArrayEquals(bytes, File(from, "set").listFiles()!!.sorted().map { it.readBytes() }.reduce(ByteArray::plus))
        }
    }

    @Test fun aSourceThatChangesDuringACutCopyLeavesNothingBehind() {
        DesktopLibtorrent.ensureLoaded()
        val from = temp.newFolder("from").canonicalFile
        File(from, "a").writeBytes(bytes)
        File(from, "b").writeBytes(bytes)
        for (change in listOf<(File) -> Unit>({ it.appendBytes(byteArrayOf(1)) }, { it.writeBytes(ByteArray(5)) }, { it.delete() })) {
            val to = temp.newFolder().canonicalFile
            val result = LocalPayloadCopy.copy(from, to, listOf("a", "b"), listOf(bytes.size.toLong(), bytes.size.toLong()),
                targets = listOf("t/1", "t/2", "t/3"), targetLengths = listOf(5L, bytes.size.toLong(), bytes.size - 5L),
                usableSpace = { Long.MAX_VALUE }, afterFile = { if (it == 1) change(File(from, "b")) })
            assertEquals(true, (result as LocalPayloadCopy.Result.Stopped).cleaned)
            assertEquals(emptyList<File>(), to.listFiles()!!.toList())
            File(from, "b").writeBytes(bytes)
        }
        assertTrue(LocalPayloadCopy.copy(from, temp.newFolder().canonicalFile, listOf("a"), listOf(bytes.size.toLong()),
            targets = listOf("x"), targetLengths = listOf(5L)) is LocalPayloadCopy.Result.Refused)
    }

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
