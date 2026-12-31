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

    @Test fun impactNeedsTheCompleteCurrentIdentifiableRosterAndRedactsLogs() {
        val first = LocalQueueActivity.Job(LocalTransferState.DOWNLOADING, false, true, false,
            "generation", "Private label", job(1).infoHash)
        val second = first.copy(paused = true, registration = "another", hash = job(2).infoHash)
        val live = caps.copy(jobs = listOf(first, second))
        assertEquals(listOf("Unpaused · downloading · Private label · ${first.hash}",
            "Waiting · downloading · Private label · ${second.hash}"), live.managedImpact())
        assertFalse("Private" in first.toString() || first.hash in live.toString())
        assertNull(live.copy(sessionHeld = true).managedImpact())
        for (invalid in listOf(first, second.copy(error = true), second.copy(title = "a\nb"),
                second.copy(title = "a\u202eb"), second.copy(hash = ""), second.copy(registration = ""),
                second.copy(state = LocalTransferState.UNKNOWN))) {
            assertNull(caps.copy(jobs = listOf(first, invalid)).managedImpact())
        }
        val many = (1..21).map { first.copy(registration = "job-$it", hash = job(it).infoHash) }
        assertNull(caps.copy(jobs = many).managedImpact())
        assertEquals(20, caps.copy(jobs = many.take(20)).managedImpact()?.size)
    }

    @Test fun categorySelectionPreservesChoicesAndReportsOnlyRemainingConstraints() {
        val plan = LocalStartCapacity(roster.last(), roster, caps, setOf(job(3).infoHash, job(6).infoHash))
        val selected = mapOf(job(1).infoHash to Action.RETURN, job(5).infoHash to Action.REMOVE)
        assertEquals(1, plan.remainingSlots(selected).size)
        assertTrue(plan.remainingSlots(selected).single().contains(Slot.DOWNLOAD.label))
        val added = plan.addHolds(selected, Slot.DOWNLOAD)
        assertEquals(selected + mapOf(job(2).infoHash to Action.HOLD, job(4).infoHash to Action.HOLD), added)
        assertTrue(plan.remainingSlots(added).isEmpty())
        assertEquals(added, plan.addHolds(added, Slot.DOWNLOAD))
        val zero = review(limits = caps.copy(downloads = 0))
        assertTrue(zero.remainingSlots(added).single().contains("Zero"))
        val blocked = LocalStartCapacity(roster.last(), roster, caps, roster.map { it.infoHash }.toSet())
        assertEquals(emptyMap<String, Action>(), blocked.addHolds(emptyMap(), Slot.DOWNLOAD))
        assertEquals(2, blocked.remainingSlots(emptyMap()).size)
    }

    @Test fun smallestAdditionalHoldSetPreservesReturnsProtectionAndMandatoryCategory() {
        val rows = roster.map { row ->
            if (row == job(1)) row.copy(uploadPayloadRateBytesPerSecond = 900)
            else if (row == job(4)) row.copy(downloadPayloadRateBytesPerSecond = 100)
            else row
        }
        val plan = LocalStartCapacity(rows.last(), rows, caps, setOf(job(2).infoHash))
        val one = mapOf(job(3).infoHash to Action.HOLD)
        assertEquals(one, plan.suggestHolds(emptyMap()))
        assertNull(plan.suggestHolds(one))
        val prior = mapOf(job(3).infoHash to Action.RETURN)
        val tight = LocalStartCapacity(rows.last(), rows, caps.copy(overall = 4), setOf(job(2).infoHash))
        assertEquals(prior + mapOf(job(4).infoHash to Action.HOLD, job(5).infoHash to Action.HOLD),
            tight.suggestHolds(prior))
        assertNull(review(limits = caps.copy(downloads = 0)).suggestHolds(emptyMap()))
        assertNull(plan.suggestHolds(prior + mapOf(job(4).infoHash to Action.RETURN, job(1).infoHash to Action.RETURN)))
    }

    @Test fun activeMetadataUsesASlotWithoutBecomingADisplacementCandidate() {
        val pending = job(1).copy(metadataKnown = false, identityUnresolved = true,
            state = LocalTransferState.DOWNLOADING_METADATA)
        val plan = LocalStartCapacity(roster.last(), listOf(pending) + roster.drop(1), caps,
            setOf(pending.infoHash, roster.last().infoHash))
        assertEquals(4, plan.counts().single { it.slot == Slot.DOWNLOAD }.observed)
        assertTrue(pending !in plan.eligible)
        assertFalse(plan.approved(mapOf(pending.infoHash to Action.HOLD)))
        val held = review(rows = listOf(pending.copy(stopped = true)) + roster.drop(1))
        assertEquals(3, held.counts().single { it.slot == Slot.DOWNLOAD }.observed)
    }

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

    @Test fun aSelectionCountsUnknownCategoriesOnlyAgainstOverallCapacity() {
        val unknown = job(7).copy(state = LocalTransferState.UNKNOWN)
        val checking = job(8).copy(state = LocalTransferState.CHECKING)
        val excluded = job(9).copy(waitingForSlot = true)
        val plan = review(roster + listOf(unknown, checking, excluded))
        val selected = setOf(job(1).infoHash, unknown.infoHash, checking.infoHash, excluded.infoHash)
        val counts = plan.counts(selected)
        assertEquals(listOf(4, 1, 1, 7), counts.map { it.observed })
        assertEquals(listOf(4, 1, 0, 5), counts.map { it.predicted })
        assertFalse(plan.sufficient(selected))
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
            assertFalse(observed.canReturn(job(2)))
            assertFalse(observed.approved(mapOf(job(2).infoHash to Action.RETURN, job(3).infoHash to Action.HOLD)))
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
        assertFalse(plan.matches(review(after.map { if (it == job(5)) it.copy(identityUnresolved = true) else it }), done))
        assertFalse(plan.matches(review(after, caps.copy(checking = 2)), done))
        assertFalse(plan.matches(review(after.map { it.copy(stopped = true) }), done))
    }
}
