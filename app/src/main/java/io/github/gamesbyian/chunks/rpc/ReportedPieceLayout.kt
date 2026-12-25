package io.github.gamesbyian.chunks.rpc

/** One bounded native sample in torrent order. Absent bits are distinct from all zeroes. */
internal data class ReportedPieceLayout(
    val total: Int,
    val nominalPieceBytes: Long,
    private val presence: String?
) {
    init {
        require(total in 1..ReportedPieceMap.MAX_PIECES && nominalPieceBytes > 0)
        require(presence == null || presence.length == total && presence.all { it == '0' || it == '1' })
    }

    val present = presence?.count { it == '1' }
    val lastPage = (total - 1) / PAGE_SIZE
    fun range(page: Int): IntRange {
        require(page in 0..lastPage)
        return (page * PAGE_SIZE + 1)..minOf(total, (page + 1) * PAGE_SIZE)
    }

    fun positions(page: Int, reported: Boolean): List<Int> {
        val bits = requireNotNull(presence)
        return range(page).filter { (bits[it - 1] == '1') == reported }
    }

    fun nextGapPage(page: Int): Int? {
        val index = presence?.indexOf('0', range(page).last) ?: return null
        return if (index < 0) null else index / PAGE_SIZE
    }

    override fun toString() = "ReportedPieceLayout(redacted)"

    companion object {
        private const val PAGE_SIZE = 64
        fun read(total: Int, size: Long, present: (Int) -> Boolean): ReportedPieceLayout {
            require(total in 1..ReportedPieceMap.MAX_PIECES)
            return ReportedPieceLayout(total, size, buildString(total) {
                repeat(total) { append(if (present(it)) '1' else '0') }
            })
        }
    }
}
