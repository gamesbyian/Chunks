package io.github.gamesbyian.chunks.rpc

/** The selected daemon’s piece layout. A missing presence reading is distinct from zero present. */
internal data class ReportedPieceLayout(
    val total: Int,
    val nominalPieceBytes: Long,
    val present: Int?,
    val shownPositions: Int,
    val presentPositions: List<Int>
)
