package io.github.gamesbyian.chunks.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalResumeRecoveryTest {
    private var time = 1_000L
    private val recovery = LocalResumeRecovery { time }

    @Test fun eachFailureWaitsLongerUpToALimitAndOnlyAConfirmedRecoveryStartsOver() {
        val waits = listOf(recovery.interrupted()) + List(11) { recovery.failed() }
        assertEquals(listOf(2L, 4, 8, 16, 32, 64, 128, 256, 300, 300, 300, 300).map { it * 1000 }, waits)
        recovery.reopened(listOf("a"))
        assertEquals("Reopening alone proves nothing", LocalResumeRecovery.LONGEST_WAIT_MS, recovery.interrupted())
        recovery.reopened(listOf("a"))
        recovery.answered("a")
        assertNull(recovery.problem)
        assertEquals(LocalResumeRecovery.FIRST_WAIT_MS, recovery.interrupted())
    }

    @Test fun theProblemKeepsItsStartAndLastConfirmedSaveUntilEveryLiveTransferIsSavedAgain() {
        assertNull(recovery.problem)
        recovery.confirmed()
        time = 5_000
        recovery.interrupted()
        assertEquals(LocalSavingProblem(5_000, 1_000, 7_000), recovery.problem)
        assertFalse(recovery.due())
        time = 7_000
        assertTrue(recovery.due())
        recovery.answered("a") // An answer from before the reopening settles nothing.
        recovery.reopened(listOf("a", "b", "gone"))
        assertEquals(LocalSavingProblem(5_000, 1_000, null), recovery.problem)
        assertFalse(recovery.due())
        recovery.confirmed()
        recovery.answered("a")
        assertNotNull(recovery.problem)
        assertEquals("A transfer that left owes nothing", listOf("b"), recovery.owed(setOf("a", "b", "new")))
        recovery.answered("b")
        assertNull(recovery.problem)
    }

    @Test fun anEngineWithNothingToSaveIsHealthyOnceItsRecordsAreAccountedFor() {
        recovery.interrupted()
        recovery.reopened(emptyList())
        assertNull(recovery.problem)
    }
}
