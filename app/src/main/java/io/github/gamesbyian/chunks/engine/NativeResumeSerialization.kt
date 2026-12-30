package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.bitfield
import org.libtorrent4j.swig.bitfield_vector
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.sha256_hash_vector
import org.libtorrent4j.swig.sha256_hash_vector_vector

/** Reject oversized native output before copying it into the JVM heap. */
internal fun AddTorrentParams.nativeResumeBytes(limit: Int = Int.MAX_VALUE): ByteArray? {
    val encoded = libtorrent.write_resume_data_buf_ex(swig())
    return try {
        if (encoded.size <= limit) Vectors.byte_vector2bytes(encoded) else null
    } finally {
        encoded.delete()
    }
}

/** Drop leaf hashes only for complete files, keeping piece verification and incomplete trees. */
internal fun AddTorrentParams.trimVerifiedResumeTrees(): Boolean {
    val info = torrentInfo?.takeIf { it.isValid } ?: return false
    val files = info.files()
    val pieceLength = info.pieceLength().toLong()
    val fileCount = files.numFiles()
    if (pieceLength <= 0) return false
    val params = swig()
    val trees = params.get_merkle_trees()
    try {
        if (trees.isEmpty() || trees.size != fileCount) return false
        val masks = params.get_merkle_tree_mask()
        val verified = params.get_verified_leaf_hashes()
        val have = params.get_have_pieces()
        try {
            val outTrees = sha256_hash_vector_vector()
            val outMasks = bitfield_vector()
            val outVerified = bitfield_vector()
            val emptyTree = sha256_hash_vector()
            val emptyBits = bitfield()
            try {
                val pieceCount = have.size()
                var dropped = false
                for (file in 0 until fileCount) {
                    val size = files.fileSize(file)
                    val offset = files.fileOffset(file)
                    val first = (offset / pieceLength).toInt()
                    val last = ((offset + size - 1) / pieceLength).toInt()
                    val complete = size > 0 && last < pieceCount && (first..last).all { have.get_bit(it) }
                    val tree = trees[file]
                    if (complete && tree.isNotEmpty()) {
                        outTrees.add(emptyTree)
                        outMasks.add(emptyBits)
                        outVerified.add(emptyBits)
                        dropped = true
                    } else {
                        outTrees.add(tree)
                        outMasks.add(if (file < masks.size) masks[file] else emptyBits)
                        outVerified.add(if (file < verified.size) verified[file] else emptyBits)
                    }
                }
                if (!dropped) return false
                params.set_merkle_trees(outTrees)
                params.set_merkle_tree_mask(outMasks)
                params.set_verified_leaf_hashes(outVerified)
                return true
            } finally {
                emptyBits.delete()
                emptyTree.delete()
                outVerified.delete()
                outMasks.delete()
                outTrees.delete()
            }
        } finally {
            have.delete()
            verified.delete()
            masks.delete()
        }
    } finally {
        trees.delete()
    }
}
