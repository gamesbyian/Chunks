package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.PieceGridRanges
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.IOException
import io.github.gamesbyian.chunks.l10n.tr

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

        /** Shared projection for wire formats that report high-bit-first checked pieces. */
        fun fromCheckedBits(
            pieceCount: Int, bytes: ByteArray,
            matchesReport: (verified: Int, tailVerified: Boolean) -> Boolean
        ): ReportedPieceMap? {
            if (pieceCount !in 1..MAX_PIECES || bytes.size != (pieceCount + 7) / 8) return null
            val unused = bytes.size * 8 - pieceCount
            val lastByte = bytes.last().toInt() and 0xff
            if ((lastByte and ((1 shl unused) - 1)) != 0) return null

            var verified = 0
            val ranges = List(PieceGridRanges.count(pieceCount)) { cell ->
                val start = PieceGridRanges.boundary(pieceCount, cell)
                val end = PieceGridRanges.boundary(pieceCount, cell + 1)
                val firstByte = start / 8
                val last = (end - 1) / 8
                val leading = 0xff shr (start % 8)
                val trailing = 0xff shl ((8 - end % 8) % 8)
                var downloaded = 0
                for (index in firstByte..last) {
                    var value = bytes[index].toInt() and 0xff
                    if (index == firstByte) value = value and leading
                    if (index == last) value = value and trailing
                    downloaded += Integer.bitCount(value)
                }
                verified += downloaded
                Range(start, end - start, end - start - downloaded, 0, downloaded)
            }
            val tailVerified = (lastByte and (1 shl unused)) != 0
            return if (matchesReport(verified, tailVerified)) ReportedPieceMap(pieceCount, ranges) else null
        }

        fun group(pieceCount: Int, reportsAvailability: Boolean = false, read: (Int) -> Int): ReportedPieceMap {
            if (pieceCount !in 1..MAX_PIECES) throw IOException(tr("rpc.reported_piece_map.native_piece_count_exceeds_the_review_bounds",
                "Native piece count exceeds the review bounds"))
            val ranges = List(PieceGridRanges.count(pieceCount)) { cell ->
                val start = PieceGridRanges.boundary(pieceCount, cell)
                val end = PieceGridRanges.boundary(pieceCount, cell + 1)
                val counts = IntArray(4)
                for (index in start until end) {
                    val state = read(index)
                    if (state !in 0..2 && !(reportsAvailability && state == 3))
                        throw IOException(tr("rpc.reported_piece_map.the_client_returned_an_unknown_piece_state",
                            "The client returned an unknown piece state"))
                    counts[state]++
                }
                Range(start, end - start, counts[0] + counts[3], counts[1], counts[2], counts[3])
            }
            return ReportedPieceMap(pieceCount, ranges)
        }
    }
}
