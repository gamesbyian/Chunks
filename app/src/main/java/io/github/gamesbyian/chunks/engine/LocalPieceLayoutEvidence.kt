package io.github.gamesbyian.chunks.engine

/** Each real file contributes one owner to the pieces it touches. Padding and zero-length
 * files contribute no owner. File selection is independent of the engine's piece priorities. */
internal class LocalPieceLayoutEvidence private constructor(
    private val owners: IntArray,
    private val wanted: IntArray
) {
    fun selected(index: Int): Boolean = wanted[index] > 0
    fun shared(index: Int): Boolean = owners[index] > 1
    fun skippedOnly(index: Int): Boolean = owners[index] > 0 && wanted[index] == 0

    companion object {
        fun from(layout: LocalSharedPieces.Layout, selected: (Int) -> Boolean): LocalPieceLayoutEvidence? {
            val count = layout.fileSizes.size
            val pieces = layout.numPieces
            val pieceLength = layout.pieceLength
            if (count !in 1..20_000 || pieces !in 1..LocalVerifiedPieceMap.MAX_PIECES ||
                pieceLength <= 0 || layout.fileOffsets.size != count || layout.padFiles.size != count) return null
            val owners = IntArray(pieces + 1)
            val wanted = IntArray(pieces + 1)
            var previousEnd = 0L
            for (file in 0 until count) {
                val offset = layout.fileOffsets[file]
                val bytes = layout.fileSizes[file]
                if (offset < previousEnd || bytes < 0 || bytes > Long.MAX_VALUE - offset) return null
                previousEnd = offset + bytes
                if (layout.padFiles[file] || bytes == 0L) continue
                val first = offset / pieceLength
                val last = (previousEnd - 1) / pieceLength
                if (last >= pieces) return null
                owners[first.toInt()]++
                owners[last.toInt() + 1]--
                if (selected(file)) {
                    wanted[first.toInt()]++
                    wanted[last.toInt() + 1]--
                }
            }
            for (piece in 1 until pieces) {
                owners[piece] += owners[piece - 1]
                wanted[piece] += wanted[piece - 1]
            }
            return LocalPieceLayoutEvidence(owners, wanted)
        }
    }
}
