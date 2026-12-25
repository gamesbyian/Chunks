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

    /** Same sizes and first pieces, another tail: the padded last piece alone already refuses the pairing. */
    @Test fun sizePairingIsNeverProposedAgainstAPaddedLastPiece() {
        val place = temp.newFolder("place").canonicalFile
        val set = File(place, "Set").apply { check(mkdir()) }
        val short = bytes.copyOf(24_576)
        val full = bytes.copyOf(16_384) + bytes.copyOfRange(40_000, 56_384)
        File(set, "a.bin").writeBytes(short)
        File(set, "b.bin").writeBytes(full)
        val source = v1("Set", listOf(listOf("a.bin") to short, listOf("b.bin") to full), 16_384, padded = true)
        engine().use { engine ->
            val hash = seed(engine, source, place)
            val port = EngineLocalDetailsPort(engine)
            fun ticket(last: ByteArray) = report(port, hash, v1("New", listOf(listOf("first.bin") to full,
                listOf("last.bin") to last), 16_384, padded = true)).verification
            assertEquals(listOf(1, 0), requireNotNull(ticket(short)).candidateSourceOrdinals.filterNotNull())
            // The candidate's own last piece ends the torrent, so it is not comparable with a padded one: a proposal only.
            val other = requireNotNull(ticket(short.copyOf().apply { this[lastIndex]++ }))
            assertEquals(Verification.MISMATCH, LocalCrossSeedComparison.verify(port, hash, other))
        }
        fun file(path: String, size: Long, padding: Boolean = false) = io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile(path, size, padding)
        val width = 16L
        val left = listOf(file("a", 24), file(".pad/8", 8, true), file("b", 32))
        val right = listOf(file("first", 32), file("last", 24), file(".pad/8", 8, true))
        fun hash(vararg pieces: Int) = pieces.flatMap { piece -> List(20) { piece.toByte() } }.toByteArray()
        fun refused(candidate: List<io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile>, vararg pieces: Int) =
            LocalCrossSeedComparison.refusedByPieces(left, hash(1, 2, 1, 3), candidate, hash(*pieces), listOf(1, 0, null), width)
        assertFalse(refused(right, 1, 3, 1, 2))
        assertTrue("another padded tail", refused(right, 1, 3, 1, 3))
        assertTrue("another full piece", refused(right, 1, 3, 4, 2))
        assertFalse("a tail that ends the torrent hashes differently", refused(right.dropLast(1), 1, 3, 1, 3))
    }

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
            assertEquals(LocalCrossSeedComparison.Result.RECUT_LAYOUT, report.result)
            val ticket = requireNotNull(report.verification)
            assertTrue(ticket.mappingRequired)
            assertNull(ticket.candidatePaths())
            assertEquals(names.map { "Set/$it" }, ticket.parts().single().map { it.path })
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

    @Test fun contradictedAndPrivateSplitsNeverReachACopy() {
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
            val doubted = requireNotNull(report(port, hash, v2).verification)
            assertEquals(Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, doubted))
            for (hybrid in listOf(false, true)) {
                File(folder, names[1]).writeBytes(byteArrayOf(parts[1][0].inc()))
                val wrong = TorrentBuilder().path(folder).pieceSize(16_384).apply { if (!hybrid) flags(TorrentBuilder.V2_ONLY) }
                    .generate().entry().bencode()
                val refused = requireNotNull(report(port, hash, wrong).verification)
                assertEquals(Verification.MISMATCH, LocalCrossSeedComparison.verify(port, hash, refused))
            }
        }
    }

    @Test fun reorderedFilesAreNotCalledSplitButTheSameStreamCutElsewhereIs() {
        val padding = io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile("Set/.pad/8192", 8_192, true)
        fun files(vararg sizes: Long) = sizes.mapIndexed { i, size ->
            io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile("Set/$i", size, false)
        }
        assertFalse(LocalCrossSeedComparison.recutCompatible(files(24_576, 32_768), files(32_768, 24_576) + padding))
        assertTrue(LocalCrossSeedComparison.recutCompatible(files(5, 7), files(7, 5), true))
        assertFalse(LocalCrossSeedComparison.recutCompatible(files(5, 0, 7), files(5, 7), true))
        for (differ in listOf(false, true)) {
            assertTrue(LocalCrossSeedComparison.recutCompatible(files(5, 7), files(12), differ))
            assertFalse(LocalCrossSeedComparison.recutCompatible(files(5, 7), files(13), differ))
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
            assertEquals(LocalCrossSeedComparison.Result.RECUT_LAYOUT, found.result)
            assertEquals(Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, requireNotNull(found.verification)))
        }
    }

    /** Definitions often list numbered parts out of order. The names, then the bytes, decide where each part belongs. */
    @Test fun partsListedOutOfOrderStillJoinAndSplit() {
        val numbers = listOf(names[2], names[0], names[1])
        val shuffled = numbers.map { listOf(it) to parts[names.indexOf(it)] }
        val place = temp.newFolder("place").canonicalFile
        val set = File(place, "Set").apply { check(mkdir()) }
        names.zip(parts).forEach { (name, part) -> File(set, name).writeBytes(part) }
        val single = temp.newFolder("single").canonicalFile
        val film = File(single, "film.mkv").apply { writeBytes(bytes) }
        val whole = listOf(listOf("film.mkv") to bytes)
        // Equal and different piece lengths, and padding: only the first can rule the listed order out beforehand.
        for ((width, padded) in listOf(16_384 to false, 32_768 to false, 32_768 to true)) engine().use { engine ->
            val label = "$width $padded"
            val port = EngineLocalDetailsPort(engine)
            val history = LocalFolderHistory(temp.newFolder())
            val joinFrom = seed(engine, v1("Set", shuffled, 16_384), place)
            val join = requireNotNull(report(port, joinFrom, v1("film.mkv", whole, width)).verification)
            assertEquals(label, names.map { "Set/$it" }, join.parts().single().map { it.path })
            assertEquals(label, Verification.MATCH, LocalCrossSeedComparison.verify(port, joinFrom, join))
            val joined = temp.newFolder().canonicalFile
            assertEquals(label, "VERIFIED", LocalCandidateCopy.run(engine, join, joined, history, { false }) {}.name)
            assertArrayEquals(bytes, File(joined, "film.mkv").readBytes())
            // The listed order stays available as the second review when nothing has ruled it out.
            join.next?.let { assertEquals(label, Verification.MISMATCH, LocalCrossSeedComparison.verify(port, joinFrom, it)) }
            assertEquals(label, width != 16_384, join.next != null)

            val splitFrom = seed(engine, v1("film.mkv", whole, 16_384), single)
            val candidate = v1("Cut", shuffled, width, padded = padded)
            val split = requireNotNull(report(port, splitFrom, candidate).verification)
            assertEquals(label, listOf(50_002L, 0L, 50_001L),
                split.parts().filter { it.isNotEmpty() }.map { it.single().offset })
            assertEquals(label, Verification.MATCH, LocalCrossSeedComparison.verify(port, splitFrom, split))
            val cut = temp.newFolder().canonicalFile
            assertEquals(label, "VERIFIED", LocalCandidateCopy.run(engine, split, cut, history, { false }) {}.name)
            names.zip(parts).forEach { (name, part) -> assertArrayEquals(label, part, File(cut, "Cut/$name").readBytes()) }
            val second = (engine.addStoppedChecked(candidate, cut) as LocalAddResult.AddedStopped).status
            assertEquals(label, 1_000_000, engine.recheckRegistration(second).status?.progressPpm)
            // One changed byte in the middle part is refused through the random-access read too.
            film.writeBytes(bytes.copyOf().apply { this[50_001]++ })
            assertEquals(label, Verification.MISMATCH, LocalCrossSeedComparison.verify(port, splitFrom, split))
            assertEquals(label, "REFUSED", LocalCandidateCopy.run(engine, split, temp.newFolder().canonicalFile, history, { false }) {}.name)
            film.writeBytes(bytes)
        }
    }

    /** A whole file that names itself stays whole wherever it is listed; only the rest is split or joined around it. */
    @Test fun aNamedFileStaysWholeWhileTheOthersAreJoined() {
        val extra = kotlin.random.Random(6102).nextBytes(70_003)
        val place = temp.newFolder("place").canonicalFile
        val set = File(place, "Set").apply { check(mkdir()) }
        val source = listOf(names[1] to parts[1], "extra.mkv" to extra, names[2] to parts[2], names[0] to parts[0])
        source.forEach { (name, part) -> File(set, name).writeBytes(part) }
        val folder = temp.newFolder("whole").canonicalFile
        val other = File(folder, "Other").apply { check(mkdir()) }
        File(other, "film.mkv").writeBytes(bytes)
        File(other, "extra.mkv").writeBytes(extra)
        val hybrid = TorrentBuilder().path(other).pieceSize(32_768).generate().entry().bencode()
        engine().use { engine ->
            val hash = seed(engine, v1("Set", source.map { (name, part) -> listOf(name) to part }, 16_384), place)
            val port = EngineLocalDetailsPort(engine)
            for (candidate in listOf(hybrid, v1("Other", listOf(listOf("film.mkv") to bytes, listOf("extra.mkv") to extra), 32_768))) {
                val ticket = requireNotNull(report(port, hash, candidate).verification)
                val at = ticket.candidateMembers.map { it.path.substringAfterLast('/') }
                assertEquals(names.map { "Set/$it" }, ticket.parts()[at.indexOf("film.mkv")].map { it.path })
                assertEquals(listOf("Set/extra.mkv"), ticket.parts()[at.indexOf("extra.mkv")].map { it.path })
                assertEquals(Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
                val copies = temp.newFolder().canonicalFile
                assertEquals("VERIFIED", LocalCandidateCopy.run(engine, ticket, copies, LocalFolderHistory(temp.newFolder()), { false }) {}.name)
                assertArrayEquals(bytes, File(copies, "Other/film.mkv").readBytes())
                assertArrayEquals(extra, File(copies, "Other/extra.mkv").readBytes())
            }
        }
    }

    /** Renamed and reordered whole files with other piece lengths have only their sizes in common. The bytes still decide. */
    @Test fun renamedAndReorderedFilesPairBySize() {
        val place = temp.newFolder("place").canonicalFile
        val set = File(place, "Set").apply { check(mkdir()) }
        names.zip(parts).forEach { (name, part) -> File(set, name).writeBytes(part) }
        engine().use { engine ->
            val hash = seed(engine, v1("Set", names.zip(parts).map { (name, part) -> listOf(name) to part }, 16_384), place)
            val port = EngineLocalDetailsPort(engine)
            fun candidate(last: ByteArray, width: Int = 32_768) =
                v1("Else", listOf(listOf("y") to parts[0], listOf("x") to last, listOf("z") to parts[1]), width)
            // With the same piece length, a first file whose hashes differ rules the pairing out before any read.
            assertEquals(listOf(0, 2, 1), requireNotNull(report(port, hash, candidate(parts[2], 16_384)).verification).candidateSourceOrdinals)
            val other = v1("Else", listOf(listOf("y") to parts[0].reversedArray(), listOf("x") to parts[2], listOf("z") to parts[1]), 16_384)
            assertNull(report(port, hash, other).verification)
            val ticket = requireNotNull(report(port, hash, candidate(parts[2])).verification)
            assertEquals(listOf(0, 2, 1), ticket.candidateSourceOrdinals)
            assertEquals(Verification.MATCH, LocalCrossSeedComparison.verify(port, hash, ticket))
            val copies = temp.newFolder().canonicalFile
            assertEquals("VERIFIED", LocalCandidateCopy.run(engine, ticket, copies, LocalFolderHistory(temp.newFolder()), { false }) {}.name)
            assertArrayEquals(parts[2], File(copies, "Else/x").readBytes())
            val wrong = requireNotNull(report(port, hash, candidate(parts[2].reversedArray())).verification)
            assertEquals(Verification.MISMATCH, LocalCrossSeedComparison.verify(port, hash, wrong))
            assertEquals("REFUSED", LocalCandidateCopy.run(engine, wrong, temp.newFolder().canonicalFile, LocalFolderHistory(temp.newFolder()), { false }) {}.name)
        }
    }

    /** Every file of a v2 or hybrid candidate must match its own root, in both directions and from any source kind. */
    @Test fun v2AndHybridDefinitionsSplitAndJoinInBothDirections() {
        val single = temp.newFolder("single").canonicalFile
        File(single, "film.mkv").writeBytes(bytes)
        val folder = temp.newFolder("parts").canonicalFile
        val set = File(folder, "Set").apply { check(mkdir()) }
        names.zip(parts).forEach { (name, part) -> File(set, name).writeBytes(part) }
        File(set, "zero").writeBytes(byteArrayOf())
        // The library lists a v1 folder in directory order, so v1 definitions state their order here.
        fun definition(file: File, kind: Int, width: Int) = if (kind == 1) {
            if (file.isFile) v1(file.name, listOf(listOf(file.name) to bytes), width)
            else v1(file.name, names.zip(parts).map { (name, part) -> listOf(name) to part } + (listOf("zero") to byteArrayOf()), width)
        } else TorrentBuilder().path(file).pieceSize(width).apply { if (kind == 2) flags(TorrentBuilder.V2_ONLY) }
            .generate().entry().bencode()
        fun identity(meta: ByteArray) = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewLocalFile(meta).identity
        fun add(engine: LocalTorrentEngine, meta: ByteArray, place: File) =
            ((if (identity(meta).v2 == null) engine.addStoppedChecked(meta, place)
                else engine.addStoppedChecked(meta, place, identity(meta))) as LocalAddResult.AddedStopped).status
        val pairs = listOf(1 to 2, 1 to 3, 2 to 1, 2 to 2, 3 to 2, 3 to 3, 3 to 1)
        for ((from, to) in pairs) for (joining in listOf(true, false)) {
            val label = "$from to $to, joining $joining"
            val sourceFile = if (joining) set else File(single, "film.mkv")
            val candidate = definition(if (joining) File(single, "film.mkv") else set, to, 32_768)
            engine().use { engine ->
                val row = add(engine, definition(sourceFile, from, 16_384), sourceFile.parentFile)
                assertEquals(label, 1_000_000, engine.recheckRegistration(row).status?.progressPpm)
                val port = EngineLocalDetailsPort(engine)
                val found = report(port, row.infoHash, candidate)
                assertEquals(label, LocalCrossSeedComparison.Result.RECUT_LAYOUT, found.result)
                val ticket = requireNotNull(found.verification)
                assertEquals(label, Verification.MATCH, LocalCrossSeedComparison.verify(port, row.infoHash, ticket))
                val copies = temp.newFolder().canonicalFile
                assertEquals(label, "VERIFIED", LocalCandidateCopy.run(engine, ticket, copies, LocalFolderHistory(temp.newFolder()), { false }) {}.name)
                if (joining) assertArrayEquals(bytes, File(copies, "film.mkv").readBytes())
                else names.zip(parts).forEach { (name, part) -> assertArrayEquals(part, File(copies, "Set/$name").readBytes()) }
                val second = add(engine, candidate, copies)
                assertEquals(label, 1_000_000, engine.recheckRegistration(second).status?.progressPpm)
                // One changed byte in the source is never a match.
                val changed = if (joining) File(set, names[1]) else sourceFile
                val saved = changed.readBytes()
                changed.writeBytes(saved.copyOf().apply { this[lastIndex]++ })
                val after = LocalCrossSeedComparison.verify(port, row.infoHash, ticket)
                changed.writeBytes(saved)
                assertEquals(label, Verification.MISMATCH, after)
            }
        }
    }

    @Test fun theLargestPictureIsStillReadTwiceWithItsChecksum() {
        val root = java.nio.file.Files.createTempDirectory("pictures").toFile().canonicalFile
        try {
            val data = ByteArray(PicturePreview.MAX_BYTES).also { java.util.Random(7).nextBytes(it) }
            val file = java.io.File(root, "scan.png").apply { writeBytes(data) }
            val read = LocalPinnedPayloadRead.read(root, file, file.length(), PicturePreview.MAX_BYTES, { false })
            org.junit.Assert.assertTrue(data.contentEquals(read.captured))
            org.junit.Assert.assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }, read.sha256)
            org.junit.Assert.assertTrue(runCatching { LocalPinnedPayloadRead.read(root, file, file.length(), PicturePreview.MAX_BYTES + 1, { false }) }.isFailure)
        } finally { root.deleteRecursively() }
    }
}
