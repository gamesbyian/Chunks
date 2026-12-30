package io.github.gamesbyian.chunks.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSharedPiecesTest {
    /** A [0,250) B [250,520) C [520,600); 100-byte pieces: A 0..2, B 2..5, C 5. */
    private fun layout(pad: Boolean = false) = if (!pad)
        LocalSharedPieces.Layout(100, 6, longArrayOf(0, 250, 520), longArrayOf(250, 270, 80), booleanArrayOf(false, false, false))
    else // A, a pad to 300, B, a pad to 600, C: every file starts a piece.
        LocalSharedPieces.Layout(100, 8, longArrayOf(0, 250, 300, 570, 600), longArrayOf(250, 50, 270, 30, 80),
            booleanArrayOf(false, true, false, true, false))
    private val names = mapOf(0 to "a.bin", 1 to "b.bin", 2 to "c.bin")

    @Test fun aSkippedFileBetweenSelectedFilesSharesBothEdgePieces() {
        val notes = LocalSharedPieces.notes(layout(), wanted = { it != 1 }, have = { true })
        val b = notes.getValue(1)
        assertEquals(2, b.withSelected)
        assertEquals("Shares 2 pieces with a selected file, so that part of it is downloaded too.",
            LocalSharedPieces.describe(b, selected = false, name = names::getValue))
        assertEquals(listOf(1), notes.getValue(0).skippedNeighbours.toList())
        assertEquals("Shares a piece with skipped b.bin, so a little of it is downloaded too.",
            LocalSharedPieces.describe(notes.getValue(0), selected = true, name = names::getValue))
        assertEquals(listOf(1), notes.getValue(2).skippedNeighbours.toList())
        assertTrue(notes.values.all { it.waitingOnShared == 0 })
    }

    @Test fun aFileIsWaitingOnSharedPiecesOnlyWhenNothingElseIsMissing() {
        val onlyEdge = LocalSharedPieces.notes(layout(), wanted = { true }, have = { it != 2 })
        assertEquals(1, onlyEdge.getValue(0).waitingOnShared)
        assertEquals(1, onlyEdge.getValue(1).waitingOnShared)
        assertEquals("Waiting only on 1 piece it shares with b.bin.",
            LocalSharedPieces.describe(onlyEdge.getValue(0), selected = true, name = names::getValue))
        val more = LocalSharedPieces.notes(layout(), wanted = { true }, have = { it != 2 && it != 3 })
        assertEquals("b.bin still misses its own piece 3", 0, more.getValue(1).waitingOnShared)
        assertEquals(1, more.getValue(0).waitingOnShared)
        val skipped = LocalSharedPieces.notes(layout(), wanted = { it != 1 }, have = { it != 2 })
        assertEquals("a skipped file is never 'waiting'", 0, skipped.getValue(1).waitingOnShared)
        assertNull("all selected and complete: nothing to say",
            LocalSharedPieces.describe(LocalSharedPieces.notes(layout(), { true }, { true }).getValue(0), true, names::getValue))
    }

    @Test fun tinyFilesShareOneMembershipAndOneVerifiedBitObservation() {
        val count = 20_000
        val layout = LocalSharedPieces.Layout(count.toLong(), 1, LongArray(count) { it.toLong() },
            LongArray(count) { 1 }, BooleanArray(count))
        var bitReads = 0
        val notes = LocalSharedPieces.notes(layout, wanted = { it % 2 == 0 }, have = {
            bitReads++
            assertEquals(0, it)
            false
        })
        assertEquals(count, notes.size)
        assertEquals(1, bitReads)
        assertEquals(count - 1, notes.getValue(0).neighbours.count())
        assertEquals(listOf(1, 3, 5), notes.getValue(0).skippedNeighbours.take(3).toList())
        assertEquals(1, notes.getValue(0).waitingOnShared)
        assertEquals(0, notes.getValue(1).waitingOnShared)
        assertTrue(notes.values.all { it.withSelected == 1 })
    }

    @Test fun aFileAlignedTorrentAndEmptyFilesShareNothing() {
        assertEquals(emptyMap<Int, LocalSharedPieces.Note>(), LocalSharedPieces.notes(layout(pad = true), { it != 2 }, { false }))
        val empty = LocalSharedPieces.Layout(100, 3, longArrayOf(0, 150, 150), longArrayOf(150, 0, 150), booleanArrayOf(false, false, false))
        val notes = LocalSharedPieces.notes(empty, { true }, { true })
        assertTrue("an empty file holds no piece", 1 !in notes)
        assertEquals(listOf(2), notes.getValue(0).neighbours.toList())
        assertEquals(emptyMap<Int, LocalSharedPieces.Note>(),
            LocalSharedPieces.notes(LocalSharedPieces.Layout(0, 3, longArrayOf(0), longArrayOf(1), booleanArrayOf(false)), { true }, { true }))
    }
}
