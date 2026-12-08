package io.github.gamesbyian.chunks.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPayloadTrafficHistoryTest {
    @Test fun missingPollsBackgroundAndCounterDropsBreakTheLine() {
        val history = LocalPayloadTrafficHistory()
        fun sample(at: Long, down: Long, up: Long) = history.observe(at, LocalPayloadTraffic("generation", down, up))
        assertTrue(sample(1_000, 5_000, 40_000))
        assertFalse(sample(1_000, 50_000, 7))
        assertTrue(sample(3_000, 5_000, 45_000))
        assertTrue(sample(15_000, 7_000, 50_000))
        history.interrupt()
        assertFalse(sample(15_000, 7_000, 50_000))
        assertTrue(sample(17_000, 9_000, 70_000))
        assertTrue(sample(19_000, 800, 80_000))
        assertEquals(listOf(false, false, true, true, false), history.snapshot().map { it.gap })
        assertEquals(listOf(false, false, false, false, true), history.snapshot().map { it.reset })
        assertEquals(2_000L, history.typicalIntervalMillis())
        assertEquals(800L, history.snapshot().last().downloaded)
    }

    @Test fun keepsBoundedExactCountersAndRestartsAfterClockRollback() {
        val history = LocalPayloadTrafficHistory()
        val max = LocalPayloadTraffic("generation", Long.MAX_VALUE, 0)
        repeat(200) { history.observe(it * 1_000L, max) }
        assertEquals(LocalPayloadTrafficHistory.MAX_SAMPLES, history.snapshot().size)
        assertEquals(Long.MAX_VALUE, history.snapshot().last().downloaded)
        history.observe(900_000L, max)
        assertEquals(1, history.snapshot().size)
        history.observe(2_000L, max)
        assertTrue(history.clockChanged)
        assertEquals(2_000L, history.snapshot().single().at)
        assertFalse(history.snapshot().single().reset)
    }
}
