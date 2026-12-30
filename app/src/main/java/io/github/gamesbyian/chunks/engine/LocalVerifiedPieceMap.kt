package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.PieceGridRanges

/** Independent native observations for a bounded, exact transfer review. None
 * of these counts supplies disk, payload or mutation authority. */
internal data class LocalVerifiedPieceMap(
    val totalPieces: Int,
    val ranges: List<Range>,
    val recovery: RecoveryBytes? = null
) {
    data class RecoveryBytes(val verified: Long, val selectedVerified: Long, val selectedMissing: Long)

    data class Range(
        val first: Int,
        val count: Int,
        val verified: Int,
        val received: Int? = null,
        val requested: Int? = null,
        val available: Int? = null,
        val skippedOnly: Int? = null,
        val shared: Int? = null,
        val blocksWriting: Long? = null,
        val blocksFinished: Long? = null,
        val blocksRequested: Long? = null,
        val missingWithoutPeer: Int? = null,
        val missingWithOnePeer: Int? = null,
        val selectedWithoutPeer: Int? = null,
        val selectedWithOnePeer: Int? = null
    )
    val verifiedPieces: Int get() = ranges.sumOf { it.verified }

    data class BlockState(val index: Int, val total: Int, val writing: Int, val finished: Int, val requested: Int)

    companion object {
        /** As many v1 hashes as the largest accepted .torrent holds. */
        const val MAX_PIECES = 524_288
        const val MAX_RANGES = PieceGridRanges.MAX_CELLS

        /** Exact contiguous counts. An unavailable native observation must stay unknown. */
        fun observe(
            count: Int,
            blocks: List<BlockState>? = null,
            peerCopies: IntArray? = null,
            layout: LocalPieceLayoutEvidence? = null,
            hasPiece: (Int) -> Boolean
        ): LocalVerifiedPieceMap? {
            if (count !in 1..MAX_PIECES) return null
            if (layout != null && layout.size != count) return null
            var reusable = 0L
            var selectedVerified = 0L
            var selectedMissing = 0L
            val blockState = checkedBlocks(count, blocks)
            var queued = 0
            var nextBlock = blockState?.firstOrNull()
            val availability = peerCopies?.takeIf { it.size == count && it.all { copies -> copies >= 0 } }
            val cellCount = PieceGridRanges.count(count)
            val ranges = ArrayList<Range>(cellCount)
            for (cell in 0 until cellCount) {
                if (Thread.currentThread().isInterrupted) return null
                val start = PieceGridRanges.boundary(count, cell)
                val end = PieceGridRanges.boundary(count, cell + 1)
                var verified = 0
                var received = 0
                var requested = 0
                var available = 0
                var writing = 0L
                var finished = 0L
                var pending = 0L
                var absent = 0
                var rare = 0
                var selectedAbsent = 0
                var selectedRare = 0
                var skipped = 0
                var shared = 0
                for (index in start until end) {
                    val block = nextBlock?.takeIf { it.index == index }
                    if (block != null) nextBlock = blockState?.getOrNull(++queued)
                    if (hasPiece(index)) {
                        verified++
                        if (layout != null) {
                            reusable += layout.payloadBytes(index)
                            selectedVerified += layout.selectedBytes(index)
                        }
                    } else {
                        if (layout != null) selectedMissing += layout.selectedBytes(index)
                        when (availability?.get(index)) {
                            0 -> {
                                absent++
                                if (layout?.selected(index) == true) selectedAbsent++
                            }
                            1 -> {
                                rare++
                                if (layout?.selected(index) == true) selectedRare++
                            }
                        }
                        block?.let {
                            if (it.writing > 0 || it.finished > 0) received++
                            if (it.requested > 0) requested++
                            writing += it.writing
                            finished += it.finished
                            pending += it.requested
                        }
                    }
                    if (availability != null && availability[index] > 0) available++
                    if (layout?.skippedOnly(index) == true) skipped++
                    if (layout?.shared(index) == true) shared++
                }
                ranges += Range(start, end - start, verified, received.takeIf { blockState != null },
                    requested.takeIf { blockState != null }, available.takeIf { availability != null },
                    skipped.takeIf { layout != null }, shared.takeIf { layout != null },
                    writing.takeIf { blockState != null }, finished.takeIf { blockState != null },
                    pending.takeIf { blockState != null }, absent.takeIf { availability != null },
                    rare.takeIf { availability != null },
                    selectedAbsent.takeIf { availability != null && layout != null },
                    selectedRare.takeIf { availability != null && layout != null })
            }
            return LocalVerifiedPieceMap(count, ranges, layout?.let {
                RecoveryBytes(reusable, selectedVerified, selectedMissing)
            })
        }

        fun inProgress(count: Int, blocks: List<BlockState>?): java.util.BitSet? {
            if (count !in 1..MAX_PIECES) return null
            val indexed = checkedBlocks(count, blocks) ?: return null
            val active = java.util.BitSet()
            for (block in indexed) {
                if (block.writing > 0 || block.finished > 0 || block.requested > 0)
                    active.set(block.index)
            }
            return active
        }

        /** Queue storage follows observed rows, even for torrents with large piece maps. */
        private fun checkedBlocks(count: Int, blocks: List<BlockState>?): List<BlockState>? {
            if (blocks == null || blocks.size > count) return null
            val ordered = blocks.sortedWith { a, b -> a.index.compareTo(b.index) }
            var previous = -1
            for (block in ordered) {
                if (block.index !in 0 until count || block.index == previous ||
                    block.total <= 0 || block.writing < 0 || block.finished < 0 ||
                    block.requested < 0 || block.writing.toLong() + block.finished + block.requested > block.total)
                    return null
                previous = block.index
            }
            return ordered
        }
    }
}
