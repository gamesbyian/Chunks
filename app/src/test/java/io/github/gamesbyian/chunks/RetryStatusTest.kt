package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.discovery.DiscoveryWatchPolicy
import io.github.gamesbyian.chunks.discovery.FeedSubscription
import io.github.gamesbyian.chunks.discovery.feedCheckProblems
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RetryStatusTest {
    @Test fun countCauseAndNextTryAreSaidOnce() {
        fun line(failures: Int, cause: String?, next: Long?, limit: Int? = null) = RetryStatus.line(failures, cause, next, 100, limit) { "T$it" }
        assertNull(line(0, "old cause", 200))
        assertEquals("Failed once. The site took too long. Next try no earlier than T200.", line(1, "The site took too long.", 200))
        assertEquals("Failed 3 times in a row, and stops after 8. It is due to be tried again.", line(3, null, 100, 8))
        assertEquals("Failed 2 times in a row.", line(2, null, null))
    }

    @Test fun onlyFailingWatchedSourcesAreListed() {
        val a = FeedSubscription("a", "Films", "https://a.example/rss?key=secret", 1)
        val b = FeedSubscription("b", "Books", "https://b.example/rss", 1)
        val now = 1_000L
        val lines = feedCheckProblems(listOf(a, b), mapOf(
            "a" to DiscoveryWatchPolicy.FeedState(5_000, 2, null, cause = "The site was busy."),
            "b" to DiscoveryWatchPolicy.FeedState(5_000, 0, emptyList()),
            "gone" to DiscoveryWatchPolicy.FeedState(5_000, 4, null)), now)
        assertEquals(1, lines.size)
        assertTrue(lines.single(), lines.single().startsWith("Films: Failed 2 times in a row. The site was busy. Next try no earlier than "))
    }
}
