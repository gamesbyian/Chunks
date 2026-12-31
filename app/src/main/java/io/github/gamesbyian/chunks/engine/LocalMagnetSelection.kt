package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.l10n.tr

internal class LocalPendingRequest(val v1: String, val proposedV2: String?, val indices: String?,
                                   val startRequested: Boolean)

internal object LocalMagnetSelection {
    fun describe(bits: java.util.BitSet, maxRanges: Int = Int.MAX_VALUE): String? {
        if (bits.isEmpty) return null
        val ranges = mutableListOf<String>()
        var first = bits.nextSetBit(0)
        while (first >= 0) {
            if (ranges.size >= maxRanges) {
                ranges += tr("engine.local_magnet_selection.and_more", "and more")
                break
            }
            val end = bits.nextClearBit(first)
            ranges += if (end == first + 1) first.toString() else "$first-${end - 1}"
            first = bits.nextSetBit(end)
        }
        return ranges.joinToString(", ")
    }

    /** Indices are native, before hiding virtual padding in the file picker. */
    fun mismatch(selected: java.util.BitSet, wanted: BooleanArray, restored: Boolean = false): String {
        val missing = selected.clone() as java.util.BitSet
        missing.clear(0, wanted.size)
        val padding = java.util.BitSet()
        for (index in wanted.indices) if (selected[index] && !wanted[index]) padding.set(index)
        return buildList {
            add(tr("engine.local_magnet_selection.payload_start_held", "Payload Start held."))
            if (wanted.none { it }) add(tr("engine.local_magnet_selection.no_requested_file_matched_starting_now_could",
                "No requested file matched. Starting now could download all files."))
            else add(tr("engine.local_magnet_selection.matched_of_requested_indices",
                "Matched {wantedCount} of {cardinality} requested indices.",
                wanted.count { it }, selected.cardinality()))
            describe(missing, 8)?.let { add(tr("engine.local_magnet_selection.missing_indices", "Missing indices · {value}.", it)) }
            describe(padding, 8)?.let { add(tr("engine.local_magnet_selection.padding_indices", "Padding indices · {value}.", it)) }
            add(if (restored) tr("engine.local_magnet_selection.review_files_in_details_before_starting",
                "Review files in Details before starting.") else tr("engine.local_magnet_selection.review_file_choices_in_details_before_starting",
                "Review file choices in Details before starting."))
        }.joinToString(" ")
    }

    val PROBLEM: String get() = tr("engine.local_magnet_selection.check_the_magnets_file_selection_use_one",
        "Check the magnet’s file selection. Use one valid list of file numbers or ranges.")

    /**
     * Empty means no selection. Null means the supplied selection cannot be honored.
     * Store even overlapping ranges in at most one million bits until metadata arrives.
     */
    fun parse(magnet: String): java.util.BitSet? {
        if (!magnet.startsWith("magnet:?", ignoreCase = true) || magnet.length > 8192) return null
        val value = try {
            val fields = magnet.substringAfter('?').split('&').filter {
                java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8").equals("so", true)
            }
            if (fields.isEmpty()) return java.util.BitSet()
            val field = fields.singleOrNull() ?: return null
            java.net.URLDecoder.decode(field.substringAfter('=', "").replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) { return null }
        return ranges(value, interactive = false)
    }

    /** A Local file picker must be able to show every proposed index without ambiguity. */
    fun forPicker(value: String): Set<Int>? {
        val bits = ranges(value, interactive = true) ?: return null
        val result = linkedSetOf<Int>()
        var index = bits.nextSetBit(0)
        while (index >= 0) {
            result += index
            index = bits.nextSetBit(index + 1)
        }
        return result
    }

    // Neighbouring input ranges may have coalesced beyond the per-item Add limit.
    // Only accept our canonical rendering. These indices explain a hold, never apply priorities.
    fun restoredRanges(text: String): java.util.BitSet? =
        ranges(text, interactive = false, coalesced = true)?.takeIf { describe(it) == text }

    private fun ranges(value: String, interactive: Boolean, coalesced: Boolean = false): java.util.BitSet? {
        val selected = java.util.BitSet()
        val items = value.split(',')
        if (items.size > 256) return null
        val digits = if (interactive) 4 else 6
        val range = Regex("([0-9]{1,$digits})(?:-([0-9]{1,$digits}))?")
        for (item in items) {
            val match = range.matchEntire(if (interactive) item else item.trim()) ?: return null
            val first = match.groupValues[1].toInt()
            val last = match.groupValues[2].takeIf { it.isNotEmpty() }?.toInt() ?: first
            if (last < first || !coalesced && last - first > 100_000) return null
            if (interactive && (selected.nextSetBit(first) in first..last ||
                    selected.cardinality() + last - first + 1 > 300)) return null
            selected.set(first, last + 1)
        }
        return selected
    }
}
