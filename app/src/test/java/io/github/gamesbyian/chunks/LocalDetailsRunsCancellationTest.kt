package io.github.gamesbyian.chunks

import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A2611-08 Local write-path cancellation. Local engine writes are synchronous native calls with no
 * suspension point inside the dispatch, so the cancellation boundary is the [LocalDetailsRuns]
 * wrapper. A change that is cancelled, or that fails, must:
 * - release the shared Local mutation fence and its own running flag, so later changes and
 *   observations are not blocked forever;
 * - never turn cancellation into a user-facing outcome.
 * A failure (not a cancellation) says the result is unconfirmed and that nothing was retried.
 */
class LocalDetailsRunsCancellationTest {
    private val fence = LocalMutationFence.revision

    /** True only when no command is pending: an observation at the current revision is accepted. */
    private fun fenceReleased() = fence.acceptObservation(fence.snapshot(), emptyList<Int>())

    private fun settle(hash: String) {
        val deadline = System.currentTimeMillis() + 10_000
        // The revision bump is the last step of the wrapper's finally block, after the fence and running flag.
        while (LocalDetailsRuns.revisions[hash] == null) {
            check(System.currentTimeMillis() < deadline) { "Local change did not settle" }
            Thread.sleep(10)
        }
        assertNull("the running flag is cleared", LocalDetailsRuns.running[hash])
    }

    @Before fun clearFence() {
        assertTrue("no Local change is pending before the test", fenceReleased())
    }

    @Test fun aCancelledChangeReleasesTheFenceAndReportsNoOutcome() {
        val hash = "cd".repeat(20)
        assertTrue(LocalDetailsRuns.run(hash) { throw CancellationException("cancelled after dispatch") })
        settle(hash)
        assertTrue("the shared Local mutation fence is released", fenceReleased())
        assertNull("cancellation is not reported as an outcome", LocalDetailsRuns.outcomes[hash])
        assertEquals("the settled change bumps the readback revision", 1, LocalDetailsRuns.revisions[hash])
    }

    @Test fun aFailedChangeReleasesTheFenceAndSaysNothingWasRetried() {
        val hash = "ef".repeat(20)
        assertTrue(LocalDetailsRuns.run(hash) { throw IOException("native reply lost") })
        settle(hash)
        assertTrue("the shared Local mutation fence is released", fenceReleased())
        assertEquals("The result could not be confirmed. Refresh before another change; nothing was retried.",
            LocalDetailsRuns.outcomes[hash])
    }
}
