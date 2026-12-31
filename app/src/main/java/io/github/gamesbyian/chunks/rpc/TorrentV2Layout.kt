package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/** A validated definition and its protocol geometry. This does not verify payload bytes. */
internal class TorrentV2Definition(
    val identity: TorrentIdentity,
    val name: String,
    val pieceLength: Long,
    val files: List<TorrentV2File>,
    private val rooted: Boolean,
    private val pieceLayers: Map<String, ByteArray>,
    private val hybridPieces: HybridV1Pieces?
) {
    fun declaredBackingPath(file: TorrentV2File): String = if (rooted) "$name/${file.path}" else file.path

    /** Metadata hint for a larger, aligned destination piece. Never manufacture an absent leaf. */
    internal fun completeWindowRoot(index: Int, offset: Long, width: Int): String? {
        val file = files.getOrNull(index) ?: return null
        if (width <= pieceLength || width.countOneBits() != 1 || width % pieceLength != 0L ||
            offset < 0 || offset % width != 0L || offset + width > file.length) return null
        val layer = pieceLayers[file.piecesRoot ?: return null] ?: return null
        val start = offset / pieceLength * TorrentV2Merkle.HASH_BYTES
        val end = start + width / pieceLength * TorrentV2Merkle.HASH_BYTES
        if (end > layer.size) return null
        return TorrentV2Merkle.layerRoot(layer.copyOfRange(start.toInt(), end.toInt()), pieceLength).toHexString()
    }

    /** Expected hash of a complete piece. The file index refers to [files], excluding hybrid padding. */
    fun piece(payloadFileIndex: Int, ordinal: Long): TorrentV2Piece? {
        val file = files.getOrNull(payloadFileIndex) ?: return null
        val root = file.piecesRoot ?: return null
        if (ordinal < 0L || ordinal > (file.length - 1) / pieceLength) return null
        val offset = ordinal * pieceLength
        val length = minOf(pieceLength, file.length - offset).toInt()
        val hybrid = hybridPieces?.piece(file.offset + offset, pieceLength, length)
        if (hybridPieces != null && hybrid == null) return null
        if (file.length <= pieceLength) {
            val blocks = (length - 1) / TorrentV2Merkle.BLOCK_BYTES + 1
            return TorrentV2Piece(offset, length, TorrentV2Merkle.paddedCount(blocks), root.hexToByteArray(), hybrid)
        }
        val layer = pieceLayers[root] ?: return null
        val start = (ordinal * TorrentV2Merkle.HASH_BYTES).toInt()
        val hash = layer.copyOfRange(start, start + TorrentV2Merkle.HASH_BYTES)
        return TorrentV2Piece(offset, length, (pieceLength / TorrentV2Merkle.BLOCK_BYTES).toInt(), hash, hybrid)
    }
}

internal data class TorrentV2File(val path: String, val length: Long, val offset: Long, val piecesRoot: String?)

/** Verifies caller-supplied bytes for one declared piece. Backing and write authority are separate. */
internal class TorrentV2Piece(
    val offsetInFile: Long,
    val length: Int,
    private val leaves: Int,
    private val expectedRoot: ByteArray,
    private val hybrid: HybridV1Piece?
) {
    /** Candidate index only. Every hit still requires matchesBlocks including any hybrid SHA-1. */
    internal fun rootKey(): String = expectedRoot.toHexString()
    internal fun unpaddedV1Key(): String? = hybrid?.unpaddedKey()

    companion object {
        fun completePieceKey(bytes: ByteArray, start: Int, length: Int): String {
            require(length >= TorrentV2Merkle.BLOCK_BYTES && length.countOneBits() == 1 &&
                start >= 0 && start <= bytes.size - length)
            val digest = MessageDigest.getInstance("SHA-256")
            val blocks = Array(length / TorrentV2Merkle.BLOCK_BYTES) { block ->
                digest.update(bytes, start + block * TorrentV2Merkle.BLOCK_BYTES, TorrentV2Merkle.BLOCK_BYTES)
                digest.digest()
            }
            return TorrentV2Merkle.root(blocks, digest).toHexString()
        }
    }

    fun matches(bytes: ByteArray): Boolean {
        if (bytes.size != length) return false
        return matchesBlocks { offset, block, count -> bytes.copyInto(block, 0, offset, offset + count) }
    }

    /** Fill each requested block completely or throw. Both digests see the same private block. */
    internal fun matchesBlocks(read: (Int, ByteArray, Int) -> Unit): Boolean {
        val sum = sum()
        val block = ByteArray(TorrentV2Merkle.BLOCK_BYTES)
        var offset = 0
        while (offset < length) {
            val count = minOf(block.size, length - offset)
            read(offset, block, count)
            sum.update(block, 0, count)
            offset += count
        }
        return sum.matches()
    }

    internal fun sum() = Sum()

    /** The piece's bytes in order, in any sizes. Bytes past its own length are a neighbour's padding and are ignored. */
    internal inner class Sum {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val v1Digest = hybrid?.let { MessageDigest.getInstance("SHA-1") }
        private val hashes = Array(leaves) { ByteArray(TorrentV2Merkle.HASH_BYTES) }
        private var seen = 0

        fun update(bytes: ByteArray, offset: Int, count: Int) {
            var at = offset
            val end = offset + minOf(count, length - seen)
            while (at < end) {
                val take = minOf(end - at, TorrentV2Merkle.BLOCK_BYTES - seen % TorrentV2Merkle.BLOCK_BYTES)
                digest.update(bytes, at, take)
                v1Digest?.update(bytes, at, take)
                at += take
                seen += take
                if (seen % TorrentV2Merkle.BLOCK_BYTES == 0 || seen == length)
                    hashes[(seen - 1) / TorrentV2Merkle.BLOCK_BYTES] = digest.digest()
            }
        }

        fun matches(): Boolean = seen == length && (hybrid == null || hybrid.matches(checkNotNull(v1Digest))) &&
            MessageDigest.isEqual(expectedRoot, TorrentV2Merkle.root(hashes, digest))
    }
}

internal class HybridV1Pieces(private val totalLength: Long, private val hashes: ByteArray) {
    fun piece(offset: Long, pieceLength: Long, payloadLength: Int): HybridV1Piece? {
        if (offset < 0L || offset % pieceLength != 0L) return null
        val v1Length = minOf(pieceLength, totalLength - offset)
        val start = offset / pieceLength * SHA1_BYTES
        if (v1Length < payloadLength || start > hashes.size - SHA1_BYTES) return null
        return HybridV1Piece(hashes.copyOfRange(start.toInt(), start.toInt() + SHA1_BYTES),
            (v1Length - payloadLength).toInt())
    }

    private companion object { const val SHA1_BYTES = 20 }
}

internal class HybridV1Piece(private val hash: ByteArray, private val padding: Int) {
    internal fun unpaddedKey(): String? = if (padding == 0) hash.toHexString() else null

    fun matches(digest: MessageDigest): Boolean {
        var remaining = padding
        while (remaining > 0) {
            val chunk = minOf(remaining, ZEROES.size)
            digest.update(ZEROES, 0, chunk)
            remaining -= chunk
        }
        return MessageDigest.isEqual(hash, digest.digest())
    }

    private companion object { val ZEROES = ByteArray(TorrentV2Merkle.BLOCK_BYTES) }
}

internal object TorrentV2Layout {
    private const val MAX_FILES = TorrentMetainfoReader.MAX_FILES

    fun read(
        identity: TorrentIdentity,
        name: String,
        tree: Any?,
        layers: Any?,
        pieceLength: Long,
        hasV1FileList: Boolean,
        hybridPieces: HybridV1Pieces?,
        cleanPart: (Any?) -> String
    ): TorrentV2Definition {
        val files = ArrayList<TorrentV2File>()
        val expectedLayers = HashMap<String, Long>()
        var offset = 0L

        fun walk(node: Any?, path: String) {
            val directory = node as? Map<*, *> ?: error(tr("rpc.torrent_v2_layout.invalid_v2_file_tree", "Invalid v2 file tree"))
            require(directory.isNotEmpty()) { tr("rpc.torrent_v2_layout.empty_v2_file_tree_entry", "Empty v2 file tree entry") }
            if (directory.containsKey("")) {
                require(path.isNotEmpty() && directory.size == 1 && files.size < MAX_FILES) {
                    tr("rpc.torrent_v2_layout.invalid_v2_file_leaf_or_file_count", "Invalid v2 file leaf or file count")
                }
                val fields = directory[""] as? Map<*, *> ?: error(tr("rpc.torrent_v2_layout.invalid_v2_file_properties",
                    "Invalid v2 file properties"))
                val length = fields["length"] as? Long ?: error(tr("rpc.torrent_v2_layout.missing_v2_file_length", "Missing v2 file length"))
                require(length >= 0) { tr("rpc.torrent_v2_layout.negative_v2_file_length", "Negative v2 file length") }
                requireOrdinaryFile(fields)
                val piecesRoot = fields["pieces root"] as? ByteArray
                val validRoot = if (length > 0) piecesRoot?.size == TorrentV2Merkle.HASH_BYTES
                    else !fields.containsKey("pieces root")
                require(validRoot) {
                    tr("rpc.torrent_v2_layout.invalid_v2_file_pieces_root", "Invalid v2 file pieces root")
                }
                if (length > 0) offset = checkedAdd(offset, gap(offset, pieceLength))
                files += TorrentV2File(path, length, offset, piecesRoot?.toHexString())
                offset = checkedAdd(offset, length)
                if (length > pieceLength) {
                    val root = requireNotNull(piecesRoot).toString(Charsets.ISO_8859_1)
                    val count = (length - 1) / pieceLength + 1
                    val previous = expectedLayers.put(root, count)
                    require(previous == null || previous == count) { tr("rpc.torrent_v2_layout.conflicting_v2_piece_layer_lengths",
                        "Conflicting v2 piece layer lengths") }
                }
                return
            }
            for ((key, child) in directory) {
                val component = cleanPart((key as String).toByteArray(Charsets.ISO_8859_1))
                walk(child, if (path.isEmpty()) component else "$path/$component")
            }
        }

        walk(tree, "")
        val layerMap = layers as? Map<*, *> ?: error(tr("rpc.torrent_v2_layout.missing_v2_piece_layers_dictionary",
            "Missing v2 piece layers dictionary"))
        require(layerMap.keys == expectedLayers.keys) { tr("rpc.torrent_v2_layout.missing_or_unrelated_v2_piece_layer",
            "Missing or unrelated v2 piece layer") }
        val verifiedLayers = HashMap<String, ByteArray>()
        for ((root, count) in expectedLayers) {
            val layer = layerMap[root] as? ByteArray ?: error(tr("rpc.torrent_v2_layout.invalid_v2_piece_layer", "Invalid v2 piece layer"))
            val hashBytes = TorrentV2Merkle.HASH_BYTES
            require(layer.size % hashBytes == 0 && layer.size / hashBytes.toLong() == count) {
                tr("rpc.torrent_v2_layout.incorrect_v2_piece_layer_length", "Incorrect v2 piece layer length")
            }
            val expectedRoot = root.toByteArray(Charsets.ISO_8859_1)
            require(TorrentV2Merkle.layerRoot(layer, pieceLength).contentEquals(expectedRoot)) {
                tr("rpc.torrent_v2_layout.v2_piece_layer_does_not_match_its", "V2 piece layer does not match its root")
            }
            verifiedLayers[expectedRoot.toHexString()] = layer
        }
        val isRooted = hasV1FileList || files.size != 1 || files.single().path.contains('/')
        return TorrentV2Definition(identity, name, pieceLength, files.toList(), isRooted, verifiedLayers, hybridPieces)
    }

    fun requireHybridMatch(
        name: String,
        v1: TorrentMetainfoPreview,
        info: Map<*, *>,
        v2Files: List<TorrentV2File>
    ) {
        if (info["files"] == null) {
            requireOrdinaryFile(info)
            val only = v2Files.singleOrNull()
            require(only != null && only.path == name && only.length == v1.sizeBytes) {
                tr("rpc.torrent_v2_layout.hybrid_single_file_layouts_disagree", "Hybrid single-file layouts disagree")
            }
            return
        }
        require(!info.containsKey("length")) { tr("rpc.torrent_v2_layout.hybrid_file_mode_is_ambiguous", "Hybrid file mode is ambiguous") }
        val v1Rows = info["files"] as List<*>
        var offset = 0L
        var nextFile = 0
        for ((index, file) in v1.files.withIndex()) {
            val fields = v1Rows[index] as Map<*, *>
            requireUnambiguousPath(fields)
            requireOrdinaryFile(fields, allowPadding = file.padding)
            if (file.padding) {
                require(nextFile > 0 && file.sizeBytes > 0 && file.sizeBytes == gap(offset, v1.pieceLength)) {
                    tr("rpc.torrent_v2_layout.invalid_hybrid_padding", "Invalid hybrid padding")
                }
            } else {
                val v2 = v2Files.getOrNull(nextFile++) ?: error(tr("rpc.torrent_v2_layout.extra_v1_file_in_hybrid_torrent",
                    "Extra v1 file in hybrid torrent"))
                require(file.path == "$name/${v2.path}" && file.sizeBytes == v2.length &&
                    (v2.length == 0L || offset == v2.offset)) { tr("rpc.torrent_v2_layout.hybrid_file_layouts_disagree",
                        "Hybrid file layouts disagree") }
            }
            offset = checkedAdd(offset, file.sizeBytes)
        }
        require(nextFile == v2Files.size) { tr("rpc.torrent_v2_layout.missing_v1_file_in_hybrid_torrent",
            "Missing v1 file in hybrid torrent") }
    }

    private fun requireOrdinaryFile(fields: Map<*, *>, allowPadding: Boolean = false) {
        val attr = fields["attr"]
        require(attr == null || attr is ByteArray && attr.all {
            it == 'h'.code.toByte() || it == 'x'.code.toByte() || allowPadding && it == 'p'.code.toByte()
        }) { tr("rpc.torrent_v2_layout.unsupported_v2_or_hybrid_file_attributes", "Unsupported v2 or hybrid file attributes") }
        require(!fields.containsKey("symlink path")) { tr("rpc.torrent_v2_layout.symlinks_are_unsupported_in_v2_and_hybrid",
            "Symlinks are unsupported in v2 and hybrid metainfo") }
    }

    private fun requireUnambiguousPath(fields: Map<*, *>) {
        val alternate = fields["path.utf-8"] ?: return
        val primary = fields["path"]
        val same = primary is List<*> && alternate is List<*> && primary.size == alternate.size &&
            primary.indices.all { index ->
                val a = primary[index] as? ByteArray
                val b = alternate[index] as? ByteArray
                a != null && b != null && a.contentEquals(b)
            }
        require(same) { tr("rpc.torrent_v2_layout.conflicting_hybrid_filename_encodings", "Conflicting hybrid filename encodings") }
    }

    private fun gap(offset: Long, pieceLength: Long): Long =
        (pieceLength - offset % pieceLength) % pieceLength

    private fun checkedAdd(a: Long, b: Long): Long {
        require(b <= Long.MAX_VALUE - a) { tr("rpc.torrent_v2_layout.v2_file_layout_size_overflow", "V2 file layout size overflow") }
        return a + b
    }
}

private object TorrentV2Merkle {
    const val BLOCK_BYTES = 16_384
    const val HASH_BYTES = 32

    fun paddedCount(count: Int): Int = if (count == 1) 1 else Integer.highestOneBit(count - 1) shl 1

    private fun parent(digest: MessageDigest, left: ByteArray, right: ByteArray): ByteArray {
        digest.update(left)
        return digest.digest(right)
    }

    fun layerRoot(layer: ByteArray, pieceLength: Long): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        var zero = ByteArray(HASH_BYTES)
        repeat(java.lang.Long.numberOfTrailingZeros(pieceLength / BLOCK_BYTES)) { zero = parent(digest, zero, zero) }
        val count = layer.size / HASH_BYTES
        val level = Array(paddedCount(count)) { index ->
            if (index < count) layer.copyOfRange(index * HASH_BYTES, (index + 1) * HASH_BYTES) else zero
        }
        return root(level, digest)
    }

    fun root(leaves: Array<ByteArray>, digest: MessageDigest): ByteArray {
        var level = leaves
        while (level.size > 1) {
            val children = level
            level = Array(children.size / 2) { index -> parent(digest, children[2 * index], children[2 * index + 1]) }
        }
        return level.single()
    }
}
