package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.media.inspection.FileMediaByteSource
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F09.02 with real libtorrent: a rate-limited seeder on 127.0.0.2 and a Local leecher. A preview read far into an
 * undownloaded file returns the exact source bytes long before the file could finish, every served piece is
 * SHA-1 checked by the reader, and closing the preview resets its deadlines and leaves every piece priority as it
 * was. A skipped file and a stopped transfer are refused rather than started.
 */
class LocalPreviewEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(address: String) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "$address:0",
        allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true, minReconnectSeconds = 1))
        .also { it.start(); engines += it }

    private fun wait(timeoutMs: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out")
    }

    @Test fun aTorrentWithThirtyTwoMebibytePiecesCanBePreviewed() {
        val data = ByteArray(40 * 1024 * 1024 + 5).also { Random(21).nextBytes(it) }
        val src = temp.newFolder("large")
        File(src, "film.bin").writeBytes(data)
        val torrent = TorrentBuilder().path(File(src, "film.bin")).pieceSize(32 * 1024 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val seeder = engine("127.0.0.2")
        val hash = (seeder.addStopped(torrent, src) as LocalAddResult.AddedStopped).status.infoHash
        seeder.resume(hash)
        wait(30_000) { seeder.status(hash)?.state == LocalTransferState.SEEDING }
        val place = temp.newFolder("large-dl")
        val device = engine("127.0.0.1")
        device.addStopped(torrent, place, listOf(InetSocketAddress("127.0.0.2", seeder.listenPort())))
        device.resume(hash)
        wait(20_000) { requireNotNull(device.previewSource(hash, 0)).pieceLength == 32 * 1024 * 1024 }
        LocalPreviewReader(EngineLocalPreviewPort(device, hash, 0), { FileMediaByteSource(File(place, it.path)) }).use { reader ->
            for (offset in listOf(33 * 1024 * 1024 + 9, 3 * 1024 * 1024 - 7)) {
                val read = reader.read(offset.toLong(), 500_000, waitMs = 60_000)
                assertTrue("$read", read is LocalPreviewReader.Read.Bytes)
                assertArrayEquals(data.copyOfRange(offset, offset + 500_000), (read as LocalPreviewReader.Read.Bytes).bytes)
            }
        }
    }

    @Test fun aSeekReadFetchesOnlyThePiecesUnderItAndRestoresPriorities() {
        val src = File(temp.newFolder("src"), "payload").apply { mkdirs() }
        val small = ByteArray(300 * 1024 + 7).also { Random(11).nextBytes(it) }
        val big = ByteArray(24 * 1024 * 1024 + 13).also { Random(12).nextBytes(it) }
        File(src, "a.bin").writeBytes(small)
        File(src, "b.bin").writeBytes(big)
        // Canonical files: name order and pad files, so b.bin's last piece is the torrent's last on every filesystem
        // (directory listing order differs; a piece shared with skipped a.bin is refused, see LocalPreviewReaderTest).
        val torrent = TorrentBuilder().path(src).pieceSize(64 * 1024)
            .flags(TorrentBuilder.V1_ONLY.or_(TorrentBuilder.CANONICAL_FILES)).generate().entry().bencode()
        val seeder = engine("127.0.0.2")
        seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 384 * 1024))
        val seedHash = (seeder.addStopped(torrent, src.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        seeder.resume(seedHash)
        wait(30_000) { seeder.status(seedHash)?.state == LocalTransferState.SEEDING }

        val device = engine("127.0.0.1")
        val place = temp.newFolder("dl")
        val hash = (device.addStopped(torrent, place, listOf(InetSocketAddress("127.0.0.2", seeder.listenPort())))
            as LocalAddResult.AddedStopped).status.infoHash
        val files = requireNotNull(device.files(hash))
        val bigFile = files.single { it.path.endsWith("b.bin") }
        val smallFile = files.single { it.path.endsWith("a.bin") }
        assertEquals(LocalCommandOutcome.VERIFIED, device.setFileWanted(hash, device.reviewFile(hash, smallFile.index), false))
        device.resume(hash)
        wait(20_000) { device.status(hash)?.state == LocalTransferState.DOWNLOADING }
        assertNull("a skipped file is never previewed", device.previewSource(hash, smallFile.index))
        val prioritiesBefore = requireNotNull(device.piecePriorityValues(hash))

        val open = { f: LocalTransferFile -> FileMediaByteSource(File(place, f.path)) }
        val reader = LocalPreviewReader(EngineLocalPreviewPort(device, hash, bigFile.index), open)
        val offset = 20L * 1024 * 1024 + 4321
        val started = System.currentTimeMillis()
        val read = reader.read(offset, 200 * 1024, waitMs = 60_000)
        val elapsed = System.currentTimeMillis() - started
        val done = device.status(hash)!!.doneBytes
        assertTrue("$read", read is LocalPreviewReader.Read.Bytes)
        assertArrayEquals("exact source bytes at the seek position",
            big.copyOfRange(offset.toInt(), offset.toInt() + 200 * 1024), (read as LocalPreviewReader.Read.Bytes).bytes)
        assertTrue("the read did not wait for the whole file: done=$done of ${big.size} in ${elapsed}ms", done < big.size / 2)
        assertTrue("the preview hurried pieces", device.previewDemandedPieces(hash).isNotEmpty())
        val tailStarted = System.currentTimeMillis()
        val tail = reader.read(bigFile.sizeBytes - 100, 1024, waitMs = 60_000)
        val lastPiece = requireNotNull(device.piecePriorityValues(hash)).size - 1
        assertTrue("tail read after ${System.currentTimeMillis() - tailStarted}ms: $tail; done=" +
            "${device.status(hash)!!.doneBytes} demanded=${device.previewDemandedPieces(hash).sorted().takeLast(5)} last=$lastPiece",
            tail is LocalPreviewReader.Read.Bytes)
        assertArrayEquals("the last bytes, ending at the file end",
            big.copyOfRange(big.size - 100, big.size), (tail as LocalPreviewReader.Read.Bytes).bytes)
        val demanded = device.previewDemandedPieces(hash)
        val tailPieces = requireNotNull(requireNotNull(device.previewSource(hash, bigFile.index)).pieces(bigFile.sizeBytes - 100, 100)).toSet()
        assertTrue("the tail ends at the last piece: $tailPieces", lastPiece in tailPieces)
        assertEquals("a seek moves the demand: only the tail is still hurried", tailPieces, demanded)
        val now = requireNotNull(device.piecePriorityValues(hash))
        assertEquals("the earlier read-ahead has its priorities back already",
            prioritiesBefore.filterIndexed { i, _ -> i !in tailPieces }, now.filterIndexed { i, _ -> i !in tailPieces })

        reader.close()
        assertEquals("no deadline outlives the preview", emptySet<Int>(), device.previewDemandedPieces(hash))
        assertEquals("every piece priority is as before", prioritiesBefore, device.piecePriorityValues(hash))
        assertTrue("a closed preview reads nothing", reader.read(0, 10, 0) is LocalPreviewReader.Read.Unavailable)

        val second = LocalPreviewReader(EngineLocalPreviewPort(device, hash, bigFile.index), open)
        device.pause(hash)
        wait(10_000) { device.status(hash)?.stopped == true }
        assertTrue("a stopped transfer is not started by a preview",
            second.read(1024, 10, waitMs = 1_000) is LocalPreviewReader.Read.Unavailable)
        assertEquals(true, device.status(hash)?.stopped)
        second.close()
        println("CHUNKS_LOCAL_PREVIEW: offset=$offset served=${200 * 1024} elapsed_ms=$elapsed done=$done total=${big.size} " +
            "priorities_restored=true")
    }
}
