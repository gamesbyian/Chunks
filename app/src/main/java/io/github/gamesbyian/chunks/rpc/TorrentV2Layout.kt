package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.security.MessageDigest

/** A validated definition and its protocol geometry. This does not verify payload bytes. */
internal class TorrentV2Definition(
    val identity: TorrentIdentity,
    val name: String,
    val pieceLength: Long,
    val files: List<TorrentV2File>,
    private val rooted: Boolean,
    private val pieceLayers: Map<String, ByteArray>
) {
    fun declaredBackingPath(file: TorrentV2File): String = if (rooted) "$name/${file.path}" else file.path

    /** Expected hash of a complete piece. The file index refers to [files], excluding hybrid padding. */
    fun piece(payloadFileIndex: Int, ordinal: Long): TorrentV2Piece? {
        val file = files.getOrNull(payloadFileIndex) ?: return null
        val root = file.piecesRoot ?: return null
        if (ordinal < 0L || ordinal > (file.length - 1) / pieceLength) return null
        val offset = ordinal * pieceLength
        val length = minOf(pieceLength, file.length - offset).toInt()
        if (file.length <= pieceLength) {
            val blocks = (length - 1) / TorrentV2Merkle.BLOCK_BYTES + 1
            return TorrentV2Piece(offset, length, TorrentV2Merkle.paddedCount(blocks), root.hexToByteArray())
        }
        val layer = pieceLayers[root] ?: return null
        val start = (ordinal * TorrentV2Merkle.HASH_BYTES).toInt()
        val hash = layer.copyOfRange(start, start + TorrentV2Merkle.HASH_BYTES)
        return TorrentV2Piece(offset, length, (pieceLength / TorrentV2Merkle.BLOCK_BYTES).toInt(), hash)
    }
}

internal data class TorrentV2File(val path: String, val length: Long, val offset: Long, val piecesRoot: String?)

/** Verifies caller-supplied bytes for one declared piece. Backing and write authority are separate. */
internal class TorrentV2Piece(
    val offsetInFile: Long,
    val length: Int,
    private val leaves: Int,
    private val expectedRoot: ByteArray
) {
    fun matches(bytes: ByteArray): Boolean {
        if (bytes.size != length) return false
        val digest = MessageDigest.getInstance("SHA-256")
        val hashes = Array(leaves) { index ->
            val offset = index * TorrentV2Merkle.BLOCK_BYTES
            if (offset >= bytes.size) ByteArray(TorrentV2Merkle.HASH_BYTES) else {
                digest.update(bytes, offset, minOf(TorrentV2Merkle.BLOCK_BYTES, bytes.size - offset))
                digest.digest()
            }
        }
        return MessageDigest.isEqual(expectedRoot, TorrentV2Merkle.root(hashes, digest))
    }
}

internal object TorrentV2Layout {
    private const val MAX_FILES = 20_000

    fun read(
        identity: TorrentIdentity,
        name: String,
        tree: Any?,
        layers: Any?,
        pieceLength: Long,
        hasV1FileList: Boolean,
        cleanPart: (Any?) -> String
    ): TorrentV2Definition {
        val files = ArrayList<TorrentV2File>()
        val expectedLayers = HashMap<String, Long>()
        var offset = 0L

        fun walk(node: Any?, path: String) {
            val directory = node as? Map<*, *> ?: error("Invalid v2 file tree")
            require(directory.isNotEmpty()) { "Empty v2 file tree entry" }
            if (directory.containsKey("")) {
                require(path.isNotEmpty() && directory.size == 1 && files.size < MAX_FILES) {
                    "Invalid v2 file leaf or file count"
                }
                val fields = directory[""] as? Map<*, *> ?: error("Invalid v2 file properties")
                val length = fields["length"] as? Long ?: error("Missing v2 file length")
                require(length >= 0) { "Negative v2 file length" }
                requireOrdinaryFile(fields)
                val piecesRoot = fields["pieces root"] as? ByteArray
                val validRoot = if (length > 0) piecesRoot?.size == TorrentV2Merkle.HASH_BYTES
                    else !fields.containsKey("pieces root")
                require(validRoot) {
                    "Invalid v2 file pieces root"
                }
                if (length > 0) offset = checkedAdd(offset, gap(offset, pieceLength))
                files += TorrentV2File(path, length, offset, piecesRoot?.toHexString())
                offset = checkedAdd(offset, length)
                if (length > pieceLength) {
                    val root = requireNotNull(piecesRoot).toString(Charsets.ISO_8859_1)
                    val count = (length - 1) / pieceLength + 1
                    val previous = expectedLayers.put(root, count)
                    require(previous == null || previous == count) { "Conflicting v2 piece layer lengths" }
                }
                return
            }
            for ((key, child) in directory) {
                val component = cleanPart((key as String).toByteArray(Charsets.ISO_8859_1))
                walk(child, if (path.isEmpty()) component else "$path/$component")
            }
        }

        walk(tree, "")
        val layerMap = layers as? Map<*, *> ?: error("Missing v2 piece layers dictionary")
        require(layerMap.keys == expectedLayers.keys) { "Missing or unrelated v2 piece layer" }
        val verifiedLayers = HashMap<String, ByteArray>()
        for ((root, count) in expectedLayers) {
            val layer = layerMap[root] as? ByteArray ?: error("Invalid v2 piece layer")
            val hashBytes = TorrentV2Merkle.HASH_BYTES
            require(layer.size % hashBytes == 0 && layer.size / hashBytes.toLong() == count) {
                "Incorrect v2 piece layer length"
            }
            val expectedRoot = root.toByteArray(Charsets.ISO_8859_1)
            require(TorrentV2Merkle.layerRoot(layer, pieceLength).contentEquals(expectedRoot)) {
                "V2 piece layer does not match its root"
            }
            verifiedLayers[expectedRoot.toHexString()] = layer
        }
        val isRooted = hasV1FileList || files.size != 1 || files.single().path.contains('/')
        return TorrentV2Definition(identity, name, pieceLength, files.toList(), isRooted, verifiedLayers)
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
                "Hybrid single-file layouts disagree"
            }
            return
        }
        require(!info.containsKey("length")) { "Hybrid file mode is ambiguous" }
        val v1Rows = info["files"] as List<*>
        var offset = 0L
        var nextFile = 0
        for ((index, file) in v1.files.withIndex()) {
            val fields = v1Rows[index] as Map<*, *>
            requireUnambiguousPath(fields)
            requireOrdinaryFile(fields, allowPadding = file.padding)
            if (file.padding) {
                require(nextFile > 0 && file.sizeBytes > 0 && file.sizeBytes == gap(offset, v1.pieceLength)) {
                    "Invalid hybrid padding"
                }
            } else {
                val v2 = v2Files.getOrNull(nextFile++) ?: error("Extra v1 file in hybrid torrent")
                require(file.path == "$name/${v2.path}" && file.sizeBytes == v2.length &&
                    (v2.length == 0L || offset == v2.offset)) { "Hybrid file layouts disagree" }
            }
            offset = checkedAdd(offset, file.sizeBytes)
        }
        require(nextFile == v2Files.size) { "Missing v1 file in hybrid torrent" }
    }

    private fun requireOrdinaryFile(fields: Map<*, *>, allowPadding: Boolean = false) {
        val attr = fields["attr"]
        require(attr == null || attr is ByteArray && attr.all {
            it == 'h'.code.toByte() || it == 'x'.code.toByte() || allowPadding && it == 'p'.code.toByte()
        }) { "Unsupported v2 or hybrid file attributes" }
        require(!fields.containsKey("symlink path")) { "Symlinks are unsupported in v2 and hybrid metainfo" }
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
        require(same) { "Conflicting hybrid filename encodings" }
    }

    private fun gap(offset: Long, pieceLength: Long): Long =
        (pieceLength - offset % pieceLength) % pieceLength

    private fun checkedAdd(a: Long, b: Long): Long {
        require(b <= Long.MAX_VALUE - a) { "V2 file layout size overflow" }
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
