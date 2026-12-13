package io.github.gamesbyian.chunks.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalTrackerScheduleTest {
    @Test fun nativeEpochMillisecondsAreRoundedUpAndBounded() {
        val now = 1_800_000_000_900L
        fun sample(next: Long, minimum: Long = -2147483648000L) =
            LocalTrackerSchedule.sample(now, next, minimum)
        assertEquals(LocalTrackerSchedule(301, 1), sample(now + 300100, now + 100))
        assertEquals(LocalTrackerSchedule(2, null), sample(now + 2000))
        assertNull(sample(-2147483648000L))
        assertNull(sample(now - 1))
        assertNull(sample(now + 1000, now + 1001))
        assertNull(sample(Long.MAX_VALUE))
        assertNull(sample(now + 7 * 86_400_000L + 1))
    }
}
