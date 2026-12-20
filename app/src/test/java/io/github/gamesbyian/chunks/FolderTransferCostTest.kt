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
        assertThrows(IllegalArgumentException::class.java) { FolderTransferCost.from(List(33) { 1L to false }, true) }
        assertThrows(IllegalArgumentException::class.java) { FolderTransferCost.from(listOf(0L to true), false) }
    }
}
