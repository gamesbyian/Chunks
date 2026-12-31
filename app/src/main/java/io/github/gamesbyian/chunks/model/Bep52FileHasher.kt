package io.github.gamesbyian.chunks.model

import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/**
 * BEP 52 Merkle hashing of one file, streamed: SHA-256 leaves of 16 KiB blocks (the last
 * block hashed as it is), one piece-layer hash per piece over its leaves padded with zero
 * hashes, and the pieces root over the piece layer padded with zero-subtree hashes. A file
 * no longer than a piece has its root over its own leaves and no piece-layer entry.
 */
internal class Bep52FileHasher(private val pieceLength: Int) {
    private val sha = MessageDigest.getInstance("SHA-256")
    private val blocksPerPiece = pieceLength / BLOCK
    private var inBlock = 0
    private var length = 0L
    private val leaves = ArrayList<ByteArray>()
    private val pieceHashes = ArrayList<ByteArray>()

    fun update(buffer: ByteArray, count: Int, start: Int = 0) {
        require(start >= 0 && count >= 0 && start <= buffer.size - count)
        val end = start + count
        var offset = start
        while (offset < end) {
            val take = minOf(end - offset, BLOCK - inBlock)
            sha.update(buffer, offset, take)
            inBlock += take; offset += take; length += take
            if (inBlock == BLOCK) endBlock()
        }
    }

    private fun endBlock() {
        leaves += sha.digest()
        inBlock = 0
        if (leaves.size == blocksPerPiece) { pieceHashes += merkle(leaves, blocksPerPiece, ZERO); leaves.clear() }
    }

    /** The pieces root and (for a file longer than a piece) its piece layer; null for an empty file. */
    fun finish(expectedLength: Long): Pair<ByteArray, ByteArray?>? {
        check(expectedLength == length) { tr("model.bep52_file_hasher.v2_hashing_saw_a_different_file_length",
            "v2 hashing saw a different file length") }
        if (inBlock > 0) endBlock()
        if (length == 0L) return null
        if (length <= pieceLength) {
            val only = pieceHashes.singleOrNull() ?: merkle(leaves, powerOfTwo(leaves.size), ZERO)
            return only to null
        }
        if (leaves.isNotEmpty()) { pieceHashes += merkle(leaves, blocksPerPiece, ZERO); leaves.clear() }
        val pad = merkle(emptyList(), blocksPerPiece, ZERO)
        val layer = ByteArray(pieceHashes.size * ZERO.size)
        pieceHashes.forEachIndexed { index, piece -> piece.copyInto(layer, index * ZERO.size) }
        return merkle(pieceHashes, powerOfTwo(pieceHashes.size), pad) to layer
    }

    private companion object {
        const val BLOCK = 16 * 1024
        val ZERO = ByteArray(32)
        fun powerOfTwo(n: Int): Int { var p = 1; while (p < n) p *= 2; return p }
        fun merkle(nodes: List<ByteArray>, width: Int, pad: ByteArray): ByteArray {
            var level = List(width) { nodes.getOrElse(it) { pad } }
            val sha = MessageDigest.getInstance("SHA-256")
            while (level.size > 1) level = level.chunked(2) { (l, r) -> sha.update(l); sha.update(r); sha.digest() }
            return level.single()
        }
    }
}
