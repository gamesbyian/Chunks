package io.github.gamesbyian.chunks.engine

import java.util.BitSet

/** Each real file contributes one owner to the pieces it touches. Padding and zero-length
 * files contribute no owner. File selection is independent of the engine's piece priorities. */
internal class LocalPieceLayoutEvidence private constructor(
    private val sharedPieces: BitSet,
    private val payload: LongArray,
    private val selectedPayload: LongArray
) {
    val size get() = payload.size
    fun payloadBytes(index: Int) = payload[index]
    fun selectedBytes(index: Int) = selectedPayload[index]
    fun selected(index: Int): Boolean = selectedPayload[index] > 0
    fun shared(index: Int): Boolean = sharedPieces[index]
    fun skippedOnly(index: Int): Boolean = payload[index] > 0 && selectedPayload[index] == 0L

    companion object {
        fun from(layout: LocalSharedPieces.Layout, selected: (Int) -> Boolean): LocalPieceLayoutEvidence? {
            val count = layout.fileSizes.size
            val pieces = layout.numPieces
            val pieceLength = layout.pieceLength
            if (count !in 1..20_000 || pieces !in 1..LocalVerifiedPieceMap.MAX_PIECES ||
                pieceLength <= 0 || layout.fileOffsets.size != count || layout.padFiles.size != count) return null
            val shared = BitSet(pieces)
            val payload = LongArray(pieces)
            val hasSkippedPayload = (0 until count).any { !layout.padFiles[it] && layout.fileSizes[it] > 0 && !selected(it) }
            // The ordinary all-wanted layout uses the same bytes for both facts.
            val selectedPayload = if (hasSkippedPayload) LongArray(pieces) else payload
            var previousEnd = 0L
            var previousPayloadPiece = -1L
            for (file in 0 until count) {
                val offset = layout.fileOffsets[file]
                val bytes = layout.fileSizes[file]
                if (offset < previousEnd || bytes < 0 || bytes > Long.MAX_VALUE - offset) return null
                previousEnd = offset + bytes
                if (layout.padFiles[file] || bytes == 0L) continue
                val first = offset / pieceLength
                val last = (previousEnd - 1) / pieceLength
                if (last >= pieces) return null
                // Ordered, disjoint real files can share only the previous file's final piece.
                if (first == previousPayloadPiece) shared.set(first.toInt())
                previousPayloadPiece = last
                val include = hasSkippedPayload && selected(file)
                // Nonoverlapping files touch at most file count + piece count spans.
                // Count only real bytes, even at a shared boundary or a padded v2 tail.
                var remaining = bytes
                var room = pieceLength - offset % pieceLength
                for (piece in first.toInt()..last.toInt()) {
                    val contribution = minOf(remaining, room)
                    payload[piece] += contribution
                    if (include) selectedPayload[piece] += contribution
                    remaining -= contribution
                    room = pieceLength
                }
            }
            return LocalPieceLayoutEvidence(shared, payload, selectedPayload)
        }
    }
}
