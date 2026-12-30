package io.github.gamesbyian.chunks.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure layout arithmetic for the restore-time saved-piece versus on-disk length check. */
class LocalRestoredPayloadShortfallTest {
    // Three files over 10-byte pieces: [0,25) [25,25+5 pad) [30,52).
    private fun short(have: Set<Int>, lengths: Map<Int, Long?>) =
        LocalRestoredPayloadShortfall.firstShortFile(
            pieceLength = 10, claimedPieceCount = 6, fileCount = 3,
            isPad = { it == 1 }, sizeAt = { listOf(25L, 5L, 22L)[it] },
            offsetAt = { listOf(0L, 25L, 30L)[it] }, havePiece = have::contains
        ) { lengths[it] }

    @Test fun completeIntactFilesPass() =
        assertNull(short((0..5).toSet(), mapOf(0 to 25L, 2 to 22L)))

    @Test fun noClaimedPiecesNeverRequiresAFile() =
        assertNull(short(emptySet(), emptyMap()))

    @Test fun truncatedCompleteFileIsShort() =
        assertEquals(2, short((0..5).toSet(), mapOf(0 to 25L, 2 to 21L)))

    @Test fun missingFileWithClaimedPiecesIsShort() =
        assertEquals(0, short(setOf(0), mapOf(2 to 22L)))

    @Test fun partialClaimNeedsOnlyBytesUpToTheLastClaimedPiece() {
        // Piece 1 ends at byte 20 of file 0; a sparse/partial 20-byte file satisfies it.
        assertNull(short(setOf(0, 1), mapOf(0 to 20L)))
        assertEquals(0, short(setOf(0, 1), mapOf(0 to 19L)))
    }

    @Test fun pieceSpanningTwoFilesClaimsTheTailOfTheFirst() {
        // Piece 2 covers file 0 bytes [20,25) and the pad file; file 0 must be whole.
        assertEquals(0, short(setOf(2), mapOf(0 to 24L)))
        assertNull(short(setOf(2), mapOf(0 to 25L)))
    }

    @Test fun padFilesAreNeverStatted() =
        assertNull(short(setOf(2), mapOf(0 to 25L, 1 to null)))

    @Test fun lastShortPieceUsesTheFileEndNotAWholePiece() {
        // Piece 5 covers [50,52): file 2's claimed end is its full 22 bytes, not 30.
        assertNull(short(setOf(5), mapOf(2 to 22L)))
    }

    @Test fun aSharedSavedPieceIsReadOnceAndNoLayoutIsReadPastTheFirstShortFile() {
        var fileReads = 0
        var pieceReads = 0
        var diskReads = 0
        val result = LocalRestoredPayloadShortfall.firstShortFile(
            pieceLength = 32_768, claimedPieceCount = 1, fileCount = 20_000,
            isPad = { fileReads++; false }, sizeAt = { 1L }, offsetAt = Int::toLong,
            havePiece = { assertEquals(0, it); pieceReads++; true }
        ) { diskReads++; if (it == 1_023) 0L else 1L }
        assertEquals(1_023, result)
        assertEquals(1_024, fileReads)
        assertEquals(1_024, diskReads)
        assertEquals(1, pieceReads)
    }
}
