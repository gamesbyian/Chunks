package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo

class TorrentMetainfoBuilderTest {
    @get:Rule val temp = TemporaryFolder()

    private fun season(): File {
        val root = File(temp.newFolder("src"), "Public Season").apply { mkdirs() }
        val random = Random(2026)
        // Sizes that straddle piece boundaries, including an empty file.
        mapOf("E01.mkv" to 70_001, "E02.mkv" to 16_384, "Extras/notes.txt" to 0, "Extras/cover.jpg" to 5_000)
            .forEach { (path, size) ->
                File(root, path).apply { parentFile.mkdirs() }.writeBytes(ByteArray(size).also(random::nextBytes))
            }
        return root
    }

    private fun entry(root: File, path: List<String>) =
        File(root, path.joinToString("/")).let { file -> Entry(path, file.length()) { file.inputStream() } }

    @Test fun infoHashMatchesLibtorrentsOwnBuilderAndTheRealEngineVerifiesThePayload() {
        DesktopLibtorrent.ensureLoaded()
        val root = season()
        val reference = TorrentInfo.bdecode(TorrentBuilder().path(root).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode())
        // Same files in libtorrent's own order, so only our encoding can differ.
        val storage = reference.files()
        val paths = (0 until storage.numFiles()).filter { storage.fileSize(it) >= 0 }
            .map { storage.filePath(it).replace('\\', '/').split('/').drop(1) }
            .filter { File(root, it.joinToString("/")).isFile }
        val result = TorrentMetainfoBuilder.build(Request("Public Season", paths.map { entry(root, it) }, pieceLength = 16 * 1024))
        assertEquals(reference.infoHash().toHex(), result.infoHashV1)

        val preview = TorrentMetainfoReader.preview(result.torrent)
        assertEquals(result.infoHashV1, preview.infoHashV1)
        assertEquals(paths.size, preview.fileCount)
        assertEquals(91_385L, preview.sizeBytes)
        assertEquals(0, preview.trackerCount)

        // The real engine finds every piece of the existing payload valid.
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start() }
        try {
            val added = engine.addStopped(result.torrent, requireNotNull(root.parentFile)) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.status.infoHash).outcome)
            val deadline = System.currentTimeMillis() + 30_000
            while (engine.status(added.status.infoHash)?.progressPpm != 1_000_000) {
                assertTrue("engine did not verify the payload", System.currentTimeMillis() < deadline)
                Thread.sleep(100)
            }
        } finally { engine.close() }
    }

    /**
     * O176 hybrid creation: unsorted input with files shorter than, equal to and longer than a
     * piece (one with a partial last block), nested folders and an empty file. Accepted by the
     * app's independent BEP 52 reader (file tree, piece layers, Merkle roots, padding, v1/v2
     * agreement) and by libtorrent with the same two digests; the real engine then verifies
     * every piece of the existing payload, and a separate peer downloads it byte-exact.
     */
    @Test fun hybridMetainfoIsAcceptedByTheIndependentReaderAndLibtorrentAndSeedsExactBytes() {
        DesktopLibtorrent.ensureLoaded()
        val root = File(temp.newFolder("hybrid-src"), "Hybrid Set").apply { mkdirs() }
        val random = Random(52)
        val sizes = linkedMapOf("b/late.bin" to 100_000, "a.bin" to 32_768, "B/upper.bin" to 3, "b/empty.txt" to 0,
            "z.bin" to 70_001, "a/inner/deep.bin" to 16_385)
        sizes.forEach { (path, size) ->
            File(root, path).apply { parentFile.mkdirs() }.writeBytes(ByteArray(size).also(random::nextBytes))
        }
        val request = Request("Hybrid Set", sizes.keys.map { entry(root, it.split('/')) }, pieceLength = 32 * 1024,
            hybrid = true, trackerTiers = listOf(listOf("udp://tracker.example:6969/announce")))
        val result = TorrentMetainfoBuilder.build(request)
        val v2 = requireNotNull(result.infoHashV2)
        assertEquals(64, v2.length)

        val reviewed = TorrentMetainfoReader.reviewForAdd(result.torrent)
        assertEquals(result.infoHashV1, reviewed.infoHashV1)
        assertEquals(v2, reviewed.v2InfoHash)
        assertEquals(sizes.size, reviewed.files.count { !it.padding })
        assertEquals("v1 file order follows the bytewise-sorted v2 file tree",
            listOf("B/upper.bin", "a/inner/deep.bin", "a.bin", "b/empty.txt", "b/late.bin", "z.bin"),
            reviewed.files.filterNot { it.padding }.map { it.path.removePrefix("Hybrid Set/") })
        val native = TorrentInfo.bdecode(result.torrent)
        assertEquals(result.infoHashV1, native.infoHashes().v1.toHex())
        assertEquals(v2, native.infoHashes().swig().getV2().to_hex())
        assertTrue(result.magnet!!.contains("&xt=urn:btmh:1220$v2"))
        // Deterministic: the same files and choices give the same definition.
        assertArrayEquals(result.torrent, TorrentMetainfoBuilder.build(request).torrent)

        val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true)).also { it.start() }
        val leecher = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true)).also { it.start() }
        try {
            val seed = (seeder.addStopped(result.torrent, requireNotNull(root.parentFile)) as LocalAddResult.AddedStopped)
                .status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed).outcome)
            waitFor("the engine verified every piece") { seeder.status(seed)?.progressPpm == 1_000_000 }
            val target = temp.newFolder("hybrid-peer")
            val hash = (leecher.addStopped(result.torrent, target,
                listOf(java.net.InetSocketAddress("127.0.0.1", seeder.listenPort()))) as LocalAddResult.AddedStopped)
                .status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
            waitFor("the peer downloaded everything") { leecher.status(hash)?.progressPpm == 1_000_000 }
            assertTrue(leecher.flushCompletedForLibraryRead(hash, timeoutMs = 20_000L))
            for (path in sizes.keys) assertArrayEquals(path, File(root, path).readBytes(),
                File(target, "Hybrid Set/$path").readBytes())
            assertFalse("virtual padding is never written", File(target, "Hybrid Set/.pad").exists())
        } finally { leecher.close(); seeder.close() }
    }

    @Test fun singleFileHybridHasOneTreeEntryAndBothDigests() {
        DesktopLibtorrent.ensureLoaded()
        for (size in listOf(1, 16_384, 16_385, 65_536, 200_000)) {
            val bytes = ByteArray(size) { (it * 31).toByte() }
            val result = TorrentMetainfoBuilder.build(Request("clip.mp4",
                listOf(Entry(listOf("clip.mp4"), size.toLong()) { ByteArrayInputStream(bytes) }),
                pieceLength = 16 * 1024, hybrid = true))
            val reviewed = TorrentMetainfoReader.reviewForAdd(result.torrent)
            assertEquals("size $size", result.infoHashV2, reviewed.v2InfoHash)
            assertEquals(0L, result.paddingBytes)
            val native = TorrentInfo.bdecode(result.torrent)
            assertEquals("size $size", result.infoHashV2, native.infoHashes().swig().getV2().to_hex())
            assertEquals(result.infoHashV1, native.infoHashes().v1.toHex())
        }
        val v1 = TorrentMetainfoBuilder.build(Request("x", listOf(Entry(listOf("x"), 3) { ByteArrayInputStream(byteArrayOf(1, 2, 3)) })))
        assertNull("v1 creation is unchanged", v1.infoHashV2)
        assertFalse(TorrentMetainfoReader.declaresV2(v1.torrent))
    }

    /**
     * Independent root oracle. The native check of a hybrid relies on its v1 piece hashes (a
     * deliberately wrong v2 root for a sub-piece file still reached 100% locally), so seeding
     * alone does not prove the v2 roots. libtorrent's own hybrid builder over the same files and
     * piece size must give every file exactly the same pieces root.
     */
    @Test fun everyV2RootMatchesLibtorrentsOwnHybridBuilder() {
        DesktopLibtorrent.ensureLoaded()
        val root = File(temp.newFolder("oracle"), "Oracle").apply { mkdirs() }
        val random = Random(1220)
        val sizes = listOf(1, 3, 16_383, 16_384, 16_385, 32_768, 40_000, 65_536, 100_001, 0)
        sizes.forEachIndexed { i, size -> File(root, "f$i.bin").writeBytes(ByteArray(size).also(random::nextBytes)) }
        for (piece in listOf(16 * 1024, 64 * 1024)) {
            val ours = TorrentInfo.bdecode(TorrentMetainfoBuilder.build(Request("Oracle",
                sizes.indices.map { entry(root, listOf("f$it.bin")) }, pieceLength = piece, hybrid = true)).torrent)
            val reference = TorrentInfo.bdecode(TorrentBuilder().path(root).pieceSize(piece).generate().entry().bencode())
            fun roots(info: TorrentInfo): Map<String, String> {
                val files = info.files()
                return (0 until files.numFiles()).filter { !files.padFileAt(it) && files.fileSize(it) > 0 }
                    .associate { files.filePath(it).replace('\\', '/') to files.swig().root(it).to_hex() }
            }
            val expected = roots(reference)
            assertEquals("piece $piece", sizes.count { it > 0 }, expected.size)
            assertEquals("piece $piece", expected, roots(ours))
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 60_000
        while (!condition()) {
            assertTrue(what, System.currentTimeMillis() < deadline)
            Thread.sleep(100)
        }
    }

    @Test fun alignedMetainfoDeclaresUniquePaddingAndRealFileOffsets() {
        DesktopLibtorrent.ensureLoaded()
        val sizes = listOf(7, 0, 7, 11, 0)
        val entries = sizes.mapIndexed { index, size ->
            Entry(listOf("sample-$index"), size.toLong()) { ByteArrayInputStream(ByteArray(size) { index.toByte() }) }
        }
        val set = TorrentMetainfoBuilder.build(Request("Aligned", entries, alignFiles = true))
        val storage = TorrentInfo.bdecode(set.torrent).files()
        val payload = (0 until storage.numFiles()).filterNot(storage::padFileAt)
        val padding = (0 until storage.numFiles()).filter(storage::padFileAt)
        assertEquals(sizes.map(Int::toLong), payload.map(storage::fileSize))
        assertEquals(listOf(0L, 16384L, 32768L), payload.filter { storage.fileSize(it) > 0 }.map(storage::fileOffset))
        assertEquals(listOf(16377L, 16377L), padding.map(storage::fileSize))
        assertEquals(2, padding.map(storage::filePath).toSet().size)
        assertEquals(3, set.pieceCount)
        assertEquals(25L, set.totalBytes)
        assertEquals(32754L, set.paddingBytes)
        assertEquals(32779L, TorrentMetainfoReader.preview(set.torrent).sizeBytes)
        assertTrue(set.magnet!!.endsWith("&xl=32779"))
        assertEquals(set.infoHashV1, TorrentMetainfoReader.preview(set.torrent).infoHashV1)
    }

    @Test fun alignmentRefusesAReservedPathAndDoesNotChangeSingleFileCreation() {
        val bytes = byteArrayOf(1, 2, 3)
        val file = Entry(listOf("data"), 3L) { ByteArrayInputStream(bytes) }
        val plain = TorrentMetainfoBuilder.build(Request("data", listOf(file)))
        assertArrayEquals(plain.torrent, TorrentMetainfoBuilder.build(Request("data", listOf(file), alignFiles = true)).torrent)
        val reserved = Entry(listOf(".Pad", "existing"), 3L) { ByteArrayInputStream(bytes) }
        try {
            TorrentMetainfoBuilder.build(Request("data", listOf(file, reserved), alignFiles = true))
            fail("Case-insensitive padding path collision must be refused")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains(".pad"))
        }
    }

    @Test fun singleFileTrackersPrivacyAndMagnet() {
        val bytes = ByteArray(40_000) { it.toByte() }
        fun request(private: Boolean) = Request("clip one.mp4",
            listOf(Entry(listOf("clip one.mp4"), bytes.size.toLong()) { ByteArrayInputStream(bytes) }),
            trackerTiers = listOf(listOf("udp://tracker.example:6969/announce"), listOf("https://t2.example/announce")),
            private = private, pieceLength = 32 * 1024)
        val open = TorrentMetainfoBuilder.build(request(private = false))
        assertEquals(1, TorrentMetainfoReader.preview(open.torrent).fileCount)
        assertEquals(2, TorrentMetainfoReader.preview(open.torrent).trackerCount)
        assertEquals(2, open.pieceCount)
        assertTrue(open.magnet!!.startsWith("magnet:?xt=urn:btih:${open.infoHashV1}&dn=clip%20one.mp4&xl=40000&tr="))
        assertEquals(2, TorrentMetainfoReader.magnetTrackerCount(open.magnet!!))
        val closed = TorrentMetainfoBuilder.build(request(private = true))
        assertNull("private trackers are not shared through magnets", closed.magnet)
        assertNotEquals("the private flag changes identity", open.infoHashV1, closed.infoHashV1)
        assertTrue(String(closed.torrent, Charsets.ISO_8859_1).contains("7:privatei1e"))
        // Same input, same bytes: no clock or randomness unless asked for.
        assertArrayEquals(open.torrent, TorrentMetainfoBuilder.build(request(private = false)).torrent)
    }

    @Test fun aFileThatChangesWhileHashingFailsInsteadOfProducingWrongMetadata() {
        val shorter = Entry(listOf("a.bin"), 50_000) { ByteArrayInputStream(ByteArray(49_999)) }
        val longer = Entry(listOf("a.bin"), 50_000) { ByteArrayInputStream(ByteArray(50_001)) }
        for (e in listOf(shorter, longer)) try {
            TorrentMetainfoBuilder.build(Request("a.bin", listOf(e)))
            fail("size change must fail")
        } catch (expected: IllegalStateException) { assertTrue(expected.message!!.contains("may have changed")) }
    }

    @Test fun cancellationStopsHashingAndProgressIsReported() {
        val bytes = ByteArray(200_000)
        val seen = ArrayList<Long>()
        try {
            TorrentMetainfoBuilder.build(Request("big.bin",
                listOf(Entry(listOf("big.bin"), bytes.size.toLong()) { ByteArrayInputStream(bytes) }), pieceLength = 16 * 1024),
                onProgress = { seen += it }, isCancelled = { seen.size >= 3 })
            fail("expected cancellation")
        } catch (_: TorrentMetainfoBuilder.Cancelled) { }
        assertEquals(listOf(16_384L, 32_768L, 49_152L), seen)
    }

    @Test fun refusesUnsafeNamesConflictsCredentialsAndBadPieceSizes() {
        fun one(path: List<String>) = Entry(path, 1) { ByteArrayInputStream(byteArrayOf(1)) }
        val bad = listOf(
            Request("..", listOf(one(listOf("x")))),
            Request("ok", listOf(one(listOf("a", "..", "b")))),
            Request("ok", listOf(one(listOf("a\\b")))),
            Request("ok", listOf(one(listOf("a")), one(listOf("a")))),
            Request("ok", listOf(one(listOf("a")), one(listOf("a", "b")))),
            Request("ok", listOf(Entry(listOf("e"), 0) { ByteArrayInputStream(ByteArray(0)) })),
            Request("ok", listOf(one(listOf("a"))), trackerTiers = listOf(listOf("https://user:pw@t.example/announce"))),
            Request("ok", listOf(one(listOf("a"))), trackerTiers = listOf(listOf("ftp://t.example/announce"))),
            Request("ok", listOf(one(listOf("a"))), pieceLength = 20_000),
            Request("ok", emptyList())
        )
        for (request in bad) try {
            TorrentMetainfoBuilder.build(request)
            fail("should refuse ${request.name} ${request.entries.map { it.path }}")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun automaticPieceSizeKeepsPieceCountsModest() {
        assertEquals(16 * 1024, TorrentMetainfoBuilder.autoPieceLength(1_000_000))
        assertEquals(1024 * 1024, TorrentMetainfoBuilder.autoPieceLength(2_000_000_000))
        assertEquals(16 * 1024 * 1024, TorrentMetainfoBuilder.autoPieceLength(1L shl 40))
    }

    @Test fun excludedFolderMembersAreNeverOpenedOrAdvertised() {
        val catalog = listOf(
            Entry(listOf("A.mp3"), 12) { ByteArrayInputStream(ByteArray(12)) },
            Entry(listOf("secret.txt"), 31) { error("Excluded content opened") },
            Entry(listOf("Disc", "B.mp3"), 10) { ByteArrayInputStream(ByteArray(10)) })
        val picked = CreateTorrentSource("Album", catalog)
        val subset = picked.withFile(1, false)
        assertEquals(22L, subset.totalBytes)
        assertEquals(listOf(catalog[0], catalog[2]), subset.entries)
        assertEquals(catalog, subset.withFile(1, true).entries)
        assertThrows(IllegalArgumentException::class.java) { subset.only(2).withFile(2, false) }
        val request = Request(subset.name, subset.entries)
        for (result in listOf(TorrentMetainfoBuilder.build(request),
            TorrentMetainfoBuilder.build(request.copy(hybrid = true)),
            TorrentMetainfoBuilder.buildForShare(request, true))) {
            assertFalse(result.torrent.decodeToString().contains("secret.txt"))
            val preview = TorrentMetainfoReader.reviewLocalFile(result.torrent)
            assertEquals(listOf("Album/A.mp3", "Album/Disc/B.mp3"), preview.files.filterNot { it.padding }.map { it.path })
            assertEquals(22L, result.totalBytes)
        }
    }

    @Test fun largeSelectionKeepsEarlierReviewsAndTheProviderOrder() {
        val catalog = List(TorrentMetainfoBuilder.MAX_FILES) { index ->
            Entry(listOf("$index.bin"), index.toLong() + 1) { error("Selection must not open a document") }
        }
        val full = CreateTorrentSource("Archive", catalog)
        val last = catalog.lastIndex
        val single = full.only(last)
        val two = single.withFile(5, true)
        assertEquals(catalog.size, full.selectedCount)
        assertEquals(catalog.sumOf { it.sizeBytes }, full.totalBytes)
        assertEquals(1, single.selectedCount)
        assertEquals(catalog.last().sizeBytes, single.totalBytes)
        assertEquals(2, two.selectedCount)
        assertEquals(catalog[5].sizeBytes + catalog.last().sizeBytes, two.totalBytes)
        assertEquals(listOf(catalog[5]), two.includedEntries(1))
        assertEquals(listOf(catalog[5], catalog.last()), two.entries)
        assertFalse(single.included(5))
        assertTrue(full.included(5))
    }
}
