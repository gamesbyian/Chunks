package io.github.gamesbyian.chunks.engine

import org.junit.Assert.*
import org.junit.Test

class LocalVerifiedPieceMapTest {
    @Test fun recoveryCountsOnlyVerifiedFileSpansAndSeparatesSkippedBytesAndPadding() {
        val layout = requireNotNull(LocalPieceLayoutEvidence.from(
            LocalSharedPieces.Layout(16, 4, longArrayOf(0, 20, 32, 48, 53),
                longArrayOf(20, 12, 16, 5, 11), booleanArrayOf(false, false, false, false, true))
        ) { it == 0 || it == 3 })
        val map = requireNotNull(LocalVerifiedPieceMap.observe(4, layout = layout) { it != 0 })
        assertEquals(LocalVerifiedPieceMap.RecoveryBytes(37, 9, 16), map.recovery)
        val hole = requireNotNull(LocalVerifiedPieceMap.observe(4, layout = layout) { it != 1 })
        assertEquals(LocalVerifiedPieceMap.RecoveryBytes(37, 21, 4), hole.recovery)
        assertNull(LocalVerifiedPieceMap.observe(3, layout = layout) { true })
        assertNull(LocalVerifiedPieceMap.observe(4) { true }?.recovery)
    }

    @Test fun exactPositionsAndCountsAreNotChronologicalProgress() {
        val observed = requireNotNull(LocalVerifiedPieceMap.observe(4) { it == 0 || it == 2 })
        assertEquals(4, observed.totalPieces)
        assertEquals(2, observed.verifiedPieces)
        assertEquals(listOf(1, 0, 1, 0), observed.ranges.map { it.verified })
        assertEquals(listOf(0, 1, 2, 3), observed.ranges.map { it.first })
    }

    @Test fun largeInventoryAggregatesEveryBitIntoBoundedContiguousRanges() {
        var reads = 0
        val observed = requireNotNull(LocalVerifiedPieceMap.observe(65_535) {
            assertEquals(reads++, it)
            it % 3 == 0
        })
        assertEquals(65_535, reads)
        assertEquals(65_535, observed.ranges.sumOf { it.count })
        assertEquals(21_845, observed.verifiedPieces)
        assertTrue(observed.ranges.size <= LocalVerifiedPieceMap.MAX_RANGES)
        observed.ranges.zipWithNext().forEach { (a, b) -> assertEquals(a.first + a.count, b.first) }
    }

    @Test fun eachPieceLayerKeepsItsSourceAndUnknownState() {
        val layout = requireNotNull(LocalPieceLayoutEvidence.from(
            LocalSharedPieces.Layout(16, 4, longArrayOf(0, 20, 32, 48),
                longArrayOf(20, 12, 16, 16), booleanArrayOf(false, false, false, true))
        ) { it == 0 })
        val blocks = listOf(
            LocalVerifiedPieceMap.BlockState(0, 4, 1, 0, 1),
            LocalVerifiedPieceMap.BlockState(1, 4, 0, 1, 2),
            LocalVerifiedPieceMap.BlockState(2, 4, 0, 0, 0)
        )
        assertNull(LocalVerifiedPieceMap.inProgress(4, null))
        assertNull(LocalVerifiedPieceMap.inProgress(4, blocks + blocks.first()))
        assertEquals(java.util.BitSet().apply { set(0, 2) }, LocalVerifiedPieceMap.inProgress(4, blocks))
        val observed = requireNotNull(LocalVerifiedPieceMap.observe(4, blocks, intArrayOf(0, 2, 1, 0), layout) {
            it == 0
        })
        assertEquals(listOf(1, 0, 0, 0), observed.ranges.map { it.verified })
        assertEquals(listOf(0, 1, 0, 0), observed.ranges.map { it.received })
        assertEquals(listOf(0, 1, 0, 0), observed.ranges.map { it.requested })
        assertEquals(listOf(0, 1, 1, 0), observed.ranges.map { it.available })
        assertEquals(listOf(0, 0, 1, 0), observed.ranges.map { it.skippedOnly })
        assertEquals(listOf(0, 1, 0, 0), observed.ranges.map { it.shared })
        assertEquals(listOf(0L, 2L, 0L, 0L), observed.ranges.map { it.blocksRequested })
        assertEquals(listOf(0L, 1L, 0L, 0L), observed.ranges.map { it.blocksFinished })
        assertEquals(listOf(0L, 0L, 0L, 0L), observed.ranges.map { it.blocksWriting })
        assertEquals(listOf(0, 0, 0, 1), observed.ranges.map { it.missingWithoutPeer })
        assertEquals(listOf(0, 0, 1, 0), observed.ranges.map { it.missingWithOnePeer })
        val wanted = requireNotNull(LocalVerifiedPieceMap.observe(4, null, intArrayOf(1, 0, 1, 0), layout) { false })
        assertEquals(listOf(0, 1, 0, 0), wanted.ranges.map { it.selectedWithoutPeer })
        assertEquals(listOf(1, 0, 0, 0), wanted.ranges.map { it.selectedWithOnePeer })
        assertEquals(0, observed.ranges.sumOf { requireNotNull(it.selectedWithOnePeer) })
        val invalid = requireNotNull(LocalVerifiedPieceMap.observe(4, blocks + blocks[0], intArrayOf(-1), layout) {
            it == 0
        })
        assertEquals(1, invalid.verifiedPieces)
        assertTrue(invalid.ranges.all { it.blocksRequested == null && it.blocksWriting == null &&
            it.blocksFinished == null && it.missingWithoutPeer == null && it.missingWithOnePeer == null })
        assertTrue(invalid.ranges.all { it.selectedWithoutPeer == null && it.selectedWithOnePeer == null })
        assertTrue(invalid.ranges.all { it.received == null && it.requested == null && it.available == null })
        assertEquals(listOf(0, 1, 0, 0), invalid.ranges.map { it.shared })
    }

    @Test fun sparseOutOfOrderQueueDoesNotChangeEvidenceAtMaximumPieceCount() {
        val count = LocalVerifiedPieceMap.MAX_PIECES
        val blocks = listOf(
            LocalVerifiedPieceMap.BlockState(count - 1, 4, 0, 1, 2),
            LocalVerifiedPieceMap.BlockState(0, 4, 1, 0, 0)
        )
        val observed = requireNotNull(LocalVerifiedPieceMap.observe(count, blocks) { it == 0 })
        assertEquals(1, observed.verifiedPieces)
        assertEquals(0, observed.ranges.first().received)
        assertEquals(1, observed.ranges.last().received)
        assertEquals(2L, observed.ranges.last().blocksRequested)
        assertEquals(java.util.BitSet().apply {
            set(0)
            set(count - 1)
        },
            LocalVerifiedPieceMap.inProgress(count, blocks))
        assertEquals(java.util.BitSet(), LocalVerifiedPieceMap.inProgress(count, emptyList()))
        assertNull(LocalVerifiedPieceMap.inProgress(count, blocks + blocks.first()))
    }

    @Test fun realBytesCanShareAcrossPaddingButEmptyFilesNeverClaimPieces() {
        val layout = requireNotNull(LocalPieceLayoutEvidence.from(
            LocalSharedPieces.Layout(16, 2, longArrayOf(0, 2, 5, 5, 16),
                longArrayOf(2, 3, 0, 11, 3), booleanArrayOf(false, true, false, false, false))
        ) { it == 3 })
        assertTrue(layout.shared(0))
        assertFalse(layout.shared(1))
        assertEquals(13L, layout.payloadBytes(0))
        assertEquals(11L, layout.selectedBytes(0))
        assertFalse(layout.skippedOnly(0))
        assertTrue(layout.skippedOnly(1))
    }

    @Test fun invalidGeometryCannotProduceAPieceOwnershipClaim() {
        assertNull(LocalPieceLayoutEvidence.from(
            LocalSharedPieces.Layout(16, 2, longArrayOf(0L, 12L), longArrayOf(16L, 12L), BooleanArray(2))
        ) { true })
        assertNull(LocalPieceLayoutEvidence.from(
            LocalSharedPieces.Layout(16, 2, longArrayOf(0L, Long.MAX_VALUE), longArrayOf(16L, 1L), BooleanArray(2))
        ) { true })
    }

    @Test fun invalidOrOversizedRefusedBeforeNativeBitReads() {
        for (size in listOf(-1, 0, LocalVerifiedPieceMap.MAX_PIECES + 1, Int.MAX_VALUE)) {
            assertNull(LocalVerifiedPieceMap.observe(size) { error("must not read") })
        }
    }
}
