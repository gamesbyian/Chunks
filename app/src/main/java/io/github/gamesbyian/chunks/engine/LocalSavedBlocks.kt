package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.swig.add_torrent_params

/** libtorrent writes a full piece mask even for a short tail, then pads the mask to whole bytes.
 * Finished blocks may still include virtual padding. Never translate them to verified payload bytes. */
internal data class LocalSavedBlocks(val pieces: Int, val finished: Int, val blocks: Long) {
    fun describe() = if (pieces == 0) "No unfinished pieces recorded."
        else "Unfinished pieces recorded · $pieces\nSaved block claims · $finished of $blocks in those pieces. " +
            "These may include padding and have not passed a whole-piece check."

    companion object {
        private const val BLOCK = 16384

        fun read(raw: add_torrent_params, total: Long, length: Int, count: Int): LocalSavedBlocks? {
            if (length < BLOCK || length % BLOCK != 0 || count !in 1..LocalVerifiedPieceMap.MAX_PIECES ||
                total <= 0 || (total - 1) / length + 1 != count.toLong()) return null
            val masks = raw.get_unfinished_pieces()
            try {
                if (masks.size > minOf(4096, count)) return null
                val have = raw.get_have_pieces()
                val width = length / BLOCK
                val padded = (width + 7) / 8 * 8
                var blocks = 0L
                var finished = 0
                for ((piece, mask) in masks) {
                    if (piece !in 0 until count || (piece < have.size() && have.get_bit(piece))) return null
                    val bytes = minOf(length.toLong(), total - piece.toLong() * length)
                    val actual = ((bytes + BLOCK - 1) / BLOCK).toInt()
                    if (mask.size() != padded) return null
                    // Only the final piece can have a large gap between its actual and nominal widths.
                    for (index in actual until padded) if (mask.get_bit(index)) return null
                    blocks += actual
                    finished += mask.count()
                }
                return LocalSavedBlocks(masks.size, finished, blocks)
            } finally {
                // SWIG map entries retain native iterators borrowed from this map.
                java.lang.ref.Reference.reachabilityFence(masks)
            }
        }
    }
}
