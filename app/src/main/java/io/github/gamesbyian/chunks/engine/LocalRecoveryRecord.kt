package io.github.gamesbyian.chunks.engine

/** Only non-identifying observations leave the engine. No snapshot bytes or file names. */
internal data class LocalRecoveryRecord(
    val savedBytes: Int,
    val totalPieces: Int,
    val claimed: Int?,
    val mapped: Int,
    val pending: Boolean,
    val prior: Boolean,
    val retainedV2: Boolean?
) {
    fun report() = buildList {
        add("Saved resume data · $savedBytes bytes · full identity and Place match this registration.")
        add(if (claimed == null) "Saved piece count unavailable." else "Saved piece claims · $claimed of $totalPieces")
        add(when {
            mapped == 0 -> "Recorded layout · original file names"
            pending -> "Recorded layout · $mapped entries awaiting verification"
            else -> "Recorded layout · $mapped verified entries"
        })
        if (prior) add("An earlier layout snapshot is retained. Check file recovery before starting.")
        when (retainedV2) {
            true -> add("Retained v2 definition and required piece layers match the saved identity and layout.")
            false -> add("No separate v2 definition found. Keep the original torrent file for recovery.")
            null -> Unit
        }
        add("This checks the saved record only. Use Recheck files to verify current payload bytes.")
    }.joinToString("\n")
}
