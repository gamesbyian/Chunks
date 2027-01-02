package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.DownloadsSpaceChange
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Outcome
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Result
import org.junit.Assert.*
import org.junit.Test

class DownloadsSpaceChangeTest {
    private val before = DownloadsSpaceChange(9, 4096, 100, 40)

    @Test fun signedVolumeChangeNeedsComparableCounters() {
        assertEquals(8192L, before.delta(before.copy(free = 42)))
        assertEquals(-4096L, before.delta(before.copy(free = 39)))
        assertEquals(0L, before.delta(before))
        assertNull(before.delta(before.copy(device = 10)))
        assertNull(before.delta(before.copy(blocks = 101)))
        assertNull(before.delta(before.copy(free = 101)))
        val large = before.copy(blockSize = Long.MAX_VALUE)
        assertNull(large.delta(large.copy(free = 42)))
    }

    @Test fun sourceVolumeReportKeepsConcurrentConsumptionAndMissingMountsDistinct() {
        val decrease = DownloadsSpaceChange.describe(before, before.copy(free = 37), "source")
        assertTrue(decrease.contains("decreased by 12288 bytes"))
        assertTrue(decrease.contains("whole source volume"))
        assertTrue(DownloadsSpaceChange.describe(before, before.copy(device = 4), "source").contains("unavailable"))
    }

    @Test fun onlyVerifiedAbsenceShowsVolumeObservation() {
        for (outcome in Outcome.entries) {
            val result = Result(outcome, "Receipt")
            val observed = DownloadsSpaceChange.report(result, before, before.copy(free = 41))
            if (outcome == Outcome.REMOVED) assertTrue(observed.message.contains("4096"))
            else assertSame(result, observed)
        }
    }
}
