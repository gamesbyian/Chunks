package io.github.gamesbyian.chunks.model

/** Balanced consecutive ranges in torrent order. Geometry depends only on the immutable piece count. */
internal object PieceGridRanges {
    const val MAX_CELLS = 512

    fun count(pieces: Int): Int = minOf(pieces, MAX_CELLS)

    fun boundary(pieces: Int, cell: Int): Int = (pieces.toLong() * cell / count(pieces)).toInt()
}
