package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class LocalArchiveByteSnapshotTest {
    private fun row(index: Int, length: Long, done: Long = 0L) =
        LocalTransferFile(index, "file-$index", length, done, true, 4)
    private val a = row(0, 2)
    private val b = row(1, 5)
    private val c = row(2, 3)
    private val selected = listOf(b.copy(doneBytes = 5L))
    private val data = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9)
    private val layout = listOf(LocalArchivePiecePlan.Span(a, 0), LocalArchivePiecePlan.Span(b, 2),
        LocalArchivePiecePlan.Span(c, 7))
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-1").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun plan() = requireNotNull(LocalArchivePiecePlan.build(selected, layout, 10, 4, 3) {
        hash(data.copyOfRange(it * 4, minOf(it * 4 + 4, data.size)))
    })
    private fun source(file: LocalTransferFile, input: ByteArray): MediaByteSource =
        object : MediaByteSource {
            val start = layout.single { it.file.index == file.index }.offset.toInt()
            override val size = file.sizeBytes
            override fun read(offset: Long, length: Int) =
                input.copyOfRange(start + offset.toInt(), start + offset.toInt() + length)
        }

    @Test fun reversedSelectedMembersProveSharedPiecesOnceInNativeOrder() {
        val members = listOf(c.copy(doneBytes = c.sizeBytes), b.copy(doneBytes = b.sizeBytes),
            a.copy(doneBytes = a.sizeBytes))
        val calls = mutableListOf<Int>()
        val result = requireNotNull(LocalArchivePiecePlan.build(members, layout, 10, 4, 3) {
            calls += it
            "a".repeat(40)
        })
        assertEquals(members, result.selected)
        assertEquals(listOf(0, 1, 2), calls)
        assertEquals(calls, result.pieces.map { it.index })
    }

    @Test fun capturesOnlySelectedBytesButVerifiesEntireSharedBoundaryPieces() {
        val p = plan()
        assertEquals(listOf(0, 1), p.pieces.map { it.index })
        val result = requireNotNull(LocalArchiveByteSnapshot.capture(p, { source(it, data) }, { false }))
        assertEquals(5L, result.sizeBytes)
        assertArrayEquals(data.copyOfRange(2, 7), result.sources().single().read(0, 5))
        result.sources().single().read(0, 5).fill(99)
        assertArrayEquals(data.copyOfRange(2, 7), result.sources().single().read(0, 5))
        val corrupt = data.clone().apply { this[7] = 99 }
        assertNull(LocalArchiveByteSnapshot.capture(p, { source(it, corrupt) }, { false }))
        assertNull(LocalArchiveByteSnapshot.capture(p, { source(it, data) }, { true }))
    }

    @Test fun refusesMissingHashSkippedBoundaryOrNoncontiguousLayout() {
        val good = "0".repeat(40)
        assertNull(LocalArchivePiecePlan.build(selected, layout, 10, 4, 3) {
            if (it == 1) null else good
        })
        assertNull(LocalArchivePiecePlan.build(selected,
            listOf(layout[0].copy(file = a.copy(wanted = false)), layout[1], layout[2]),
            10, 4, 3) { good })
        assertNull(LocalArchivePiecePlan.build(selected,
            listOf(layout[0], layout[1].copy(offset = 3), layout[2]), 10, 4, 3) { good })
    }

    @Test fun diskBudgetVerifiesLargerSetsInBoundedChunksAndStopsOnCancellation() {
        val pieceBytes = 1024 * 1024
        val pieceCount = 9
        val size = pieceBytes.toLong() * pieceCount
        val file = row(0, size, size)
        val layout = listOf(LocalArchivePiecePlan.Span(file, 0))
        val onePiece = ByteArray(pieceBytes) { 5 }
        val expected = hash(onePiece)
        assertNull(LocalArchivePiecePlan.build(listOf(file), layout, size, pieceBytes, pieceCount) { expected })
        val plan = requireNotNull(LocalArchivePiecePlan.build(listOf(file), layout, size, pieceBytes,
            pieceCount, LocalArchivePiecePlan.CaptureBudget.DISK) { expected })
        var maximumRead = 0
        var observed = 0L
        val read = object : MediaByteSource {
            override val size = file.sizeBytes
            override fun read(offset: Long, length: Int): ByteArray {
                maximumRead = maxOf(maximumRead, length)
                return ByteArray(length) { 5 }
            }
        }
        assertNull(LocalArchiveByteSnapshot.capture(plan, { read }, { false }))
        assertTrue(LocalArchiveByteSnapshot.capturePieces(plan, { read }, { false }) { exact, offset, bytes ->
            assertEquals(file, exact)
            assertEquals(observed, offset)
            observed += bytes.size
        })
        assertEquals(size, observed)
        assertEquals(LocalArchiveByteSnapshot.READ_CHUNK_BYTES, maximumRead)
        observed = 0
        assertFalse(LocalArchiveByteSnapshot.capturePieces(plan, { read }, { observed > 0 }) { _, _, bytes ->
            observed += bytes.size
        })
        assertEquals(LocalArchiveByteSnapshot.READ_CHUNK_BYTES.toLong(), observed)
    }

    @Test fun layerMismatchAndInterruptionDiscardTheEntireStagedMember() {
        io.github.gamesbyian.chunks.engine.DesktopLibtorrent.ensureLoaded()
        val folder = java.nio.file.Files.createTempDirectory("archive-pieces").toFile()
        try {
            val bytes = kotlin.random.Random(842).nextBytes(524_327)
            val file = java.io.File(folder, "one.rar").apply { writeBytes(bytes) }
            for (pure in listOf(true, false)) {
                val torrent = org.libtorrent4j.TorrentBuilder().path(file).pieceSize(524_288)
                    .apply { if (pure) flags(org.libtorrent4j.TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
                val definition = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent)
                val member = LocalTransferFile(0, file.name, file.length(), file.length(), true)
                val plan = requireNotNull(LocalArchivePiecePlan.fromDefinition(listOf(member), listOf(member),
                    definition, LocalArchivePiecePlan.CaptureBudget.MEMORY) { true })
                var corrupt = false
                val source = object : MediaByteSource {
                    override val size = file.length()
                    override fun read(offset: Long, length: Int): ByteArray {
                        assertTrue(length <= LocalArchiveByteSnapshot.READ_CHUNK_BYTES)
                        val read = bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
                        if (corrupt && offset == 0L && read.isNotEmpty()) read[0]++
                        return read
                    }
                }
                val clean = requireNotNull(LocalArchiveByteSnapshot.capture(plan, { source }) { false })
                assertArrayEquals(bytes, clean.sources().single().read(0, bytes.size))
                var writes = 0
                assertFalse(LocalArchiveByteSnapshot.capturePieces(plan, { source }, { writes > 0 }) { _, _, _ -> writes++ })
                assertEquals(1, writes)
                corrupt = true
                assertNull(LocalArchiveByteSnapshot.capture(plan, { source }) { false })
            }
        } finally { assertTrue(folder.deleteRecursively()) }
    }
}
