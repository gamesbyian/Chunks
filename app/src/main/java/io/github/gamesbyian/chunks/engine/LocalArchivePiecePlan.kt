package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.rpc.TorrentV2Definition

/** Whole piece ranges, including unrelated v1 boundary bytes. No native
 * handles, filesystem operations, destination authority or decoder. */
internal data class LocalArchivePiecePlan(
    val selected: List<LocalTransferFile>,
    val pieces: List<Piece>,
    val definition: TorrentV2Definition? = null
) {
    data class Span(val file: LocalTransferFile, val offset: Long)
    data class Slice(val file: LocalTransferFile, val offset: Long, val length: Int)
    data class Piece(val index: Int, val sha1: String?, val slices: List<Slice>, val member: Int? = null)

    // Each observation independently authenticates the layer bytes against this info dictionary.
    fun sameLayout(other: LocalArchivePiecePlan?) = other != null &&
        definition?.identity == other.definition?.identity && selected == other.selected && pieces == other.pieces

    enum class CaptureBudget(val selectedBytes: Long, val checkedBytes: Long, val pieces: Int,
                             val maxPieceBytes: Int = MAX_INPUT_BYTES) {
        MEMORY(8L * 1024 * 1024, 16L * 1024 * 1024, 1024),
        DISK(128L * 1024 * 1024, 256L * 1024 * 1024, 16_384),
        // Completed volumes verified in place (no copy) and streamed; output is capped separately.
        PINNED(64L * 1024 * 1024 * 1024, 72L * 1024 * 1024 * 1024, 1 shl 18, 64 * 1024 * 1024),
    }

    companion object {
        const val MAX_INPUT_BYTES = 8 * 1024 * 1024
        const val MAX_SELECTED = 256
        private val sha1Pattern = Regex("[0-9a-f]{40}")

        /** Aligned native files after LocalResumeIdentity verifies every path, offset and root. */
        fun fromDefinition(selected: List<LocalTransferFile>, roster: List<LocalTransferFile>,
                           definition: TorrentV2Definition, budget: CaptureBudget,
                           verified: (Int) -> Boolean): LocalArchivePiecePlan? {
            if (definition.pieceLength !in 1L..budget.maxPieceBytes.toLong() ||
                selected.size !in 1..MAX_SELECTED || roster.size != definition.files.size ||
                selected.distinctBy { it.index }.size != selected.size ||
                selected.any { !it.wanted || it.priority == 0 || it.doneBytes != it.sizeBytes ||
                    it.sizeBytes !in 1L..budget.selectedBytes } ||
                selected.sumOf { it.sizeBytes } > budget.selectedBytes) return null
            val pieces = mutableListOf<Piece>()
            val members = roster.withIndex().associate { it.value.index to it.index }
            if (members.size != roster.size) return null
            for (file in selected) {
                val index = members[file.index] ?: return null
                val declared = definition.files[index]
                if (file != roster[index] || file.path != definition.declaredBackingPath(declared) ||
                    file.sizeBytes != declared.length || declared.offset % definition.pieceLength != 0L) return null
                var offset = 0L
                while (offset < file.sizeBytes) {
                    if (pieces.size >= budget.pieces) return null
                    val proof = definition.piece(index, offset / definition.pieceLength) ?: return null
                    val native = (declared.offset + offset) / definition.pieceLength
                    if (proof.offsetInFile != offset || native !in 0L..Int.MAX_VALUE.toLong() ||
                        !verified(native.toInt())) return null
                    pieces += Piece(native.toInt(), null, listOf(Slice(file, offset, proof.length)), index)
                    offset += proof.length
                }
            }
            return LocalArchivePiecePlan(selected.toList(), pieces, definition)
        }

        fun build(selected: List<LocalTransferFile>, layout: List<Span>, total: Long,
                  pieceLength: Int, pieceCount: Int,
                  budget: CaptureBudget = CaptureBudget.MEMORY,
                  verifiedHash: (Int) -> String?): LocalArchivePiecePlan? {
            if (selected.size !in 1..MAX_SELECTED || layout.size !in 1..io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.MAX_FILES ||
                total <= 0 || pieceLength !in 1..budget.maxPieceBytes ||
                pieceCount <= 0 || (total - 1) / pieceLength + 1 != pieceCount.toLong() ||
                selected.any { !it.wanted || it.sizeBytes !in 1L..budget.selectedBytes ||
                    it.doneBytes != it.sizeBytes } ||
                selected.sumOf { it.sizeBytes } > budget.selectedBytes ||
                selected.distinctBy { it.index }.size != selected.size) return null
            var cursor = 0L
            val byIndex = HashMap<Int, Span>()
            val paths = HashSet<String>()
            for (span in layout) {
                val (file, offset) = span
                if (file.sizeBytes < 0 || offset != cursor || file.sizeBytes > total - cursor ||
                    byIndex.put(file.index, span) != null || !paths.add(file.path)) return null
                cursor += file.sizeBytes
            }
            if (cursor != total) return null
            val ranges = ArrayList<IntRange>(selected.size)
            for (file in selected) {
                val span = byIndex[file.index] ?: return null
                if (span.file.copy(doneBytes = file.doneBytes) != file) return null
                val first = (span.offset / pieceLength).toInt()
                val last = ((span.offset + file.sizeBytes - 1) / pieceLength).toInt()
                ranges += first..last
            }

            // Selected files may share a boundary piece. Sort at most one range
            // per member and trim overlap before collecting any native proof.
            ranges.sortBy { it.first }
            val disjoint = ArrayList<IntRange>(ranges.size)
            var lastIncluded = -1
            var plannedPieces = 0
            for (range in ranges) {
                val first = maxOf(range.first, lastIncluded + 1)
                if (first > range.last) continue
                val count = range.last - first + 1
                if (count > budget.pieces - plannedPieces) return null
                plannedPieces += count
                lastIncluded = range.last
                disjoint += first..lastIncluded
            }
            var readBytes = 0L
            var layoutIndex = 0
            val pieces = ArrayList<Piece>(plannedPieces)
            for (range in disjoint) for (index in range) {
                val start = index.toLong() * pieceLength
                val length = minOf(pieceLength.toLong(), total - start)
                val end = start + length
                readBytes += length
                if (readBytes > budget.checkedBytes) return null
                while (layoutIndex < layout.size &&
                    layout[layoutIndex].offset + layout[layoutIndex].file.sizeBytes <= start) layoutIndex++
                var scan = layoutIndex
                var covered = 0L
                val slices = mutableListOf<Slice>()
                while (scan < layout.size && layout[scan].offset < end) {
                    val span = layout[scan++]
                    val from = maxOf(start, span.offset)
                    val until = minOf(end, span.offset + span.file.sizeBytes)
                    if (until <= from) continue
                    if (!span.file.wanted) return null
                    slices += Slice(span.file, from - span.offset, (until - from).toInt())
                    covered += until - from
                }
                if (covered != length) return null
                val hash = verifiedHash(index)?.takeIf(sha1Pattern::matches) ?: return null
                pieces += Piece(index, hash, slices)
            }
            return LocalArchivePiecePlan(selected.toList(), pieces)
        }
    }
}
