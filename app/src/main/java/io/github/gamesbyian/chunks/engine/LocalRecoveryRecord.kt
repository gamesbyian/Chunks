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
        val savedShare = saved.flags.hasNativeFlag(share)
        // The default status cache can outlive entry or exit from share mode.
        val liveShare = live.withBasicNativeStatus { it.runFlags().shareMode }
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
    val savedRanges: List<IntRange>, val liveRanges: List<IntRange>,
    val affectedFiles: String? = null
) {
    fun describe() = if (savedOnly == 0 && liveOnly == 0) "Saved and current piece maps match."
        else "Pieces claimed only in saved data · $savedOnly${ranges(savedRanges, savedOnly)}\n" +
            "Pieces held only by the current engine · $liveOnly${ranges(liveRanges, liveOnly)}" +
                affectedFiles?.let { "\n$it" }.orEmpty()

    private fun ranges(sample: List<IntRange>, total: Int): String {
        if (sample.isEmpty()) return ""
        val shown = sample.joinToString { if (it.first == it.last) it.first.toString() else "${it.first}–${it.last}" }
        val more = total - sample.sumOf { it.last - it.first + 1 }
        return "\nPiece indices (from 0) · $shown" + if (more > 0) " · $more more pieces" else ""
    }

    companion object {
        // Retain the first eight ranges and keep extending the last one if it is still contiguous.
        private class RangeSample {
            private var endpoints: IntArray? = null
            private var used = 0

            fun include(index: Int) {
                val points = endpoints ?: IntArray(16).also { endpoints = it }
                if (used > 0 && points[used - 1] + 1 == index) points[used - 1] = index
                else if (used < points.size) {
                    points[used++] = index
                    points[used++] = index
                }
            }

            fun ranges(): List<IntRange> {
                val points = endpoints ?: return emptyList()
                return List(used / 2) { points[it * 2]..points[it * 2 + 1] }
            }
        }

        fun observe(count: Int, saved: (Int) -> Boolean, live: (Int) -> Boolean,
                    layout: (() -> LocalSharedPieces.Layout?)? = null): LocalPieceDifference? {
            if (count !in 1..LocalVerifiedPieceMap.MAX_PIECES) return null
            var changes: ByteArray? = null
            var lost = 0
            var gained = 0
            val savedRanges = RangeSample()
            val liveRanges = RangeSample()
            for (index in 0 until count) {
                val before = saved(index)
                if (before == live(index)) continue
                if (layout != null) {
                    val changed = changes ?: ByteArray(count).also { changes = it }
                    changed[index] = if (before) 1 else 2
                }
                if (before) {
                    lost++
                    savedRanges.include(index)
                } else {
                    gained++
                    liveRanges.include(index)
                }
            }
            val impact = changes?.let { changed -> layout?.invoke()?.let { fileImpact(it, changed) } }
            return LocalPieceDifference(lost, gained, savedRanges.ranges(), liveRanges.ranges(), impact)
        }

        /** Intersect changed pieces with nonoverlapping native files. Shared pieces
         * contribute only their actual overlap. No file names or payload reads. */
        private fun fileImpact(layout: LocalSharedPieces.Layout, changes: ByteArray): String? {
            val width = layout.pieceLength
            val count = layout.fileSizes.size
            if (count !in 1..20_000 || layout.fileOffsets.size != count || layout.padFiles.size != count ||
                layout.numPieces != changes.size || width !in 1L..Int.MAX_VALUE.toLong()) return null
            var end = 0L
            var affected = 0
            var saved = 0L
            var live = 0L
            val lines = mutableListOf<String>()
            for (file in 0 until count) {
                val start = layout.fileOffsets[file]
                val bytes = layout.fileSizes[file]
                if (start != end || bytes !in 0L..(width * changes.size - start)) return null
                end = start + bytes
                if (layout.padFiles[file] || bytes == 0L) continue
                var before = 0L
                var now = 0L
                for (piece in (start / width).toInt()..((end - 1) / width).toInt()) {
                    val overlap = minOf(end, (piece + 1) * width) - maxOf(start, piece * width)
                    when (changes[piece].toInt()) {
                        1 -> before += overlap
                        2 -> now += overlap
                    }
                }
                if (before + now == 0L) continue
                affected++
                saved += before
                live += now
                if (lines.size < 8) lines += "Index $file · $before saved only · $now current only"
            }
            if (end <= (changes.size - 1) * width) return null
            return buildList {
                add("Payload bytes in differing piece claims · $saved saved only · $live current only")
                add("Affected files · $affected · Native indices from 0, excluding padding")
                addAll(lines)
                if (affected > lines.size) add("${affected - lines.size} more affected files")
            }.joinToString("\n")
        }
    }
}

/** A decoded resume mask can include the unused low bits of its final byte.
 * Only the declared piece count or that exact zero-padded width is meaningful. */
internal fun savedPieceWidth(count: Int, width: Int, claimed: (Int) -> Boolean): Boolean {
    if (count <= 0 || width < count) return false
    if (width == count) return true
    if (width.toLong() != (count.toLong() + 7) / 8 * 8) return false
    return (count until width).none(claimed)
}
