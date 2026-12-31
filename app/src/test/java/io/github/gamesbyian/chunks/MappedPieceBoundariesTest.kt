package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MappedPieceBoundariesTest {
    @Test fun repeatedOffsetsPreserveEmptyMembersAndSkipThemWhenReadingBytes() {
        val files = listOf("a.bin" to 16_384, "b.empty" to 0, "c.empty" to 0, "d.bin" to 28)
        val built = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            "Pack", files.map { (path, size) ->
                TorrentMetainfoBuilder.Entry(listOf(path), size.toLong()) { ByteArray(size).inputStream() }
            }, pieceLength = 16 * 1024))
        val mapped = requireNotNull(MappedPieces.v1(built.torrent, built.infoHashV1))
        assertEquals(0, mapped.firstFileWithBytesAtOrAfter(0))
        assertEquals(0, mapped.firstFileWithBytesAtOrAfter(16_383))
        assertEquals(3, mapped.firstFileWithBytesAtOrAfter(16_384))
        assertEquals(4, mapped.firstFileWithBytesAtOrAfter(mapped.total))
        assertEquals(16_384L, mapped.fileStart(1))
        assertEquals(16_384L, mapped.fileEnd(2))
        assertEquals(2L, mapped.realBytes(16_383, 16_385))
        assertEquals(0L, mapped.realBytes(16_384, 16_384))
        assertFalse(mapped.lacks(0, setOf(0)))
        assertTrue(mapped.lacks(1, setOf(0, 1, 2)))
        assertFalse(mapped.lacks(1, setOf(3)))
        val renamed = mapped.named(mapOf(3 to "Pack/other.bin"))
        assertEquals("Pack/other.bin", renamed.layout[3].path)
        assertEquals(3, renamed.firstFileWithBytesAtOrAfter(16_384))
    }
}
