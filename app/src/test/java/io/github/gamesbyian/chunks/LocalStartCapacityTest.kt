package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalStartCapacity.Action
import io.github.gamesbyian.chunks.LocalStartCapacity.Slot
import io.github.gamesbyian.chunks.engine.LocalQueueActivity
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.*
import org.junit.Test

class LocalStartCapacityTest {
    private fun job(i: Int) = LocalTransferStatus(i.toString().padStart(40, '0'), "Job $i",
        if (i == 5) LocalTransferState.SEEDING else LocalTransferState.DOWNLOADING, i == 6,
        0, 100, 0, 0, 0, 0, "/fixture", null, nativeReviewToken = "generation-$i")
    private val roster = (1..6).map(::job)
    private val caps = LocalQueueActivity(4, 20, 5, 1, false, false, emptyList())
    private fun review(rows: List<LocalTransferStatus> = roster, limits: LocalQueueActivity = caps) =
        LocalStartCapacity(roster.last(), rows, limits, setOf(job(6).infoHash))

    @Test fun allBindingCapsAndIrrelevantSeedRemainVisible() {
        val plan = review()
        assertEquals(5, plan.active.size)
        assertEquals(listOf(Slot.DOWNLOAD, Slot.TOTAL), plan.counts().filter { it.binding }.map { it.slot })
        assertFalse(plan.sufficient(emptySet()))
        assertFalse(plan.sufficient(setOf(job(5).infoHash)))
        assertTrue(plan.sufficient(setOf(job(2).infoHash)))
        assertTrue(plan.sufficient(setOf(job(1).infoHash, job(5).infoHash)))
        val all = plan.active.map { it.infoHash }.toSet()
        assertTrue(plan.sufficient(all))
        assertEquals(listOf(1, 0, 0, 1), plan.counts(all).map { it.predicted })
        assertFalse(plan.sufficient(all + job(6).infoHash))
        assertFalse(review(limits = caps.copy(downloads = 0)).sufficient(all))
        assertTrue(review(limits = caps.copy(downloads = -1, overall = -1)).counts().none { it.binding })
    }

    @Test fun returnMayRemainActiveAndCannotPromiseRoom() {
        val plan = review()
        val returned = mapOf(job(1).infoHash to Action.RETURN)
        assertFalse(plan.approved(returned))
        assertTrue(plan.approved(returned + (job(2).infoHash to Action.HOLD)))
        assertFalse(plan.matches(plan, returned))
        for (waiting in listOf(true, false)) {
            val row = job(1).copy(automaticallyManaged = true, waitingForSlot = waiting)
            val observed = review(listOf(row) + roster.drop(1))
            assertTrue(plan.matches(observed, returned))
            assertFalse(plan.matches(observed, emptyMap()))
            assertEquals(if (waiting) 4 else 5, observed.active.size)
            assertFalse(observed.canReturn(row))
        }
    }

    @Test fun mixedReadbackRequiresEveryDispositionAndUnchangedBystanders() {
        val done = mapOf(job(1).infoHash to Action.HOLD, job(2).infoHash to Action.REMOVE, job(3).infoHash to Action.DELETE)
        val after = listOf(job(1).copy(stopped = true), job(4).copy(progressPpm = 404), job(5), job(6))
        val plan = review()
        assertTrue(plan.matches(review(after), done))
        assertFalse(plan.matches(review(after + job(3)), done))
        assertFalse(plan.matches(review(after.drop(1)), done))
        assertFalse(plan.matches(review(after.map { if (it == job(5)) it.copy(nativeReviewToken = "new") else it }), done))
        assertFalse(plan.matches(review(after, caps.copy(checking = 2)), done))
        assertFalse(plan.matches(review(after.map { it.copy(stopped = true) }), done))
    }
}
