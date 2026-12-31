package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.bitfield
import io.github.gamesbyian.chunks.l10n.tr

/** libtorrent writes a full piece mask even for a short tail, then pads the mask to whole bytes.
 * Finished blocks may still include virtual padding. Never translate them to verified payload bytes. */
internal data class LocalSavedBlocks(val pieces: Int, val finished: Int, val blocks: Long,
                                     val payload: String? = null) {
    fun describe() = if (pieces == 0) tr("engine.local_saved_blocks.no_unfinished_pieces_recorded", "No unfinished pieces recorded.")
        else tr("engine.local_saved_blocks.unfinished_pieces_recorded_saved_block_claims_of",
            "Unfinished pieces recorded · {pieces}\nSaved block claims · {finished} of {blocks} in those pieces. These may include " +
            "padding and have not passed a whole-piece check.{payload}",
            pieces, finished, blocks, payload?.let { "\n$it" }.orEmpty())

    companion object {
        private const val BLOCK = 16384

        fun read(raw: add_torrent_params, have: bitfield, total: Long, length: Int, count: Int,
                 layout: (() -> LocalSharedPieces.Layout?)? = null): LocalSavedBlocks? {
            if (length < BLOCK || length % BLOCK != 0 || count !in 1..LocalVerifiedPieceMap.MAX_PIECES ||
                total <= 0 || (total - 1) / length + 1 != count.toLong()) return null
            val masks = raw.get_unfinished_pieces()
            try {
                val pieces = masks.size
                if (pieces == 0) return LocalSavedBlocks(0, 0, 0L)
                if (pieces > minOf(4096, count)) return null
                val haveWidth = have.size()
                val width = length / BLOCK
                val padded = (width + 7) / 8 * 8
                var blocks = 0L
                var finished = 0
                // Bound JNI bit lookups separately from the aggregate counts.
                var offsets = if (layout != null) mutableListOf<Long>() else null
                for ((piece, mask) in masks) {
                    try {
                        if (piece !in 0 until count || (piece < haveWidth && have.get_bit(piece))) return null
                        val bytes = minOf(length.toLong(), total - piece.toLong() * length)
                        val actual = ((bytes + BLOCK - 1) / BLOCK).toInt()
                        if (mask.size() != padded) return null
                        // Only the final piece can have a large gap between its actual and nominal widths.
                        for (index in actual until padded) if (mask.get_bit(index)) return null
                        blocks += actual
                        finished += mask.count()
                        if (blocks > 65_536) offsets = null
                        offsets?.let { starts ->
                            for (index in 0 until actual) if (mask.get_bit(index))
                                starts += piece.toLong() * length + index.toLong() * BLOCK
                        }
                    } finally {
                        mask.delete()
                    }
                }
                val impact = offsets?.takeIf { it.isNotEmpty() && it.size == finished }?.let { starts ->
                    layout?.invoke()?.takeIf { it.pieceLength == length.toLong() && it.numPieces == count }
                        ?.let { payloadImpact(it, total, starts.sorted()) }
                }
                return LocalSavedBlocks(pieces, finished, blocks, impact)
            } finally {
                // All map entries are borrowed; their bitfield values were copied and released.
                masks.delete()
            }
        }

        /** Ordered intervals may cross several files. Count each physical payload range once,
         * even when an intervening file is virtual padding or the tail is a single byte. */
        private fun payloadImpact(layout: LocalSharedPieces.Layout, total: Long, starts: List<Long>): String? {
            val count = layout.fileSizes.size
            if (count !in 1..20_000 || layout.fileOffsets.size != count || layout.padFiles.size != count) return null
            var end = 0L
            var block = 0
            var affected = 0
            var claimed = 0L
            val examples = mutableListOf<String>()
            for (index in 0 until count) {
                val start = layout.fileOffsets[index]
                val size = layout.fileSizes[index]
                if (start != end || size !in 0..(total - start)) return null
                end = start + size
                if (size == 0L || layout.padFiles[index]) continue
                var bytes = 0L
                while (block < starts.size && starts[block] < end) {
                    val from = starts[block]
                    val to = minOf(total, from + BLOCK)
                    bytes += (minOf(end, to) - maxOf(start, from)).coerceAtLeast(0)
                    if (to > end) break
                    block++
                }
                if (bytes == 0L) continue
                claimed += bytes
                affected++
                if (examples.size < 8) examples += tr("engine.local_saved_blocks.index_bytes",
                    "Index {index} · {bytes} bytes",
                    index, bytes)
            }
            if (end != total) return null
            return buildList {
                add(tr("engine.local_saved_blocks.unverified_payload_in_saved_blocks_bytes_across",
                    "Unverified payload in saved blocks · {claimed} bytes across {affected} files, excluding padding",
                    claimed, affected))
                addAll(examples)
                if (affected > examples.size) add(tr("engine.local_saved_blocks.more_files",
                    "{affected} more files",
                    affected - examples.size))
            }.joinToString("\n")
        }
    }
}
