package io.github.gamesbyian.chunks

import org.junit.Assert.*
import org.junit.Test

class FolderTransferCostTest {
    @Test fun verifiedDestinationsOnlyNeedReadbackAndMissingCopiesNeedBothLegs() {
        val rows = listOf(100L to true, 200L to false)
        assertEquals(FolderTransferCost(200, 300, 200), FolderTransferCost.from(rows, true))
        assertEquals(500L, FolderTransferCost.from(rows, false).total)
        assertEquals(300L, FolderTransferCost.from(rows.map { it.first to true }, true).total)
        assertEquals(805306368L, FolderTransferCost.from(List(32) { 8388608L to false }, true).total)
        // A folder with a large delivered file is costed, not refused while the screen is drawn.
        assertEquals(2L * MAX_DAV_STREAM_BYTES, FolderTransferCost.from(listOf(MAX_DAV_STREAM_BYTES to false), false).total)
        assertThrows(IllegalArgumentException::class.java) { FolderTransferCost.from(List(33) { 1L to false }, true) }
        assertThrows(IllegalArgumentException::class.java) { FolderTransferCost.from(listOf(0L to true), false) }
    }

    @Test fun missingOrChangedPhoneEvidenceStopsThisApprovalUntilNewReview() {
        var time = 0L
        var phone = DeviceTransferConditions(null, true, true, null)
        var samples = 0
        fun run(policy: FolderRequirements) = FolderGuard(policy, { samples++; phone }, { time })
        val both = FolderRequirements(true, true)
        val gate = run(both)
        assertTrue(run(FolderRequirements()).permits())
        assertEquals(0, samples)
        assertTrue(gate.permits())
        time = 1999
        assertTrue(gate.permits())
        assertEquals(1, samples)
        phone = phone.copy(unmetered = null)
        time++
        assertFalse(gate.permits())
        assertTrue(gate.stopped)
        assertTrue(run(FolderRequirements(charging = true)).permits())
        phone = phone.copy(unmetered = true)
        time += 5000
        assertFalse(gate.permits())
        assertTrue(run(both).permits())
        phone = phone.copy(charging = false)
        assertFalse(run(both).permits())
        phone = phone.copy(charging = null)
        assertFalse(run(both).permits())
        assertTrue(run(FolderRequirements(unmetered = true)).permits())
    }
}
