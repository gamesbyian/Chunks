package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkedProgressBarTest {
    /** Feeds one value a second, as the live reads do. */
    private fun watch(values: List<Int>, start: List<Int> = emptyList()): List<Int> {
        var ends = start
        var looked = -2
        values.forEachIndexed { second, value ->
            val due = second - looked >= 2
            if (due) looked = second
            ends = ProgressChunks.next(ends, value, due)
            assertTrue("$ends", ProgressChunks.valid(ends) && ends.all { it <= value })
        }
        return ends
    }

    @Test fun theFirstLookIsOneChunkAndACompleteTransferIsSolid() {
        assertEquals(listOf(650_000), watch(listOf(650_000)))
        assertEquals(emptyList<Int>(), ProgressChunks.seams(listOf(650_000), 650_000))
        assertEquals(listOf(1_000_000), watch(listOf(1_000_000)))
        assertEquals(emptyList<Int>(), ProgressChunks.seams(listOf(1_000_000), 1_000_000))
        assertEquals(emptyList<Int>(), watch(listOf(0)))
    }

    @Test fun aFastDownloadMakesWideChunksOfDifferentWidths() {
        assertEquals(listOf(100_000, 300_000, 750_000, 1_000_000),
            watch(listOf(100_000, 200_000, 300_000, 500_000, 750_000, 900_000, 1_000_000)))
    }

    @Test fun aSlowDownloadGathersUntilAChunkIsLargeEnough() {
        val ends = watch((0..200).map { it * 1_000 })
        assertTrue(ends.zipWithNext().all { (a, b) -> b - a >= ProgressChunks.MINIMUM })
        assertEquals(4, ends.size)
        // What is still growing is filled, but not closed.
        assertEquals(listOf(100_000), watch(listOf(120_000), listOf(100_000)))
        assertEquals(listOf(100_000), ProgressChunks.seams(listOf(100_000), 120_000))
    }

    @Test fun aTinyLastPieceJoinsItsNeighbour() {
        assertEquals(listOf(500_000, 1_000_000), watch(listOf(1_000_000), listOf(500_000, 980_000)))
        assertEquals(listOf(500_000, 900_000, 1_000_000), watch(listOf(1_000_000), listOf(500_000, 900_000)))
    }

    @Test fun lessProgressAfterARecheckNeverLeavesAnEndBeyondIt() {
        assertEquals(listOf(200_000), watch(listOf(300_000), listOf(200_000, 600_000, 900_000)))
        assertEquals(emptyList<Int>(), watch(listOf(0), listOf(200_000, 600_000)))
        assertEquals(listOf(200_000, 500_000), watch(listOf(300_000, 350_000, 500_000), listOf(200_000, 600_000)))
    }

    @Test fun invalidOrOutOfRangeProgressDoesNotProduceFalseCompletion() {
        assertEquals(0f, safeProgressFraction(Float.NaN), 0f)
        assertEquals(0f, safeProgressFraction(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, safeProgressFraction(-2f), 0f)
        assertEquals(1f, safeProgressFraction(2f), 0f)
    }
}
