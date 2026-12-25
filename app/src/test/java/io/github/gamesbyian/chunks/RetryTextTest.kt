package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RetryTextTest {
    private fun line(failures: Int, cause: String?, next: Long?) = retryLine(failures, cause, next, now = 100) { "T$it" }

    @Test fun causeCountAndNextTimeAreStatedOnlyWhenKnown() {
        assertNull(line(0, "old", 200))
        assertEquals("Failed once: No network. Next try no earlier than T200.", line(1, "No network.", 200))
        assertEquals("Failed 3 times in a row. It is tried again at the next opportunity.", line(3, null, 100))
        assertEquals("Failed 2 times in a row: Refused.", line(2, "Refused", null))
    }
}
