package io.github.gamesbyian.chunks.rpc

import java.util.BitSet

/** One bounded native sample in torrent order. Absent bits are distinct from all zeroes. */
internal class ReportedPieceLayout private constructor(
    val total: Int,
    val nominalPieceBytes: Long,
    private val presence: BitSet?
) {
    init {
        require(total in 1..ReportedPieceMap.MAX_PIECES && nominalPieceBytes > 0)
        require(presence == null || presence.length() <= total)
    }

    val present = presence?.cardinality()
    val lastPage = (total - 1) / PAGE_SIZE

    fun range(page: Int): IntRange {
        require(page in 0..lastPage)
        return (page * PAGE_SIZE + 1)..minOf(total, (page + 1) * PAGE_SIZE)
    }

    fun positions(page: Int, reported: Boolean): List<Int> {
        val bits = requireNotNull(presence)
        return range(page).filter { bits[it - 1] == reported }
    }

    fun nextGapPage(page: Int): Int? =
        presence?.nextClearBit(range(page).last)?.takeIf { it < total }?.div(PAGE_SIZE)

    override fun toString() = "ReportedPieceLayout(redacted)"

    companion object {
        private const val PAGE_SIZE = 64

        fun unavailable(total: Int, size: Long) = ReportedPieceLayout(total, size, null)

        /** Each byte carries its first piece in its low bit. The result owns its decoded sample. */
        fun fromLowBits(total: Int, size: Long, bytes: ByteArray): ReportedPieceLayout =
            ReportedPieceLayout(total, size, BitSet.valueOf(bytes))
    }
}
