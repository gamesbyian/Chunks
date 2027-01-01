package io.github.gamesbyian.chunks.local

import androidx.compose.runtime.mutableStateOf
import io.github.gamesbyian.chunks.LocalDeviceInventory
import io.github.gamesbyian.chunks.LocalMutationFence
import io.github.gamesbyian.chunks.PendingLocalAdd
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchRecoveryDraft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LocalScreenStateTest {
    // The mutation fence is process-wide: each case starts and ends with it clear.
    @Before @After fun clearFence() {
        LocalMutationFence.revision.let {
            it.settledMutation()
            it.acceptObservation(it.snapshot(), emptyList<LocalTransferStatus>())
        }
    }

    /** An inventory made while the fence is clear is current. */
    private fun TestScope.actions() = LocalActionState(LocalDeviceInventory(), { this }, { null }, { null })

    @Test fun aChangeIsBusyWhileItRunsAndThenNeedsAFreshList() = runTest {
        val actions = actions()
        val gate = CompletableDeferred<Unit>()
        var refused = 0
        actions.mutate { gate.await() }
        assertTrue(actions.busy)
        actions.mutate(onBlocked = { refused++ }) { error("a second change must not start") }
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(actions.busy)
        assertEquals(1, refused)
        assertTrue("the next change waits for a list read after this one",
            LocalMutationFence.revision.blocksMutations())
    }

    @Test fun aProblemIsRememberedApartFromLaterMessages() = runTest {
        val actions = actions()
        actions.noteProblem("refused")
        actions.message = "done"
        assertEquals("refused", actions.problemOutcome)
    }

    @Test fun aNewerSourceReadReplacesTheOlderOne() = runTest {
        val source = LocalSourceRead()
        var olderEnded = false
        val older = launch { try { source.begin(); awaitCancellation() } finally { olderEnded = true } }
        runCurrent()
        val newer = launch { source.begin(); awaitCancellation() }
        runCurrent()
        assertTrue(olderEnded)
        assertTrue(source.current(newer))
        source.finished(older)
        assertTrue(source.current(newer))
        source.cancel()
        assertNull(source.job)
    }

    private fun draft(generation: Long) = LocalSnapshotBatchRecoveryDraft(listOf("a"), "archive", listOf("a"), generation)

    @Test fun aReviewIsPublishedOnlyForTheInventoryItWasComparedWith() = runTest {
        val actions = actions()
        val pending = mutableStateOf<PendingLocalAdd?>(null)
        val reviews = LocalSnapshotReviews(actions, LocalSourceRead(), pending, StandardTestDispatcher(testScheduler))
        var revealed = 0
        fun prepare(generation: Long) = reviews.prepare(this, generation,
            publish = reviews::showBatchRecovery, published = { "ready" }, changed = { "changed" },
            failed = { "failed" }, reveal = { revealed++ }) { draft(generation) }

        val current = LocalMutationFence.revision.snapshot()
        prepare(current)
        advanceUntilIdle()
        assertEquals(draft(current), reviews.batchRecovery)
        assertEquals("ready", actions.message)
        assertEquals(1, revealed)

        reviews.clear()
        prepare(current - 1)
        advanceUntilIdle()
        assertNull(reviews.batchRecovery)
        assertEquals("changed", actions.problemOutcome)

        reviews.prepare(this, current, publish = reviews::showBatchRecovery,
            published = { "ready" }, changed = { "changed" }, failed = { "failed" }, reveal = { revealed++ }) { error("unreadable") }
        advanceUntilIdle()
        assertEquals("failed", actions.problemOutcome)
        assertEquals(1, revealed)
    }
}
