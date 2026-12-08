package io.github.gamesbyian.chunks.rpc

import java.io.IOException

/** A bounded grouping of the client's native piece statuses, in exact piece order. */
internal data class ReportedPieceMap(val pieceCount: Int, val ranges: List<Range>) {
    data class Range(
        val start: Int, val size: Int, val notDownloaded: Int, val inProgress: Int, val downloaded: Int
    )

    companion object {
        const val MAX_PIECES = 65_536
        private const val MAX_RANGES = 64

        fun group(pieceCount: Int, read: (Int) -> Int): ReportedPieceMap {
            if (pieceCount !in 1..MAX_PIECES) throw IOException("Native piece count exceeds the review bounds")
            val width = (pieceCount + MAX_RANGES - 1) / MAX_RANGES
            val ranges = (0 until pieceCount step width).map { start ->
                val end = minOf(start + width, pieceCount)
                val counts = IntArray(3)
                for (index in start until end) {
                    val state = read(index)
                    if (state !in 0..2) throw IOException("The client returned an unknown piece state")
                    counts[state]++
                }
                Range(start, end - start, counts[0], counts[1], counts[2])
            }
            return ReportedPieceMap(pieceCount, ranges)
        }
    }
}
