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

    private val sizes = listOf(Triple(90f, 40f, 7f), Triple(1000f, 60f, 10.5f), Triple(1100f, 84f, 14.7f))

    private fun List<MouldedShapes.Corner>.points() = map { listOf(it.x, it.y, it.before, it.after) }

    @Test fun everyTransferKeepsItsOwnOutlineAtEverySizeAndProgress() {
        for ((width, height, inset) in sizes) {
            val outlines = (0 until 200).map { ProgressBarShape(it * 7_919, width, height, inset).enclosure.points() }
            assertEquals(outlines, (0 until 200).map { ProgressBarShape(it * 7_919, width, height, inset).enclosure.points() })
            assertEquals("each transfer has its own", 200, outlines.toSet().size)
            // Subtle, and never outside the bar's own bounds.
            for ((topLeft, topRight, bottomRight, bottomLeft) in outlines) {
                val most = height * .0901f
                assertTrue(topLeft[0] in 0f..most && bottomLeft[0] in 0f..most)
                assertTrue(topRight[0] in width - most..width && bottomRight[0] in width - most..width)
                assertTrue((topLeft + topRight).filterIndexed { at, _ -> at % 4 == 1 }.all { it in 0f..most })
                assertTrue((bottomRight + bottomLeft).filterIndexed { at, _ -> at % 4 == 1 }.all { it in height - most..height })
            }
        }
    }

    @Test fun theEndsOfTheBarFitTheFirstChunkAndTheOneThatCompletesIt() {
        for ((width, height, inset) in sizes) for (seed in 0 until 100) {
            val bar = ProgressBarShape(seed * 104_729, width, height, inset)
            val slot = bar.slot.points()
            // Complete without a history: one chunk that fits both ends.
            assertEquals(listOf(slot), bar.chunks(1f, emptyList(), 4f).map { it.points() })
            val complete = bar.chunks(1f, listOf(200_000, 700_000), 4f).map { it.points() }
            assertEquals(listOf(slot[0], slot[3]), listOf(complete.first()[0], complete.first()[3]))
            assertEquals(listOf(slot[1], slot[2]), listOf(complete.last()[1], complete.last()[2]))
            // Nearly complete still leaves a gap all the way down the right end.
            val nearly = bar.chunks(.9999f, listOf(200_000), 4f).last()
            assertTrue(nearly[1].x < bar.slot[1].x - 3.9f && nearly[2].x < bar.slot[2].x - 3.9f)
        }
    }

    @Test fun aChunkEndsAtItsRealPlaceAndKeepsItsCharacterAsItGrows() {
        val (width, height, inset) = sizes[1]
        for (seed in 0 until 100) {
            val bar = ProgressBarShape(seed * 104_729, width, height, inset)
            val start = (bar.slot[0].x + bar.slot[3].x) / 2
            val length = (bar.slot[1].x + bar.slot[2].x) / 2 - start
            for (value in listOf(.001f, .02f, .31f, .5f, .77f, .9f)) {
                val last = bar.chunks(value, emptyList(), 4f).single()
                assertEquals(value, ((last[1].x + last[2].x) / 2 - start) / length, .0005f)
                assertTrue("corners in order", last[0].x < last[1].x + 8f && last[3].x < last[2].x + 8f)
            }
            val growing = bar.chunks(.5f, listOf(300_000), 4f)
            val grown = bar.chunks(.6f, listOf(300_000), 4f)
            assertEquals("a closed chunk does not move", growing[0].points(), grown[0].points())
            assertEquals("nor does the left side of a growing one", growing[1][0].x, grown[1][0].x, 0f)
            // The same lean and curves on the growing side, further along.
            assertEquals(growing[1][1].x - growing[1][2].x, grown[1][1].x - grown[1][2].x, .01f)
            assertEquals(growing[1].map { it.before }, grown[1].map { it.before })
            // Closing it changes only the seam's half gap.
            val closed = bar.chunks(.7f, listOf(300_000, 600_000), 4f)
            assertEquals(grown[1][1].x - 2f, closed[1][1].x, .01f)
        }
    }

    @Test fun oneTransferHasOneOutlineOnEachClient() {
        val local = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL
        val here = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(local, "a".repeat(40))
        assertEquals(TransferProgressChunks.shape(here),
            TransferProgressChunks.shape(io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(local, "a".repeat(40))))
        assertTrue(TransferProgressChunks.shape(here) != TransferProgressChunks.shape(
            io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(local, "b".repeat(40))))
        assertEquals(0, TransferProgressChunks.shape(null))
    }
}
