package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkedProgressBarTest {
    private fun fills(value: Float, count: Int = 7) = List(count) { progressSlotFill(value, it, count) }

    @Test fun zeroHasNoFillAndCompleteFillsEverySlot() {
        assertEquals(List(7) { 0f }, fills(0f))
        assertEquals(List(7) { 1f }, fills(1f))
    }

    @Test fun partialProgressFillsWholeSlotsThenOneProportionalSlot() {
        val half = fills(.5f, 5)
        assertEquals(listOf(1f, 1f), half.take(2))
        assertEquals(.5f, half[2], .001f)
        assertEquals(listOf(0f, 0f), half.drop(3))
        for (percent in 1..99) assertEquals(percent / 100f, fills(percent / 100f).sum() / 7, .001f)
    }

    @Test fun nearlyCompleteNeverReadsAsComplete() {
        for (value in listOf(.99f, .999f, .999999f)) assertTrue(fills(value).last() < 1f)
    }

    @Test fun theSameValueAlwaysDrawsTheSameSlotsEvenAfterADecrease() {
        val first = fills(.31f)
        fills(.9f)
        assertEquals(first, fills(.31f))
    }

    @Test fun invalidOrOutOfRangeProgressDoesNotProduceFalseCompletion() {
        assertEquals(0f, safeProgressFraction(Float.NaN), 0f)
        assertEquals(0f, safeProgressFraction(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, safeProgressFraction(-2f), 0f)
        assertEquals(1f, safeProgressFraction(2f), 0f)
        assertEquals(List(7) { 0f }, fills(Float.NaN))
    }

    @Test fun narrowBarsKeepFewerSubstantialSlots() {
        assertEquals(7, progressSlotCount(300f))
        assertEquals(5, progressSlotCount(120f))
        assertEquals(4, progressSlotCount(60f))
    }
}
