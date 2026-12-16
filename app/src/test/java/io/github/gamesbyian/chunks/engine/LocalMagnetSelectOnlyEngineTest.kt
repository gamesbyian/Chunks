package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetSocketAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O222 (NATIVE-ENGINE-CAPABILITIES): BEP 53 `so=` magnets select exactly the listed files. The pinned
 * libtorrent leaves every file after the highest listed index wanted; the engine corrects that when
 * metadata arrives, before any Start, and a real swarm then delivers only the selected files.
 */
class LocalMagnetSelectOnlyEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    // While a magnet fetches metadata it is upload-only, so the seed may close the now-redundant
    // connection; with libtorrent's default 60 s reconnect delay the Start after metadata could
    // then wait past the deadline on a slow runner. Same-host tests set it low, as elsewhere.
    private fun engine() = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1
    )).also { it.start(); engines += it }

    private fun waitFor(timeoutMs: Long = 30_000, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for $what\n" + safeDiagnostic(what))
            Thread.sleep(50)
        }
    }

    /**
     * One bounded CHUNKS_SAFE_DIAG line (tools/ci_failure_digest.py) with each engine's native state, so a
     * CI timeout says which wait failed and where the transfer stood. No paths, addresses or contents.
     */
    private fun safeDiagnostic(what: String): String {
        val engines = engines.joinToString(" ") { engine ->
            "[" + engine.list().joinToString(" ") { s ->
                "${s.state} stopped=${s.stopped} meta=${s.metadataKnown} wanted=${s.wantedBytes} done=${s.doneBytes} " +
                    "peers=${s.peers} err=${s.error != null} files=" +
                    (engine.files(s.infoHash)?.joinToString(",") { "${it.index}:${it.wanted}:${it.doneBytes}" } ?: "none")
            } + "]"
        }
        return ("CHUNKS_SAFE_DIAG wait=$what $engines").replace(Regex("[^A-Za-z0-9 _=.,:/\\[\\]-]"), "_").take(300)
    }

    private fun flushSelected(engine: LocalTorrentEngine, hash: String) {
        waitFor(what = "the selected files to verify") {
            engine.files(hash)?.filter { it.wanted }?.let { it.size == 2 && it.all { f -> f.doneBytes == f.sizeBytes } } == true
        }
        val status = requireNotNull(engine.status(hash))
        assertTrue("the verified selected files flush before readback", engine.flushVerifiedFilesForRead(
            hash, status.nativeReviewToken, status.savePath, requireNotNull(engine.files(hash)).filter { it.wanted }, 30_000L))
    }

    /**
     * The delivered file's bytes at its declared path. If it is not there, fail with one CHUNKS_SAFE_DIAG
     * line naming the engine-reported layout and what the destination holds (relative names only).
     */
    private fun readDelivered(engine: LocalTorrentEngine, hash: String, destination: File, name: String): ByteArray {
        val file = File(destination, "Set/$name")
        if (file.isFile) return file.readBytes()
        val reported = engine.files(hash)?.joinToString(",") { "${it.index}:${it.path}:${it.wanted}:${it.doneBytes}" }
        val held = destination.walkTopDown().filter { it != destination }
            .joinToString(",") { it.relativeTo(destination).path + (if (it.isFile) ":${it.length()}" else "/") }
        val savedAt = if (engine.status(hash)?.savePath == destination.absolutePath) "destination" else "elsewhere"
        fail("Delivered Set/$name is missing\n" + ("CHUNKS_SAFE_DIAG missing=Set/$name save=$savedAt engine=[$reported] disk=[$held]")
            .replace(Regex("[^A-Za-z0-9 _=.,:/\\[\\]-]"), "_").take(300))
        throw IllegalStateException()
    }

    private val names = listOf("a.bin", "b.bin", "c.bin")
    private lateinit var source: File

    /** A running seed of three 40,000-byte files; returns (seeder, infohash). */
    private fun seeded(privateTorrent: Boolean = false): Pair<LocalTorrentEngine, String> {
        source = File(temp.newFolder("seed"), "Set").apply { mkdirs() }
        for ((index, name) in names.withIndex())
            File(source, name).writeBytes(ByteArray(40_000).also { Random(index.toLong()).nextBytes(it) })
        val torrent = TorrentBuilder().path(source).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).setPrivate(privateTorrent)
            .generate().entry().bencode()
        val seeder = engine()
        val hash = (seeder.addStopped(torrent, source.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(hash).outcome)
        waitFor(what = "the seed") { seeder.status(hash)?.state == LocalTransferState.SEEDING }
        return seeder to hash
    }

    private fun wantedAfterMetadata(selection: String?): List<Boolean> {
        val (seeder, hash) = seeded()
        val leecher = engine()
        val magnet = "magnet:?xt=urn:btih:$hash" + (selection?.let { "&so=$it" } ?: "")
        assertTrue(leecher.addMagnet(magnet, temp.newFolder("dest"),
            peers = listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))) is LocalAddResult.FetchingMetadata)
        waitFor(what = "metadata") { leecher.status(hash)?.metadataKnown == true }
        waitFor(what = "the native priorities") { leecher.files(hash)?.size == 3 }
        Thread.sleep(500)
        return requireNotNull(leecher.files(hash)).map { it.wanted }
    }

    @Test fun parsesBep53IndicesAndRangesAndRefusesMalformedOnes() {
        val h = "magnet:?xt=urn:btih:" + "a".repeat(40)
        assertEquals(java.util.BitSet().apply { set(0); set(2); set(4, 7) }, LocalMagnetSelection.parse("$h&so=0,2,4-6"))
        assertEquals(java.util.BitSet().apply { set(1); set(3) }, LocalMagnetSelection.parse("$h&so=1%2C3"))
        assertEquals(java.util.BitSet(), LocalMagnetSelection.parse(h))
        assertEquals(100001, requireNotNull(LocalMagnetSelection.parse("$h&so=899999-999999,999999")).cardinality())
        assertNull(LocalMagnetSelection.parse("$h&so="))
        assertNull(LocalMagnetSelection.parse("$h&so=3-1"))
        assertNull(LocalMagnetSelection.parse("$h&so=x"))
        assertNull(LocalMagnetSelection.parse("$h&so=0-200000"))
        assertNull("two selections are ambiguous", LocalMagnetSelection.parse("$h&so=1&so=2"))
    }

    @Test fun missingAndPaddingNumbersStaySeparateAndBounded() {
        val selected = java.util.BitSet().apply {
            set(0, 5)
            for (index in 10..100 step 2) set(index)
        }
        val message = LocalMagnetSelection.mismatch(selected, booleanArrayOf(true, false, false, true))
        assertTrue(message.contains("Padding indices · 1-2."))
        assertTrue(message.contains("Missing indices · 4, 10, 12, 14, 16, 18, 20, 22, and more."))
        assertFalse(message.contains("100"))
    }

    @Test fun onlyTheListedFileIsWantedNotEveryFileAfterIt() {
        assertEquals(listOf(false, true, false), wantedAfterMetadata("1"))
    }

    @Test fun withoutASelectionEveryFileStaysWanted() {
        assertEquals(listOf(true, true, true), wantedAfterMetadata(null))
    }

    /** libtorrent alone would leave nothing wanted here; no existing file named means no selection. */
    @Test fun aSelectionNamingNoExistingFileLeavesEveryFileWanted() {
        assertEquals(listOf(true, true, true), wantedAfterMetadata("7"))
    }

    @Test fun unmatchedIndicesNeverReleaseAutomaticPayloadStart() {
        val (seeder, hash) = seeded()
        for (selection in listOf("7", "1,7")) {
            val leecher = engine()
            val folder = temp.newFolder("held-$selection")
            assertTrue(leecher.addMagnet("magnet:?xt=urn:btih:$hash&so=$selection", folder,
                peers = listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())),
                autoStartAfterMetadata = true) is LocalAddResult.FetchingMetadata)
            waitFor(what = "a stopped selection with missing indices") {
                leecher.status(hash)?.let { it.metadataKnown && it.stopped && it.deferredStartNotice != null } == true
            }
            val expected = if (selection == "7") listOf(true, true, true) else listOf(false, true, false)
            waitFor(what = "editable priorities after selection hold") {
                leecher.files(hash)?.map { it.wanted } == expected
            }
            val row = requireNotNull(leecher.status(hash))
            val notice = requireNotNull(row.deferredStartNotice)
            assertTrue(notice.contains("Details"))
            assertTrue(notice.contains("Missing indices · 7."))
            assertTrue(notice.contains(if (selection == "7") "could download all files" else "Matched 1 of 2"))
            assertTrue(row.stopped)
            assertEquals(0L, row.payloadDownloadedBytes)
            assertTrue(folder.walkTopDown().none { it.isFile && it.length() > 0 })
        }
    }

    @Test fun manualDownloadOccupiesTheLastSlotWhenMagnetMetadataArrives() {
        val (seeder, hash) = seeded()
        val leecher = engine()
        val input = temp.newFile("other.bin").apply { writeBytes(ByteArray(65536)) }
        val torrent = TorrentBuilder().path(input).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val manual = (leecher.addStopped(torrent, temp.newFolder("manual")) as LocalAddResult.AddedStopped).status
        leecher.restoreQueueLimits(mapOf(LocalSlot.DOWNLOADS to 1))
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(manual.infoHash).outcome)
        waitFor(what = "manual download") {
            leecher.status(manual.infoHash)?.let { it.state == LocalTransferState.DOWNLOADING && !it.stopped } == true
        }
        assertTrue(leecher.addMagnet("magnet:?xt=urn:btih:$hash", temp.newFolder("waiting"),
            peers = listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())),
            autoStartAfterMetadata = true) is LocalAddResult.FetchingMetadata)
        waitFor(what = "held magnet beside a manual download") {
            leecher.status(hash)?.let { it.metadataKnown && it.stopped && it.deferredStartNotice != null } == true
        }
        val held = requireNotNull(leecher.status(hash))
        assertTrue(requireNotNull(held.deferredStartNotice).contains("Downloads 1/1"))
        assertEquals(0L, held.payloadDownloadedBytes)
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.pause(manual.infoHash).outcome)
        assertTrue(requireNotNull(leecher.status(hash)).stopped)
    }

    @Test fun fullDownloadQueueStopsAfterMetadataAndKeepsSelectionUntilManualStart() {
        val (seeder, hash) = seeded()
        val leecher = engine()
        val folder = temp.newFolder("held")
        leecher.restoreQueueLimits(mapOf(LocalSlot.DOWNLOADS to 0))
        assertTrue(leecher.addMagnet("magnet:?xt=urn:btih:$hash&so=1", folder,
            peers = listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())),
            autoStartAfterMetadata = true) is LocalAddResult.FetchingMetadata)
        waitFor(what = "metadata with no automatic download slots") {
            leecher.status(hash)?.let { it.metadataKnown && it.stopped && it.deferredStartNotice != null } == true
        }
        val row = requireNotNull(leecher.status(hash))
        assertTrue(requireNotNull(row.deferredStartNotice).contains("Downloads 0/0"))
        assertEquals(0L, row.payloadDownloadedBytes)
        assertNull(row.error)
        assertEquals(listOf(false, true, false), requireNotNull(leecher.files(hash)).map { it.wanted })
        leecher.restoreQueueLimits(mapOf(LocalSlot.DOWNLOADS to 1))
        assertTrue(requireNotNull(leecher.status(hash)).stopped)
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
        assertNull(requireNotNull(leecher.status(hash)).deferredStartNotice)
        waitFor(what = "the selected file after manual Start") {
            leecher.files(hash)?.get(1)?.doneBytes == 40000L
        }
    }

    @Test fun privateSelectionCannotBeExported() {
        val (source, hash) = seeded(privateTorrent = true)
        val job = engine()
        val torrent = requireNotNull(source.exportTorrentFile(hash))
        val row = (job.addStoppedChecked(torrent, temp.newFolder("private")) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, job.recheckRegistration(row).outcome)
        val files = requireNotNull(job.files(hash))
        assertEquals(LocalFileBatchOutcome.VERIFIED, job.setFilesWantedBatch(hash, listOf(files.last()), false))
        val exact = requireNotNull(job.readVerifiedInfohashes(hash))
        assertEquals(null, io.github.gamesbyian.chunks.LocalWantedMagnet.read(job, exact))
    }

    @Test fun aStartedSelectOnlyMagnetDeliversExactlyTheSelectedFiles() {
        val (seeder, hash) = seeded()
        val leecher = engine()
        val destination = temp.newFolder("dest")
        val publisher = engine()
        val torrent = requireNotNull(seeder.exportTorrentFile(hash))
        val row = (publisher.addStoppedChecked(torrent, temp.newFolder("publisher")) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, publisher.recheckRegistration(row).outcome)
        val exact = requireNotNull(publisher.readVerifiedInfohashes(hash))
        assertEquals(null, io.github.gamesbyian.chunks.LocalWantedMagnet.read(publisher, exact))
        val middle = requireNotNull(publisher.files(hash))[1]
        assertEquals(LocalFileBatchOutcome.VERIFIED, publisher.setFilesWantedBatch(hash, listOf(middle), false))
        val selection = requireNotNull(io.github.gamesbyian.chunks.LocalWantedMagnet.read(publisher, exact))
        val matrix = requireNotNull(selection.qrModules())
        val edge = matrix.width * 6
        val pixels = IntArray(edge * edge) { if (matrix[it % edge / 6, it / edge / 6]) 0xff000000.toInt() else -1 }
        val decoded = io.github.gamesbyian.chunks.QrAddDecoder.read(pixels, edge, edge, localDraft = true)
        val link = (decoded as io.github.gamesbyian.chunks.QrAddSource.Link).value
        assertEquals(selection.link, link)
        assertEquals("magnet:?xt=urn:btih:$hash&so=0,2", link)
        assertEquals(null, io.github.gamesbyian.chunks.LocalWantedMagnet.read(publisher, exact.copy(nativeRegistration = "old")))
        assertEquals(LocalFileBatchOutcome.VERIFIED,
            publisher.setFilesWantedBatch(hash, listOf(requireNotNull(publisher.files(hash))[1]), true))
        assertEquals(null, io.github.gamesbyian.chunks.LocalWantedMagnet.read(publisher, exact))
        assertTrue(leecher.addMagnet(link, destination,
            peers = listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())),
            autoStartAfterMetadata = true) is LocalAddResult.FetchingMetadata)
        waitFor(60_000, "the selected files") {
            leecher.status(hash)?.let { it.metadataKnown && it.wantedBytes > 0 && it.doneBytes == it.wantedBytes } == true
        }
        val files = requireNotNull(leecher.files(hash)).sortedBy { it.index }
        assertEquals(listOf(true, false, true), files.map { it.wanted })
        // (wantedBytes is piece-granular: pieces shared with the skipped file count, so it is not the file sum.)
        // so= names torrent file indices; the builder's file order follows the directory listing, which
        // differs between file systems, so the expected names come from the torrent's own index order.
        val (selected, skippedName) = files.filter { it.wanted }.map { it.path.substringAfter("Set/") } to
            files.single { !it.wanted }.path.substringAfter("Set/")
        // As the app's own reads do, flush libtorrent's file writes for exactly the verified selected
        // files before reading them back; native writes are not guaranteed visible on disk before that.
        flushSelected(leecher, hash)
        for (name in selected)
            assertArrayEquals(File(source, name).readBytes(), readDelivered(leecher, hash, destination, name))
        val skipped = File(destination, "Set/$skippedName")
        assertFalse("the unselected file is not delivered",
            skipped.isFile && skipped.readBytes().contentEquals(File(source, skippedName).readBytes()))
    }

}
