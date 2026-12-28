package io.github.gamesbyian.chunks.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FinishedInTest {
    @Test fun itSaysTheLargestUnitAndTheNextOneOnly() {
        for ((seconds, text) in listOf(0L to "under a second", 1L to "1 second", 38L to "38 seconds", 59L to "59 seconds",
            60L to "1 minute", 61L to "1 minute, 1 second", 263L to "4 minutes, 23 seconds", 3_599L to "59 minutes, 59 seconds",
            3_600L to "1 hour", 3_659L to "1 hour", 3_660L to "1 hour, 1 minute", 8_220L to "2 hours, 17 minutes",
            8_279L to "2 hours, 17 minutes", 86_399L to "23 hours, 59 minutes", 86_400L to "1 day", 89_999L to "1 day",
            108_000L to "1 day, 6 hours", 40L * 86_400 to "40 days"))
            assertEquals(text, Units.elapsed(seconds))
    }

    @Test fun itIsLeftOutWithoutTwoDatesThatAgree() {
        val added = 1_700_000_000_000L
        assertEquals("1 day, 6 hours", Units.finishedIn(added, added + 108_000_000, 1_000_000))
        assertEquals("finished in the same second", "under a second", Units.finishedIn(added, added, 1_000_000))
        assertNull(Units.finishedIn(null, added, 1_000_000))
        assertNull(Units.finishedIn(added, null, 1_000_000))
        assertNull(Units.finishedIn(0, added, 1_000_000))
        assertNull("finished before it was added", Units.finishedIn(added, added - 1_000, 1_000_000))
        assertNull(Units.finishedIn(added, added + 5_000, 999_999))
        assertNull(Units.finishedIn(added, added + 5_000, null))
    }
}
