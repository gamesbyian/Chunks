package io.github.gamesbyian.chunks.engine

/** Only non-identifying observations leave the engine. No snapshot bytes or file names. */
internal data class LocalRecoveryRecord(
    val savedBytes: Int,
    val totalPieces: Int,
    val claimed: Int?,
    val mapped: Int,
    val pending: Boolean,
    val prior: Boolean,
    val retainedV2: Boolean?,
    val selection: String,
    val difference: LocalPieceDifference?,
    val rates: LocalRecoveryRates,
    val partial: LocalSavedBlocks?
) {
    fun report() = buildList {
        add("Saved resume data · $savedBytes bytes · full identity and Place match this registration.")
        add(if (claimed == null) "Saved piece count unavailable." else "Saved piece claims · $claimed of $totalPieces")
        add(difference?.describe() ?: "Saved and current piece maps could not be compared.")
        add(partial?.describe() ?: "Unfinished block claims unavailable.")
        add(when {
            mapped == 0 -> "Recorded layout · original file names"
            pending -> "Recorded layout · $mapped entries awaiting verification"
            else -> "Recorded layout · $mapped verified entries"
        })
        add(selection)
        add(rates.describe())
        if (prior) add("An earlier layout snapshot is retained. Check file recovery before starting.")
        when (retainedV2) {
            true -> add("Retained v2 definition and required piece layers match the saved identity and layout.")
            false -> add("No separate v2 definition found. Keep the original torrent file for recovery.")
            null -> Unit
        }
        add("Piece claims can change. Use Recheck files to verify current payload bytes.")
    }.joinToString("\n")
}

/** Compare only explicit native vectors. Missing entries are not evidence of default choices. */
internal object LocalSavedSelection {
    fun describe(saved: org.libtorrent4j.AddTorrentParams, live: org.libtorrent4j.TorrentHandle): String {
        val share = org.libtorrent4j.TorrentFlags.SHARE_MODE
        val savedShare = saved.flags.and_(share).non_zero()
        // The default status cache can outlive entry or exit from share mode.
        val liveShare = live.status(true).flags().and_(share).non_zero()
        val warning = if (savedShare || liveShare) {
            val where = when {
                savedShare && liveShare -> "saved and live"
                savedShare -> "saved only"
                else -> "live only"
            }
            "Share mode detected ($where). Ignored files may be temporary. This record cannot prove the original file choices.\n"
        } else ""
        return warning + compare(saved, live)
    }

    private fun compare(saved: org.libtorrent4j.AddTorrentParams, live: org.libtorrent4j.TorrentHandle): String {
        val files = saved.torrentInfo?.files() ?: return UNAVAILABLE
        val count = files.numFiles()
        if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(count)) return UNAVAILABLE
        val recorded = saved.filePriorities() ?: return UNAVAILABLE
        if (recorded.size != count) return UNAVAILABLE
        val current = live.filePriorities() ?: return UNAVAILABLE
        if (current.size != count) return UNAVAILABLE
        val sample = mutableListOf<String>()
        var ignored = 0
        var nowSkipped = 0
        var nowWanted = 0
        var reprioritized = 0
        var total = 0
        for (index in 0 until count) {
            if (files.padFileAt(index)) continue
            total++
            if (recorded[index] == org.libtorrent4j.Priority.IGNORE) ignored++
            if (recorded[index] == current[index]) continue
            if (sample.size < 12) sample.add("#$index · ${recorded[index].swig()} → ${current[index].swig()}")
            when {
                current[index] == org.libtorrent4j.Priority.IGNORE -> nowSkipped++
                recorded[index] == org.libtorrent4j.Priority.IGNORE -> nowWanted++
                else -> reprioritized++
            }
        }
        val changed = nowSkipped + nowWanted + reprioritized
        return "Saved file priorities · $ignored of $total skipped. " +
            if (changed == 0) "All match current priorities." else
                "Different priorities · $changed of $total.\n" +
                    "Now skipped · $nowSkipped · Now wanted · $nowWanted · Still wanted at a different priority · $reprioritized\n" +
                    "File indices from 0 · saved → live (0 skips, 7 highest)\n" +
                    sample.joinToString("\n") +
                    if (changed > sample.size) "\n${changed - sample.size} more changes" else ""
    }

    private const val UNAVAILABLE = "A complete priority comparison is unavailable. Review current file choices before starting."
}

internal data class LocalPieceDifference(
    val savedOnly: Int, val liveOnly: Int,
    val savedRanges: List<IntRange>, val liveRanges: List<IntRange>
) {
    fun describe() = if (savedOnly == 0 && liveOnly == 0) "Saved and current piece maps match."
        else "Pieces claimed only in saved data · $savedOnly${ranges(savedRanges, savedOnly)}\n" +
            "Pieces held only by the current engine · $liveOnly${ranges(liveRanges, liveOnly)}"

    private fun ranges(sample: List<IntRange>, total: Int): String {
        if (sample.isEmpty()) return ""
        val shown = sample.joinToString { if (it.first == it.last) it.first.toString() else "${it.first}–${it.last}" }
        val more = total - sample.sumOf { it.last - it.first + 1 }
        return "\nPiece indices (from 0) · $shown" + if (more > 0) " · $more more pieces" else ""
    }

    companion object {
        // Bound the report even for a fully fragmented map. Still count every piece.
        private fun MutableList<IntRange>.include(index: Int) {
            val last = lastOrNull()
            if (last != null && last.last + 1 == index) this[lastIndex] = last.first..index
            else if (size < 8) add(index..index)
        }

        fun observe(count: Int, saved: (Int) -> Boolean, live: (Int) -> Boolean): LocalPieceDifference? {
            if (count !in 1..LocalVerifiedPieceMap.MAX_PIECES) return null
            var lost = 0
            var gained = 0
            val savedRanges = mutableListOf<IntRange>()
            val liveRanges = mutableListOf<IntRange>()
            for (index in 0 until count) {
                val before = saved(index)
                val now = live(index)
                if (before && !now) {
                    lost++
                    savedRanges.include(index)
                } else if (!before && now) {
                    gained++
                    liveRanges.include(index)
                }
            }
            return LocalPieceDifference(lost, gained, savedRanges, liveRanges)
        }
    }
}
