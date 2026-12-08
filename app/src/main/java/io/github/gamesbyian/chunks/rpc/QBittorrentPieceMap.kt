package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import org.json.JSONArray

/** Counts qBittorrent's reported states in exact contiguous ranges. Code 1 combines
 * requested and downloading. No implied disk, remote payload or peer-availability proof. */
internal data class QBittorrentPieceMap(val pieceCount: Int, val ranges: List<Range>) {
    data class Range(
        val start: Int, val size: Int, val notDownloaded: Int, val inProgress: Int, val downloaded: Int
    )

    companion object {
        const val SUPPORTED_VERSION = "v5.3.1"
        const val MAX_PIECES = 65_536
        const val MAX_PIECE_RESPONSE = 150_000
        private const val MAX_RANGES = 64

        fun decode(states: JSONArray, pieceCount: Int): QBittorrentPieceMap {
            if (pieceCount !in 1..MAX_PIECES || states.length() != pieceCount)
                throw IOException("The native piece count differs from the current transfer definition")
            val width = (pieceCount + MAX_RANGES - 1) / MAX_RANGES
            val ranges = (0 until pieceCount step width).map { start ->
                val end = minOf(start + width, pieceCount)
                val counts = IntArray(3)
                for (index in start until end) {
                    val state = exactWireInteger(states.opt(index))?.takeIf { it in 0L..2L }
                        ?: throw IOException("The client returned an unknown piece state")
                    counts[state.toInt()]++
                }
                Range(start, end - start, counts[0], counts[1], counts[2])
            }
            return QBittorrentPieceMap(pieceCount, ranges)
        }
    }
}
