package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.l10n.tr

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
        add(tr("engine.local_recovery_record.saved_resume_data_bytes_full_identity_and",
            "Saved resume data · {savedBytes} bytes · full identity and Place match this registration.",
            savedBytes))
        add(if (claimed == null) tr("engine.local_recovery_record.saved_piece_count_unavailable", "Saved piece count unavailable.") else tr("engine.local_recovery_record.saved_piece_claims_of",
            "Saved piece claims · {claimed} of {totalPieces}",
            claimed, totalPieces))
        add(difference?.describe() ?: tr("engine.local_recovery_record.saved_and_current_piece_maps_could_not",
            "Saved and current piece maps could not be compared."))
        add(partial?.describe() ?: tr("engine.local_recovery_record.unfinished_block_claims_unavailable",
            "Unfinished block claims unavailable."))
        add(when {
            mapped == 0 -> tr("engine.local_recovery_record.recorded_layout_original_file_names", "Recorded layout · original file names")
            pending -> tr("engine.local_recovery_record.recorded_layout_entries_awaiting_verification",
                "Recorded layout · {mapped} entries awaiting verification",
                mapped)
            else -> tr("engine.local_recovery_record.recorded_layout_verified_entries",
                "Recorded layout · {mapped} verified entries",
                mapped)
        })
        add(selection)
        add(rates.describe())
        if (prior) add(tr("engine.local_recovery_record.an_earlier_layout_snapshot_is_retained_check",
            "An earlier layout snapshot is retained. Check file recovery before starting."))
        when (retainedV2) {
            true -> add(tr("engine.local_recovery_record.retained_v2_definition_and_required_piece_layers",
                "Retained v2 definition and required piece layers match the saved identity and layout."))
            false -> add(tr("engine.local_recovery_record.no_separate_v2_definition_found_keep_the",
                "No separate v2 definition found. Keep the original torrent file for recovery."))
            null -> Unit
        }
        add(tr("engine.local_recovery_record.piece_claims_can_change_use_recheck_files",
            "Piece claims can change. Use Recheck files to verify current payload bytes."))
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
                savedShare && liveShare -> tr("engine.local_recovery_record.saved_and_live", "saved and live")
                savedShare -> tr("engine.local_recovery_record.saved_only", "saved only")
                else -> tr("engine.local_recovery_record.live_only", "live only")
            }
            tr("engine.local_recovery_record.share_mode_detected_ignored_files_may_be",
                "Share mode detected ({where}). Ignored files may be temporary. This record cannot prove the original file choices.\n",
                where)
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
        return tr("engine.local_recovery_record.saved_file_priorities_of_skipped",
            "Saved file priorities · {ignored} of {total} skipped. {detail}",
            ignored, total, if (changed == 0) tr("engine.local_recovery_record.all_match_current_priorities", "All match current priorities.") else
                tr("engine.local_recovery_record.different_priorities_of_now_skipped_now_wanted",
                    "Different priorities · {changed} of {total}.\nNow skipped · {nowSkipped} · Now wanted · {nowWanted} · Still " +
                    "wanted at a different priority · {reprioritized}\nFile indices from 0 · saved → live (0 skips, 7 " +
                    "highest)\n{sample}{detail}",
                    changed, total, nowSkipped, nowWanted, reprioritized, sample.joinToString("\n"), if (changed > sample.size) tr("engine.local_recovery_record.more_changes",
                        "\n{changed} more changes",
                        changed - sample.size) else ""))
    }

    private val UNAVAILABLE: String get() = tr("engine.local_recovery_record.a_complete_priority_comparison_is_unavailable_review",
        "A complete priority comparison is unavailable. Review current file choices before starting.")
}

internal data class LocalPieceDifference(
    val savedOnly: Int, val liveOnly: Int,
    val savedRanges: List<IntRange>, val liveRanges: List<IntRange>,
    val affectedFiles: String? = null
) {
    fun describe() = if (savedOnly == 0 && liveOnly == 0) tr("engine.local_recovery_record.saved_and_current_piece_maps_match",
        "Saved and current piece maps match.")
        else tr("engine.local_recovery_record.pieces_claimed_only_in_saved_data_pieces",
            "Pieces claimed only in saved data · {savedOnly}{ranges}\nPieces held only by the current engine · " +
            "{liveOnly}{ranges2}{affectedFiles}",
            savedOnly, ranges(savedRanges, savedOnly), liveOnly, ranges(liveRanges, liveOnly), affectedFiles?.let { "\n$it" }.orEmpty())

    private fun ranges(sample: List<IntRange>, total: Int): String {
        if (sample.isEmpty()) return ""
        val shown = sample.joinToString { if (it.first == it.last) it.first.toString() else "${it.first}–${it.last}" }
        val more = total - sample.sumOf { it.last - it.first + 1 }
        return tr("engine.local_recovery_record.piece_indices_from_0",
            "\nPiece indices (from 0) · {shown}{detail}",
            shown, if (more > 0) tr("engine.local_recovery_record.more_pieces",
            " · {more} more pieces",
            more) else "")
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
                if (lines.size < 8) lines += tr("engine.local_recovery_record.index_saved_only_current_only",
                    "Index {file} · {before} saved only · {now} current only",
                    file, before, now)
            }
            if (end <= (changes.size - 1) * width) return null
            return buildList {
                add(tr("engine.local_recovery_record.payload_bytes_in_differing_piece_claims_saved",
                    "Payload bytes in differing piece claims · {saved} saved only · {live} current only",
                    saved, live))
                add(tr("engine.local_recovery_record.affected_files_native_indices_from_0_excluding",
                    "Affected files · {affected} · Native indices from 0, excluding padding",
                    affected))
                addAll(lines)
                if (affected > lines.size) add(tr("engine.local_recovery_record.more_affected_files",
                    "{affected} more affected files",
                    affected - lines.size))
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
