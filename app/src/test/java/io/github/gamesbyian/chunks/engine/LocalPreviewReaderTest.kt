package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F09.02 reader: only whole pieces matching the metainfo hash are served; everything else is a stated state. */
class LocalPreviewReaderTest {
    private val pieceLength = 16
    /** Files: a (20 bytes), a 4-byte pad, b (38 bytes), c (10 bytes): 72 bytes, 5 pieces; piece 3 holds b and c. */
    private val a = ByteArray(20).also { Random(1).nextBytes(it) }
    private val b = ByteArray(38).also { Random(2).nextBytes(it) }
    private val c = ByteArray(10).also { Random(3).nextBytes(it) }
    private val whole = a + ByteArray(4) + b + c

    private fun file(index: Int, path: String, size: Int, wanted: Boolean = true) =
        LocalTransferFile(index, path, size.toLong(), 0, wanted)

    private fun source(cWanted: Boolean = true, hashes: (Int) -> String? = { p ->
        LocalPreviewReader.sha1Hex(whole.copyOfRange(p * pieceLength, minOf(whole.size, (p + 1) * pieceLength))) }
    ): LocalPreviewSource {
        val spans = listOf(LocalArchivePiecePlan.Span(file(0, "a", 20), 0),
            LocalArchivePiecePlan.Span(LocalTransferFile(-2, "", 4, 4, true), 20),
            LocalArchivePiecePlan.Span(file(2, "b", 38), 24),
            LocalArchivePiecePlan.Span(file(3, "c", 10, cWanted), 62))
        assertTrue(LocalPreviewSource.valid(72, pieceLength, 5, spans))
        return LocalPreviewSource("token", spans[2].file, 72, pieceLength, 5, spans, hashes)
    }

    private class Port(var source: LocalPreviewSource?, var missing: MutableSet<Int> = mutableSetOf()) : LocalPreviewReader.Port {
        val asked = ArrayList<Pair<List<Int>, List<Int>>>()
        var released = 0
        override fun source() = source
        override fun demand(token: String, needed: List<Int>, ahead: List<Int>): Set<Int>? {
            asked += needed to ahead
            return needed.filter { it in missing }.toSet()
        }
        override fun release() { released++ }
    }

    private class Bytes(val bytes: () -> ByteArray) : MediaByteSource {
        override val size get() = bytes().size.toLong()
        override fun read(offset: Long, length: Int) = bytes().copyOfRange(offset.toInt(), minOf(bytes().size, offset.toInt() + length))
    }

    private fun opener(overrides: Map<Int, () -> ByteArray> = emptyMap()): (LocalTransferFile) -> MediaByteSource? = { f ->
        Bytes(overrides[f.index] ?: when (f.index) { 0 -> { -> a }; 2 -> { -> b }; 3 -> { -> c }; else -> error("no file") })
    }

    private var now = 0L
    private fun reader(port: Port, open: (LocalTransferFile) -> MediaByteSource? = opener()) =
        LocalPreviewReader(port, open, sleep = { now += it }, clock = { now })

    /** Pieces of 16 bytes above a holding limit of 8, checked in blocks of 5. */
    @Test fun aLargePieceIsReadThroughOnceAndEachBlockMustStayTheSame() {
        var current = b
        var opened = 0L
        val counted = { f: LocalTransferFile -> opener(mapOf(2 to { current }))(f)?.let { inner -> object : MediaByteSource {
            override val size get() = inner.size
            override fun read(offset: Long, length: Int) = inner.read(offset, length).also { opened += it.size }
        } } }
        fun large(open: (LocalTransferFile) -> MediaByteSource?, source: LocalPreviewSource? = source()) =
            LocalPreviewReader(Port(source), open, sleep = { now += it }, clock = { now }, heldPieceBytes = 8, blockBytes = 5)
        val r = large(counted)
        for (offset in 0..37) for (length in listOf(1, 7, 38)) {
            val read = r.read(offset.toLong(), length, 0)
            assertArrayEquals("$offset $length", b.copyOfRange(offset, minOf(38, offset + length)), (read as LocalPreviewReader.Read.Bytes).bytes)
        }
        val fresh = large(counted)
        opened = 0
        assertTrue(fresh.read(9, 1, 0) is LocalPreviewReader.Read.Bytes)
        assertEquals("one pass over piece 2 and one block", 21, opened)
        current = b.copyOf().also { it[20] = (it[20] + 1).toByte() }
        assertTrue("a block that changed is never shown", fresh.read(20, 1, 0) is LocalPreviewReader.Read.Unavailable)
        assertTrue("nor is its piece again", fresh.read(20, 1, 0) is LocalPreviewReader.Read.Unavailable)
        current = b
        assertTrue(fresh.read(20, 1, 0) is LocalPreviewReader.Read.Bytes)
        assertTrue(large(opener(), source(hashes = { "00" })).read(9, 1, 0) is LocalPreviewReader.Read.Unavailable)
        val shared = large(opener(), source(cWanted = false))
        assertTrue(shared.read(37, 1, 0) is LocalPreviewReader.Read.Unavailable)
        assertFalse(LocalPreviewSource.valid(1L shl 40, LocalPreviewSource.MAX_PIECE_BYTES + 1, 4096, emptyList()))
    }

    @Test fun servesExactBytesAcrossAPadFileAndBoundaryPieces() {
        val port = Port(source())
        val r = reader(port)
        for ((offset, length) in listOf(0L to 38, 3L to 9, 30L to 8, 37L to 5)) {
            val read = r.read(offset, length, 0)
            assertTrue("$offset: $read", read is LocalPreviewReader.Read.Bytes)
            val expected = b.copyOfRange(offset.toInt(), minOf(38, offset.toInt() + length))
            assertArrayEquals("$offset", expected, (read as LocalPreviewReader.Read.Bytes).bytes)
        }
        assertEquals("b's bytes 3..11 lie in pieces 1 and 2", listOf(1, 2), port.asked[1].first)
        assertEquals("b's last byte lies in piece 3 alone", listOf(3), port.asked[3].first)
    }

    @Test fun seekingNearTheEndVisitsOnlyTheLocalPieceSpans() {
        val layout = List(4096) { index ->
            LocalArchivePiecePlan.Span(file(index, "file-$index", pieceLength), index.toLong() * pieceLength)
        }
        var visits = 0
        val spans = object : AbstractList<LocalArchivePiecePlan.Span>() {
            override val size = layout.size
            override fun get(index: Int) = layout[index].also { visits++ }
        }
        val target = layout.last().file
        val source = LocalPreviewSource("token", target, layout.size.toLong() * pieceLength,
            pieceLength, layout.size, spans, { null })
        visits = 0
        assertFalse(source.sharesSkippedFile(target.index))
        assertEquals(LocalArchivePiecePlan.Slice(target, 0, pieceLength), source.slices(target.index)?.single())
        assertTrue("Each lookup should visit only a logarithmic search and the matching span: $visits", visits <= 28)
    }

    @Test fun missingPiecesAreBufferingAndNeverServed() {
        val port = Port(source(), missing = mutableSetOf(2))
        val r = reader(port)
        val read = r.read(10, 20, waitMs = 500)
        assertEquals(LocalPreviewReader.Read.Buffering(1), read)
        assertTrue("it waited, polling, before saying so", now >= 500)
        port.missing.clear()
        assertTrue(r.read(10, 20, waitMs = 500) is LocalPreviewReader.Read.Bytes)
    }

    @Test fun bytesThatDoNotMatchTheTorrentAreNeverServedButALateWriteIsRetried() {
        val corrupt = b.copyOf().also { it[20] = (it[20] + 1).toByte() }
        val bad = reader(Port(source()), opener(mapOf(2 to { corrupt })))
        val read = bad.read(16, 8, waitMs = 300)
        assertTrue("$read", read is LocalPreviewReader.Read.Unavailable)
        var calls = 0
        val late = reader(Port(source()), opener(mapOf(2 to { if (calls++ < 2) ByteArray(38) else b })))
        val ok = late.read(16, 8, waitMs = 5_000)
        assertArrayEquals(b.copyOfRange(16, 24), (ok as LocalPreviewReader.Read.Bytes).bytes)
    }

    @Test fun aBoundaryPieceSharedWithASkippedFileIsUnavailable() {
        val r = reader(Port(source(cWanted = false)))
        assertTrue("piece 2 (bytes 32..47) is b only", r.read(8, 16, 0) is LocalPreviewReader.Read.Bytes)
        assertNull("piece 3 also holds skipped c", source(cWanted = false).slices(3))
        assertTrue(r.read(37, 1, 0) is LocalPreviewReader.Read.Unavailable)
        val port = Port(source(cWanted = false))
        val waiting = reader(port)
        val before = now
        assertEquals("refused at once with the reason, not after the whole wait",
            LocalPreviewReader.Read.Unavailable(LocalPreviewReader.SHARED_WITH_SKIPPED), waiting.read(30, 8, waitMs = 60_000))
        assertEquals(before, now)
        assertTrue("and nothing is hurried for it", port.asked.isEmpty())
        assertTrue(source(cWanted = false).sharesSkippedFile(3))
        assertFalse(source(cWanted = false).sharesSkippedFile(2))
        assertFalse(source().sharesSkippedFile(3))
    }

    @Test fun aNeighborSkippedDuringProofDoesNotExposeTheBoundaryPiece() {
        val port = Port(source())
        val open = opener(mapOf(3 to {
            port.source = source(cWanted = false)
            c
        }))
        val reader = reader(port, open)
        assertTrue(reader.read(37, 1, 0) is LocalPreviewReader.Read.Unavailable)
        assertArrayEquals(b.copyOfRange(8, 24), (reader.read(8, 16, 0) as LocalPreviewReader.Read.Bytes).bytes)
    }

    @Test fun readAheadIsBoundedToThisFileAndCloseReleasesOnce() {
        val port = Port(source())
        val r = reader(port)
        r.read(0, 1, 0)
        val (needed, ahead) = port.asked.single()
        assertEquals(listOf(1), needed)
        assertTrue("read-ahead stays inside b (pieces 1..3): $ahead", ahead.all { it in 2..3 })
        r.close(); r.close()
        assertEquals(1, port.released)
        assertTrue(r.read(0, 1, 0) is LocalPreviewReader.Read.Unavailable)
        assertEquals("no demand after close", 1, port.asked.size)
    }

    @Test fun aStoppedTransferOrInvalidRangeIsUnavailable() {
        val r = reader(Port(null))
        assertTrue(r.read(0, 1, 0) is LocalPreviewReader.Read.Unavailable)
        val ok = reader(Port(source()))
        assertEquals(0, (ok.read(38, 10, 0) as LocalPreviewReader.Read.Bytes).bytes.size)
        assertTrue(ok.read(0, 0, 0) is LocalPreviewReader.Read.Unavailable)
        assertTrue(ok.read(0, LocalPreviewReader.MAX_READ_BYTES + 1, 0) is LocalPreviewReader.Read.Unavailable)
    }
}
