package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalCrossSeedComparison.Verification
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalFolderHistory
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O061: files split or joined in order, proven against the candidate's own pieces and registered as a second job. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
class LocalJoinedCopyTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()

    private fun v1(name: String, files: List<Pair<List<String>, ByteArray>>, width: Int, private: Boolean = false,
                   padded: Boolean = false) =
        TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name, files.map { (path, bytes) ->
            TorrentMetainfoBuilder.Entry(path, bytes.size.toLong()) { bytes.inputStream() }
        }, pieceLength = width, private = private, alignFiles = padded)).torrent

    private fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        stateDirectory = temp.newFolder())).also { it.start() }

    private fun seed(engine: LocalTorrentEngine, definition: ByteArray, place: File): String {
        val row = (engine.addStoppedChecked(definition, place) as LocalAddResult.AddedStopped).status
        assertEquals(1_000_000, engine.recheckRegistration(row).status?.progressPpm)
        return row.infoHash
    }

    private fun report(port: LocalDetailsPort, hash: String, candidate: ByteArray) = LocalCrossSeedComparison.compareReport(
        port, hash, requireNotNull(LocalCrossSeedComparison.capture(port, hash)),
        SharedTorrentDocument.comparisonStream(candidate.inputStream()))

    private val bytes = kotlin.random.Random(6101).nextBytes(150_001)
    private val parts = listOf(bytes.copyOfRange(0, 50_001), bytes.copyOfRange(50_001, 50_002), bytes.copyOfRange(50_002, bytes.size))
    private val names = listOf("film.001", "film.002", "film.003")

    @Test fun splitPartsJoinIntoTheCandidatesSingleFile() {
        val place = temp.newFolder("place").canonicalFile
        val to = temp.newFolder("copies").canonicalFile
        val set = File(place, "Set").apply { check(mkdir()) }
        names.zip(parts).forEach { (name, part) -> File(set, name).writeBytes(part) }
        val source = v1("Set", names.zip(parts).map { (name, part) -> listOf(name) to part }, 16_384)
        val candidate = v1("film.mkv", listOf(listOf("film.mkv") to bytes), 32_768)
        val history = LocalFolderHistory(temp.newFolder("history"))
        engine().use { engine ->
            val hash = seed(engine, source, place)
            val port = EngineLocalDetailsPort(engine)
            val report = report(port, hash, candidate)
            assertEquals(LocalCrossSeedComparison.Result.SPLIT_OR_JOINED, report.result)
            val ticket = requireNotNull(report.verification)
            assertTrue(ticket.mappingRequired)
            assertNull(ticket.candidatePaths())
            assertEquals(names.map { "Set/$it" }, ticket.joinedSources().single().second)
            assertEquals(Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
            fun copy(progress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false }) =
                LocalCandidateCopy.run(engine, ticket, to, history, cancelled, progress)

            val taken = File(to, "film.mkv").apply { writeText("keep") }
            assertEquals("REFUSED", copy().name)
            assertEquals("keep", taken.readText())
            assertTrue(taken.delete())
            // One changed byte in the smallest part is refused before anything is written.
            File(set, names[1]).writeBytes(byteArrayOf(parts[1][0].inc()))
            assertEquals(Verification.MISMATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
            assertEquals("REFUSED", copy().name)
            assertTrue(to.list()!!.isEmpty())
            File(set, names[1]).writeBytes(parts[1])
            var stop = false
            assertEquals("CLEANED", copy({ stop = true }, { stop }).name)
            assertTrue(to.list()!!.isEmpty())
            // Another writer's bytes at the finished name are never called verified, and never removed.
            val wrong = bytes.reversedArray()
            assertEquals("REMAINS", copy({ if (it == bytes.size.toLong()) taken.writeBytes(wrong) }).name)
            assertArrayEquals(wrong, taken.readBytes())
            assertTrue(taken.delete())

            assertEquals("VERIFIED", copy().name)
            assertArrayEquals(bytes, taken.readBytes())
            names.zip(parts).forEach { (name, part) -> assertArrayEquals(part, File(set, name).readBytes()) }
            assertEquals(listOf(hash), engine.completeIdentityInventory())
            val second = (engine.addStoppedChecked(candidate, to) as LocalAddResult.AddedStopped).status
            assertEquals(1_000_000, engine.recheckRegistration(second).status?.progressPpm)
        }
    }

    @Test fun aSingleFileSplitsIntoTheCandidatesFoldersEvenWithDeclaredPadding() {
        val place = temp.newFolder("place").canonicalFile
        val file = File(place, "film.mkv").apply { writeBytes(bytes) }
        val source = v1(file.name, listOf(listOf(file.name) to bytes), 16_384)
        val split = names.zip(parts).map { (name, part) -> listOf("discs", name) to part }
        engine().use { engine ->
            val hash = seed(engine, source, place)
            val port = EngineLocalDetailsPort(engine)
            for (padded in listOf(false, true)) {
                val to = temp.newFolder("copies-$padded").canonicalFile
                val ticket = requireNotNull(report(port, hash, v1("Set", split, 16_384, padded = padded)).verification)
                assertEquals(padded, ticket.candidateMembers.any { it.padding })
                assertEquals("VERIFIED", LocalCandidateCopy.run(engine, ticket, to, LocalFolderHistory(temp.newFolder()), { false }) {}.name)
                assertEquals(setOf("Set/discs/film.001", "Set/discs/film.002", "Set/discs/film.003"),
                    to.walkTopDown().filter { it.isFile }.map { it.relativeTo(to).path }.toSet())
                for ((path, part) in split) assertArrayEquals(part, File(to, "Set/" + path.joinToString("/")).readBytes())
                assertArrayEquals(bytes, file.readBytes())
            }
        }
    }

    @Test fun contradictedPrivateAndV2SplitsNeverReachACopy() {
        val place = temp.newFolder("place").canonicalFile
        val file = File(place, "film.mkv").apply { writeBytes(bytes) }
        val split = names.zip(parts).map { (name, part) -> listOf(name) to part }
        engine().use { engine ->
            val hash = seed(engine, v1(file.name, listOf(listOf(file.name) to bytes), 16_384), place)
            val port = EngineLocalDetailsPort(engine)
            // The same unpadded geometry with other hashes can never be the same stream.
            val altered = split.dropLast(1) + (split.last().first to split.last().second.reversedArray())
            assertNull(report(port, hash, v1("Set", altered, 16_384)).verification)
            // With other geometry only the bytes can decide, and they do.
            val doubtful = requireNotNull(report(port, hash, v1("Set", altered, 32_768)).verification)
            assertEquals(Verification.MISMATCH, LocalCrossSeedComparison.verify(port, hash, doubtful))
            val short = split.dropLast(1) + (split.last().first to split.last().second.copyOf(10))
            assertNull(report(port, hash, v1("Set", short, 32_768)).verification)
            val private = requireNotNull(report(port, hash, v1("Set", split, 32_768, private = true)).verification)
            assertEquals(Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, private))
            assertFalse(LocalCandidateCopy.supported(private))
            val folder = File(temp.newFolder("v2"), "Set").apply { check(mkdir()) }
            names.zip(parts).forEach { (name, part) -> File(folder, name).writeBytes(part) }
            val v2 = TorrentBuilder().path(folder).pieceSize(16_384).flags(TorrentBuilder.V2_ONLY).generate().entry().bencode()
            assertNull(report(port, hash, v2).verification)
        }
    }

    @Test fun reorderedFilesAreNotCalledSplitButTheSameStreamCutElsewhereIs() {
        val padding = io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile("Set/.pad/8192", 8_192, true)
        fun files(vararg sizes: Long) = sizes.mapIndexed { i, size ->
            io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile("Set/$i", size, false)
        }
        assertFalse(LocalCrossSeedComparison.joinedLayout(files(24_576, 32_768), files(32_768, 24_576) + padding, true))
        assertTrue(LocalCrossSeedComparison.joinedLayout(files(5, 7), files(7, 5), false))
        assertFalse(LocalCrossSeedComparison.joinedLayout(files(5, 0, 7), files(5, 7), false))
        for (differ in listOf(false, true)) {
            assertTrue(LocalCrossSeedComparison.joinedLayout(files(5, 7), files(12), differ))
            assertFalse(LocalCrossSeedComparison.joinedLayout(files(5, 7), files(13), differ))
        }
        // One stream, cut at 50,001 or at 100,000: the same two sizes in the other order.
        val place = temp.newFolder("place").canonicalFile
        val set = File(place, "Set").apply { check(mkdir()) }
        val cut = 50_001
        val source = listOf("a" to bytes.copyOfRange(0, cut), "b" to bytes.copyOfRange(cut, bytes.size))
        source.forEach { (name, part) -> File(set, name).writeBytes(part) }
        val other = listOf("x" to bytes.copyOfRange(0, bytes.size - cut), "y" to bytes.copyOfRange(bytes.size - cut, bytes.size))
        engine().use { engine ->
            val hash = seed(engine, v1("Set", source.map { (name, part) -> listOf(name) to part }, 16_384), place)
            val port = EngineLocalDetailsPort(engine)
            val found = report(port, hash, v1("Other", other.map { (name, part) -> listOf(name) to part }, 16_384))
            assertEquals(LocalCrossSeedComparison.Result.SPLIT_OR_JOINED, found.result)
            assertEquals(Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, requireNotNull(found.verification)))
        }
    }
}
