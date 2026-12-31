package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.l10n.tr

/**
 * F03.14: a v1 piece can hold the end of one file and the start of the next. libtorrent
 * downloads and verifies whole pieces, so a selected file's boundary piece also brings
 * part of a skipped neighbour, and a file can be all but done while it waits on a piece
 * it shares. This is a pure reading of the torrent's own layout and the verified-piece
 * bitfield; it never changes a priority, and a padded (file-aligned) torrent shares none.
 */
internal object LocalSharedPieces {
    class Layout(
        val pieceLength: Long,
        val numPieces: Int,
        val fileOffsets: LongArray,
        val fileSizes: LongArray,
        val padFiles: BooleanArray
    )

    /** The same piece can be shared by many tiny files. Keep its membership and observed bit once. */
    internal class Boundary(private val piece: Int) {
        val files = ArrayList<Int>()
        val skipped = ArrayList<Int>()
        private var verified: Boolean? = null

        fun hasSelectedNeighbour(selected: Boolean): Boolean =
            files.size - skipped.size > if (selected) 1 else 0

        fun have(read: (Int) -> Boolean): Boolean =
            verified ?: read(piece).also { verified = it }
    }

    /** Counts are settled on the worker. Only a visible file's note expands the neighbour names. */
    class Note internal constructor(
        val withSelected: Int,
        val waitingOnShared: Int,
        private val file: Int,
        private val first: Boundary?,
        private val last: Boundary?
    ) {
        val skippedNeighbours get() = neighbours { it.skipped }
        val neighbours get() = neighbours { it.files }

        private fun neighbours(indices: (Boundary) -> List<Int>): Sequence<Int> =
            sequenceOf(first, last).filterNotNull().flatMap { indices(it).asSequence() }.filter { it != file }
    }

    fun notes(layout: Layout, wanted: (Int) -> Boolean, have: (Int) -> Boolean): Map<Int, Note> {
        val count = layout.fileSizes.size
        val length = layout.pieceLength
        if (length <= 0 || layout.numPieces <= 0 || layout.fileOffsets.size != count || layout.padFiles.size != count)
            return emptyMap()
        val boundaries = HashMap<Int, Boundary>()
        val firstPieces = IntArray(count) { -1 }
        val lastPieces = IntArray(count)
        val selected = BooleanArray(count)
        var previousEnd = 0L
        for (file in 0 until count) {
            val offset = layout.fileOffsets[file]
            val bytes = layout.fileSizes[file]
            if (offset < previousEnd || bytes < 0 || bytes > Long.MAX_VALUE - offset) return emptyMap()
            previousEnd = offset + bytes
            if (layout.padFiles[file] || bytes == 0L) continue
            val first = (offset / length).toInt()
            val last = (previousEnd - 1) / length
            if (last >= layout.numPieces) return emptyMap()
            val wantedFile = wanted(file)
            firstPieces[file] = first
            lastPieces[file] = last.toInt()
            selected[file] = wantedFile
            fun add(piece: Int) {
                val boundary = boundaries.getOrPut(piece) { Boundary(piece) }
                boundary.files += file
                if (!wantedFile) boundary.skipped += file
            }
            add(first)
            if (first != lastPieces[file]) add(lastPieces[file])
        }
        val result = LinkedHashMap<Int, Note>()
        for (file in 0 until count) {
            val first = firstPieces[file]
            if (first < 0) continue
            val last = lastPieces[file]
            val left = boundaries[first]?.takeIf { it.files.size > 1 }
            val right = if (first == last) null else boundaries[last]?.takeIf { it.files.size > 1 }
            if (left == null && right == null) continue
            // Files do not overlap. Only this file can occupy both of its distinct boundary groups.
            val wantedFile = selected[file]
            var withSelected = 0
            if (left?.hasSelectedNeighbour(wantedFile) == true) withSelected++
            if (right?.hasSelectedNeighbour(wantedFile) == true) withSelected++
            var waiting = 0
            if (wantedFile) for (piece in first..last) {
                val boundary = when (piece) {
                    first -> left
                    last -> right
                    else -> null
                }
                if (boundary?.have(have) ?: have(piece)) continue
                if (boundary == null) {
                    waiting = 0
                    break
                }
                waiting++
            }
            result[file] = Note(withSelected, waiting, file, left, right)
        }
        return result
    }

    /** Plain words for one file's row, or null when nothing is worth saying. [name] gives a file's display name. */
    fun describe(note: Note, selected: Boolean, name: (Int) -> String): String? = when {
        !selected && note.withSelected > 0 ->
            tr("engine.local_shared_pieces.shares_with_a_selected_file_so_that",
                "Shares {pieces} with a selected file, so that part of it is downloaded too.",
                pieces(note.withSelected))
        selected && note.waitingOnShared > 0 ->
            tr("engine.local_shared_pieces.waiting_only_on_it_shares_with",
                "Waiting only on {pieces} it shares with {neighbours}.",
                pieces(note.waitingOnShared), note.neighbours.joinToString { name(it) })
        selected && note.skippedNeighbours.any() ->
            tr("engine.local_shared_pieces.shares_a_piece_with_skipped_so_a",
                "Shares a piece with skipped {skippedNeighbours}, so a little of it is downloaded too.",
                note.skippedNeighbours.joinToString { name(it) })
        else -> null
    }

    private fun pieces(n: Int) = if (n == 1) "1 piece" else tr("engine.local_shared_pieces.pieces", "{n} pieces", n)
}
