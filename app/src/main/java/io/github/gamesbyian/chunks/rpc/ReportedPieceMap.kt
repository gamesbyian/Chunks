package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.PieceGridRanges
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.IOException

/** A bounded grouping of the client's native piece statuses, in exact piece order. */
internal data class ReportedPieceMap(
    val pieceCount: Int, val ranges: List<Range>,
    /** Read-only provenance. Never grants a remote command or a payload verification receipt. */
    val definition: TorrentIdentity? = null
) {
    data class Range(
        val start: Int, val size: Int, val notDownloaded: Int, val inProgress: Int, val downloaded: Int,
        val availableNotDownloaded: Int = 0
    )

    companion object {
        const val MAX_PIECES = 524_288

        fun group(pieceCount: Int, reportsAvailability: Boolean = false, read: (Int) -> Int): ReportedPieceMap {
            if (pieceCount !in 1..MAX_PIECES) throw IOException("Native piece count exceeds the review bounds")
            val ranges = List(PieceGridRanges.count(pieceCount)) { cell ->
                val start = PieceGridRanges.boundary(pieceCount, cell)
                val end = PieceGridRanges.boundary(pieceCount, cell + 1)
                val counts = IntArray(4)
                for (index in start until end) {
                    val state = read(index)
                    if (state !in 0..2 && !(reportsAvailability && state == 3))
                        throw IOException("The client returned an unknown piece state")
                    counts[state]++
                }
                Range(start, end - start, counts[0] + counts[3], counts[1], counts[2], counts[3])
            }
            return ReportedPieceMap(pieceCount, ranges)
        }
    }
}
