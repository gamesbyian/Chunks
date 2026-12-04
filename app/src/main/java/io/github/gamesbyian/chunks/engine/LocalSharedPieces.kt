package io.github.gamesbyian.chunks.engine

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

    /**
     * One real file's shared pieces. [withSelected] counts its pieces that also hold part
     * of a selected file; [skippedNeighbours] are skipped files it shares a piece with;
     * [waitingOnShared] is the number of missing pieces when every one of them is shared
     * with another file (0 otherwise).
     */
    data class Note(val withSelected: Int, val skippedNeighbours: List<Int>, val waitingOnShared: Int, val neighbours: List<Int>)

    fun notes(layout: Layout, wanted: (Int) -> Boolean, have: (Int) -> Boolean): Map<Int, Note> {
        val count = layout.fileSizes.size
        if (layout.pieceLength <= 0 || layout.numPieces <= 0 || layout.fileOffsets.size != count || layout.padFiles.size != count) return emptyMap()
        val real = (0 until count).filter { !layout.padFiles[it] && layout.fileSizes[it] > 0 }
        fun first(i: Int) = (layout.fileOffsets[i] / layout.pieceLength).toInt()
        fun last(i: Int) = ((layout.fileOffsets[i] + layout.fileSizes[i] - 1) / layout.pieceLength).toInt()
        // Files sharing each piece; only first and last pieces of a file can be shared.
        val byPiece = HashMap<Int, MutableList<Int>>()
        for (i in real) { byPiece.getOrPut(first(i)) { ArrayList() } += i; if (last(i) != first(i)) byPiece.getOrPut(last(i)) { ArrayList() } += i }
        val result = LinkedHashMap<Int, Note>()
        for (i in real) {
            val edges = listOf(first(i), last(i)).distinct()
            val others = edges.associateWith { p -> byPiece[p].orEmpty().filter { it != i } }
            val neighbours = others.values.flatten().distinct()
            if (neighbours.isEmpty()) continue
            val withSelected = edges.count { p -> others.getValue(p).any(wanted) }
            val skipped = neighbours.filter { !wanted(it) }
            var waiting = 0
            if (wanted(i)) {
                var unsharedMissing = false
                for (p in first(i)..last(i)) {
                    if (p >= layout.numPieces) { unsharedMissing = true; break }
                    if (have(p)) continue
                    if (others[p].isNullOrEmpty()) { unsharedMissing = true; break }
                    waiting++
                }
                if (unsharedMissing) waiting = 0
            }
            result[i] = Note(withSelected, skipped, waiting, neighbours)
        }
        return result
    }

    /** Plain words for one file's row, or null when nothing is worth saying. [name] gives a file's display name. */
    fun describe(note: Note, selected: Boolean, name: (Int) -> String): String? = when {
        !selected && note.withSelected > 0 ->
            "Shares ${pieces(note.withSelected)} with a selected file, so that part of it is downloaded too."
        selected && note.waitingOnShared > 0 ->
            "Waiting only on ${pieces(note.waitingOnShared)} it shares with ${note.neighbours.joinToString { name(it) }}."
        selected && note.skippedNeighbours.isNotEmpty() ->
            "Shares a piece with skipped ${note.skippedNeighbours.joinToString { name(it) }}, so a little of it is downloaded too."
        else -> null
    }

    private fun pieces(n: Int) = if (n == 1) "1 piece" else "$n pieces"
}
