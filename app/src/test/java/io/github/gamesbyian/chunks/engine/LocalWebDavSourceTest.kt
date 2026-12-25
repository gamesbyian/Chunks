package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.DeliveryFileFinder
import io.github.gamesbyian.chunks.LocalWebDavDelivery
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.LocalPinnedPayloadRead
import io.github.gamesbyian.chunks.storage.sha256
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import java.io.IOException
import java.io.File
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Use the actual verified resume database required for pure v2 registration. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalWebDavSourceTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = state)).also { it.start(); engines += it }

    @Test fun localLabelsDoNotGrantPathOrUrlSyntax() {
        for (name in listOf("a/b", "../other", "a\\b", "a%2fb", ".hidden", "x\u202Ey", "a?b", "a#b", "a:1", "x\ny"))
            assertFalse(name, LocalWebDavDelivery.localName(name))
        for (name in listOf("", " a", "a ", "[a].", "..", "-a", "\u65e5".repeat(86))) assertFalse(name, LocalWebDavDelivery.localName(name))
        for (name in listOf("Movie (2026) [1080p].mkv", "[Group] Don't Stop & More!.flac", "Caf\u00e9 \u65e5\u672c, Vol. 1.txt", "x".repeat(200) + ".mkv"))
            assertTrue(name, LocalWebDavDelivery.localName(name))
    }

    @Test fun v1MemberProofCoversEveryPieceAFileTouches() {
        val device = engine()
        fun review(label: String, sizes: List<Int>): List<LocalWebDavDelivery.Source> {
            val save = temp.newFolder(label)
            val root = File(save, label).apply { mkdir() }
            val entries = sizes.mapIndexed { n, size ->
                val file = File(root, "part$n.bin").apply {
                    writeBytes(ByteArray(size).also { Random(n + 80L).nextBytes(it) })
                }
                TorrentMetainfoBuilder.Entry(listOf(file.name), size.toLong()) { file.inputStream() }
            }
            val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(label, entries, pieceLength = 16384)).torrent
            val added = (device.addStoppedChecked(torrent, save) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, device.recheckRegistration(added).outcome)
            val row = requireNotNull(device.exactStatus(added.infoHash))
            assertNull(LocalWebDavDelivery.reviewSource(device, row))
            assertTrue(LocalWebDavDelivery.reviewSources(device, row.copy(identityUnresolved = true)).isEmpty())
            return LocalWebDavDelivery.reviewSources(device, row)
        }
        val aligned = review("aligned", listOf(16384, 16384, 41))
        assertEquals(listOf("part0.bin", "part1.bin", "part2.bin"), aligned.map { it.name })
        fun capture(bytes: ByteArray) = LocalPinnedPayloadRead.Result(sha256(bytes), bytes)
        for (source in aligned) assertTrue(LocalWebDavDelivery.verifyCapture(source,
            capture(source.file.source.readBytes())) { true })
        assertFalse(LocalWebDavDelivery.verifyCapture(aligned[1], capture(aligned.first().file.source.readBytes())) { true })
        assertFalse(LocalWebDavDelivery.verifyCapture(aligned[1], capture(aligned[1].file.source.readBytes())) { false })
        // Files that share pieces, including one piece with several files in it.
        for ((label, sizes) in listOf("partial" to listOf(16384, 11, 20000), "shared" to listOf(16383, 16385), "tiny" to listOf(5, 7, 9, 40000, 3))) {
            val members = review(label, sizes)
            assertEquals(sizes.indices.map { "part$it.bin" }, members.map { it.name })
            for (source in members) {
                val bytes = source.file.source.readBytes()
                assertTrue("$label ${source.name}", LocalWebDavDelivery.verifyCapture(source, capture(bytes)) { true })
                val changed = bytes.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
                assertFalse("$label ${source.name}", LocalWebDavDelivery.verifyCapture(source, capture(changed)) { true })
                assertEquals(sha256(bytes), LocalWebDavDelivery.localDigest(source) { true })
            }
        }
        val shared = review("neighbour", listOf(16383, 16385))
        val neighbour = shared[1].file.source
        neighbour.writeBytes(neighbour.readBytes().apply { this[0] = (this[0].toInt() xor 1).toByte() })
        assertFalse("A shared piece is proven only with the neighbour's own bytes", LocalWebDavDelivery.verifyCapture(
            shared[0], capture(shared[0].file.source.readBytes())) { true })
    }

    @Test fun v1FilesInFoldersAreOfferedUnlessTheyShareAPieceWithASkippedFile() {
        val device = engine()
        val save = temp.newFolder("season")
        val root = File(save, "Show (2026)")
        // 0-1 share a piece, 2 is alone after 1 ends on a boundary, 3-4 share, 5 is empty.
        val rows = listOf("Season 1/e01.mkv" to 20000, "Season 1/Extras/note.txt" to 12768, "Season 2/e01.mkv" to 16384,
            "Season 2/e02.mkv" to 17000, "Season 2/sample.mkv" to 300, "empty.txt" to 0)
        val entries = rows.mapIndexed { n, (path, size) ->
            val file = File(root, path).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(size).also { Random(n + 9L).nextBytes(it) }) }
            TorrentMetainfoBuilder.Entry(path.split('/'), size.toLong()) { file.inputStream() }
        }
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show (2026)", entries, pieceLength = 16384)).torrent
        val added = (device.addStoppedChecked(torrent, save) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, device.recheckRegistration(added).outcome)
        val row = requireNotNull(device.exactStatus(added.infoHash))
        val sources = LocalWebDavDelivery.reviewSources(device, row)
        assertEquals(rows.filter { it.second > 0 }.map { "Show (2026)/" + it.first }.toSet(), sources.map { it.memberPath }.toSet())
        assertEquals("Two files with one name keep separate receipts", 2,
            sources.filter { it.name == "e01.mkv" }.distinctBy { it.scope }.size)
        for (source in sources) assertEquals(sha256(source.file.source.readBytes()), LocalWebDavDelivery.localDigest(source) { true })
        assertEquals(listOf("Show (2026)/Season 1/Extras/note.txt"), DeliveryFileFinder.matching(sources, "NOTE season").map { it.memberPath })
        assertEquals(sources, DeliveryFileFinder.matching(sources, "  "))

        val preview = TorrentMetainfoReader.preview(torrent)
        val inventory = sources.first().inventory
        val skipped = inventory.filterNot { it.outputPath == "Season 2/sample.mkv" }
        val layout = requireNotNull(LocalWebDavDelivery.V1Layout.of(preview, root, skipped))
        assertEquals(setOf("Season 1/e01.mkv", "Season 1/Extras/note.txt", "Season 2/e01.mkv"),
            skipped.filter { layout.window(it) != null }.map { it.outputPath }.toSet())
        assertNull("A file of another size is another file", LocalWebDavDelivery.V1Layout.of(preview, root,
            inventory.map { if (it.outputPath == "Season 2/e01.mkv") it.copy(sizeBytes = 16383) else it }))
        assertNull(LocalWebDavDelivery.V1Layout.of(preview.copy(name = "Other"), root, inventory))
    }

    @Test fun v1PaddingCompletesAPieceAsZeros() {
        val device = engine()
        val save = temp.newFolder("padded")
        val root = File(save, "padded").apply { mkdir() }
        val first = File(root, "a.bin").apply { writeBytes(ByteArray(20000).also { Random(3L).nextBytes(it) }) }
        val second = File(root, "b.bin").apply { writeBytes(ByteArray(9000).also { Random(4L).nextBytes(it) }) }
        val stream = first.readBytes() + ByteArray(12768) + second.readBytes()
        val pieces = (stream.indices step 16384).fold(ByteArray(0)) { all, at ->
            all + java.security.MessageDigest.getInstance("SHA-1").digest(stream.copyOfRange(at, minOf(at + 16384, stream.size))) }
        fun text(value: String) = "${value.length}:$value"
        val head = "d4:infod5:filesl" + "d6:lengthi20000e4:pathl5:a.binee" +
            "d4:attr1:p6:lengthi12768e4:pathl4:.pad5:12768ee" + "d6:lengthi9000e4:pathl5:b.binee" + "e" +
            text("name") + text("padded") + text("piece length") + "i16384e" + "6:pieces${pieces.size}:"
        val torrent = head.toByteArray() + pieces + "ee".toByteArray()
        val added = (device.addStoppedChecked(torrent, save) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, device.recheckRegistration(added).outcome)
        val sources = LocalWebDavDelivery.reviewSources(device, requireNotNull(device.exactStatus(added.infoHash)))
        assertEquals(listOf("a.bin", "b.bin"), sources.map { it.name })
        for (source in sources) assertEquals(sha256(source.file.source.readBytes()), LocalWebDavDelivery.localDigest(source) { true })
    }

    @Test fun completedFolderMembersHaveIndependentProofAndReceiptScopes() {
        val engine = engine(temp.newFolder("state"))
        for (pure in listOf(true, false)) {
            val dir = temp.newFolder("source-$pure")
            val folder = File(dir, "album").apply { mkdir() }
            val first = File(folder, "first.bin").apply {
                writeBytes(ByteArray(65537).also { Random(if (pure) 42L else 43L).nextBytes(it) })
            }
            val second = File(folder, "Épisode 02.bin").apply {
                writeBytes(ByteArray(65537).also { Random(50L).nextBytes(it) })
            }
            val torrent = TorrentBuilder().path(folder).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = TorrentMetainfoReader.inspectV2(torrent).identity
            val added = (engine.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
            val row = requireNotNull(engine.exactStatus(id))
            assertNull(LocalWebDavDelivery.reviewSource(engine, row))
            val options = LocalWebDavDelivery.reviewSources(engine, row)
            assertEquals(setOf("album/first.bin", "album/Épisode 02.bin"), options.map { it.memberPath }.toSet())
            assertEquals(2, options.map { it.scope }.distinct().size)
            val selected = options.single { it.name == first.name }
            assertEquals(sha256((id.encode() + "\u0000album/first.bin").encodeToByteArray()), selected.scope)
            val other = options.single { it.name == second.name }
            val token = "b".repeat(32)
            assertTrue(selected.canIncludeName)
            assertEquals("first-$token.bin", selected.destinationName(token, true))
            assertEquals("copy-$token.bin", selected.destinationName(token, false))
            assertFalse(other.canIncludeName)
            assertEquals("copy-$token.bin", other.destinationName(token, true))
            fun capture(bytes: ByteArray) = LocalPinnedPayloadRead.Result(sha256(bytes), bytes)
            assertTrue(LocalWebDavDelivery.verifyCapture(other, capture(second.readBytes())) { true })
            assertTrue(LocalWebDavDelivery.verifyCapture(selected, capture(first.readBytes())) { true })
            assertThrows(IOException::class.java) {
                LocalWebDavDelivery.verifyCapture(selected, capture(second.readBytes())) { true }
            }
            assertTrue(LocalWebDavDelivery.reviewSources(engine, row.copy(nativeReviewToken = "expired")).isEmpty())
            assertTrue(LocalWebDavDelivery.reviewSources(engine, row.copy(savePath = folder.absolutePath)).isEmpty())
            onlyAWholeDeliveryToOnePlaceIsReported(selected, other)
        }
    }

    /** O118: a saved task may only advance once every file has a confirmed receipt at the same place. */
    private fun onlyAWholeDeliveryToOnePlaceIsReported(first: LocalWebDavDelivery.Source, second: LocalWebDavDelivery.Source) {
        val seen = ArrayList<Pair<TransferActionKind, TransferActionResult>>()
        val previous = TransferActionLog.sink
        TransferActionLog.sink = object : TransferActionLog.Sink {
            private val kinds = ArrayList<TransferActionKind>()
            override fun requested(environment: String, identity: String, kind: TransferActionKind,
                                   origin: TransferActionOrigin): Long = kinds.apply { add(kind) }.size.toLong()
            override fun settled(id: Long, result: TransferActionResult) { seen += kinds[id.toInt() - 1] to result }
        }
        try {
            val journal = LocalWebDavReceiptJournal(temp.newFolder().toPath().resolve("receipts"))
            var next = 0
            fun receipt(source: LocalWebDavDelivery.Source, place: String, confirmed: Boolean) {
                val id = "%032x".format(++next)
                requireNotNull(journal.tryBegin(id, LocalWebDavReceiptJournal.Intent(source.scope, place,
                    source.destinationName(id, false), source.size, "d".repeat(64)))).use {
                    it.append("{\"etag\":\"\\\"tag\\\"\"}")
                    if (confirmed) it.append(LocalWebDavReceiptJournal.CONFIRMED)
                }
                LocalWebDavDelivery.recordDelivered(journal, source, place)
            }
            val here = "a".repeat(64)
            val elsewhere = "b".repeat(64)
            receipt(first, here, true)
            receipt(second, elsewhere, true)
            assertTrue("Files split over two places are not one delivery", seen.isEmpty())
            receipt(second, here, false)
            assertTrue("An unread file is not delivered", seen.isEmpty())
            assertTrue(journal.confirm(requireNotNull(journal.findPending(second.scope, here))))
            LocalWebDavDelivery.recordDelivered(journal, second, here)
            assertEquals(listOf(TransferActionKind.DELIVER to TransferActionResult.VERIFIED), seen)
        } finally { TransferActionLog.sink = previous }
    }

    @Test fun verifiesSingleFileAgainstTheExactNativeOwnerAndBothHybridHashes() {
        val engine = engine(temp.newFolder("state"))
        for (pure in listOf(true, false)) {
            val dir = temp.newFolder("source-$pure")
            val file = File(dir, "fixture.bin").apply {
                writeBytes(ByteArray(65537).also { Random(if (pure) 55L else 56L).nextBytes(it) })
            }
            val torrent = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = TorrentMetainfoReader.inspectV2(torrent).identity
            val added = (engine.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
            val row = requireNotNull(engine.exactStatus(id))
            val source = requireNotNull(LocalWebDavDelivery.reviewSource(engine, row))
            val bytes = file.readBytes()
            fun capture(content: ByteArray) = LocalPinnedPayloadRead.Result(sha256(content), content)
            assertTrue(LocalWebDavDelivery.verifyCapture(source, capture(bytes)) { true })
            assertFalse(LocalWebDavDelivery.verifyCapture(source, capture(bytes)) { false })
            val other = bytes.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
            assertThrows(IOException::class.java) {
                LocalWebDavDelivery.verifyCapture(source, capture(other)) { true }
            }
            val hash = requireNotNull(id.v2)
            val collision = id.copy(v2 = hash.dropLast(1) + if (hash.last() == '0') '1' else '0')
            assertNull(LocalWebDavDelivery.reviewSource(engine, row.copy(verifiedV2Identity = collision)))
            assertNull(LocalWebDavDelivery.reviewSource(engine, row.copy(nativeReviewToken = "old")))
            assertNull(LocalWebDavDelivery.reviewSource(engine, row.copy(savePath = dir.parentFile.absolutePath)))
            assertEquals(sha256((id.encode() + "\u0000fixture.bin").encodeToByteArray()), source.scope)
            assertArrayEquals(bytes, file.readBytes())
        }
    }
}
