package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.ByteArrayOutputStream
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo

/** Untrusted BEP 9 bytes only. Do the expensive hashing after retiring the scratch handle. */
internal class LocalPeerLayers private constructor(
    private val owner: TorrentIdentity, private val raw: ByteArray, private val pieceSize: Int,
    private val lengths: List<Long>, private val document: TorrentMetainfoReader.LayerInput? = null
) {
    companion object {
        /** Sources are read a block at a time from their files. */
        const val LIMIT = StoppedPieceComparison.SEARCH_LIMIT
        /** Documents from the system picker are held in memory. */
        const val DOCUMENT_LIMIT = 8 * 1024 * 1024
        const val MAX_COPIES = 32
        private const val MAX_PIECE = 1 shl 30

        fun validSizes(sizes: List<Long>) = sizes.size in 1..MAX_COPIES &&
            sizes.all { it in 1..LIMIT } && sizes.sum() <= LIMIT

        fun repair(input: TorrentMetainfoReader.LayerInput, copies: List<PieceBytes>): ByteArray? {
            val sizes = copies.map { it.size }
            if (!validSizes(sizes) || input.pieceSize > MAX_PIECE) return null
            return LocalPeerLayers(input.identity, input.raw, input.pieceSize, sizes.sorted(), input).rebuild(copies)
        }

        fun capture(info: TorrentInfo, digest: String, sizes: List<Long>): LocalPeerLayers? {
            val owner = LocalResumeIdentity.read(info)
            val storage = info.files()
            val pieceSize = storage.pieceLength()
            if (owner.v2 != digest || info.isPrivate || !validSizes(sizes) ||
                pieceSize !in 16_384..MAX_PIECE || pieceSize.countOneBits() != 1 ||
                storage.numFiles() !in 1..2 * MAX_COPIES) return null
            val members = (0 until storage.numFiles()).filterNot { storage.padFileAt(it) }
            if (members.size !in 1..MAX_COPIES || storage.fileOffset(members.first()) != 0L) return null
            val available = members.map { storage.fileSize(it) }.toMutableList()
            for (size in sizes) if (!available.remove(size)) return null
            val raw = LocalResumeIdentity.rawInfoSection(info) ?: return null
            return LocalPeerLayers(owner, raw, pieceSize, sizes.sorted())
        }
    }

    fun rebuild(copies: List<PieceBytes>): ByteArray? {
        if (copies.size != lengths.size || copies.map { it.size }.sorted() != lengths) return null
        // Match by content only. Hex ordering is unsigned byte ordering for the bencoded keys.
        val sources = mutableMapOf<String, PieceBytes>()
        val layers = sortedMapOf<String, ByteArray>()
        document?.let { layers.putAll(it.layers) }
        val block = ByteArray(PieceBytes.BLOCK)
        for (copy in copies) {
            val hasher = TorrentMetainfoBuilder.V2FileHasher(pieceSize)
            copy.chunks(0, copy.size, block) { _, count -> hasher.update(block, count) }
            val (root, layer) = hasher.finish(copy.size) ?: return null
            val key = root.toHexString()
            if (sources.put(key, copy) != null) return null
            if (layer != null) {
                val previous = layers.put(key, layer)
                if (previous != null && !previous.contentEquals(layer)) return null
            }
        }
        val bytes = encodePeerDefinition(raw, layers)
        // The parser requires exactly the declared layers, including their lengths and roots.
        val checked = try { TorrentMetainfoReader.reviewLocalFile(bytes) } catch (_: IllegalArgumentException) { return null }
        if (checked.isPrivate || checked.identity != owner) return null
        // Offline documents use the same strict parser as normal document review. The
        // engine verifies native geometry separately before accepting a registration.
        val definition = if (document != null) TorrentMetainfoReader.inspectV2(bytes)
            else withDecodedNativeDefinition(bytes) { info ->
                LocalResumeIdentity.verifyV2Definition(bytes, info)
            } ?: return null
        if (definition.pieceLength != pieceSize.toLong()) return null
        var remaining = LIMIT
        val matched = mutableSetOf<String>()
        for ((index, file) in definition.files.withIndex()) {
            val key = file.piecesRoot ?: continue
            val copy = sources[key] ?: continue
            // Repeated roots can have distinct hybrid v1 hashes at different offsets.
            if (file.length != copy.size || copy.size > remaining) return null
            remaining -= copy.size
            var offset = 0L
            while (offset < copy.size) {
                val piece = definition.piece(index, offset / pieceSize) ?: return null
                if (!piece.matchesBlocks { start, block, count ->
                        copy.read(offset + start, block, 0, count)
                    }) return null
                offset += piece.length
            }
            matched += key
        }
        return bytes.takeIf { matched == sources.keys }
    }
}

/** The layer vector follows native file indices, including virtual padding. */
internal class LocalPeerLayerRead private constructor(
    private val raw: ByteArray,
    private val fileCount: Int,
    private val members: List<Member>
) {
    private data class Member(val index: Int, val root: String, val pieces: Int)

    companion object {
        private const val HASH_BYTES = 32
        private const val MAX_LAYER_HASHES = 32_768

        fun capture(info: TorrentInfo): LocalPeerLayerRead? {
            val storage = info.files()
            val count = storage.numFiles()
            val pieceLength = storage.pieceLength().toLong()
            if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(count) || pieceLength < 16_384L) return null
            val raw = LocalResumeIdentity.rawInfoSection(info) ?: return null
            val native = storage.swig()
            var hashes = 0L
            val members = buildList {
                for (index in 0 until count) {
                    val length = storage.fileSize(index)
                    if (storage.padFileAt(index) || length <= pieceLength) continue
                    val pieces = (length - 1) / pieceLength + 1
                    hashes += pieces
                    if (hashes > MAX_LAYER_HASHES) return null
                    val root = native.root(index)
                    try {
                        if (root.is_all_zeros()) return null
                        add(Member(index, root.to_hex(), pieces.toInt()))
                    } finally { root.delete() }
                }
            }
            return LocalPeerLayerRead(raw, count, members)
        }
    }

    /** Return detached bytes only after all external layers are present. */
    fun read(handle: TorrentHandle): ByteArray? {
        if (members.isEmpty()) return encodePeerDefinition(raw, emptyMap())
        val native = handle.swig().piece_layers()
        try {
            if (native.size != fileCount) return null
            val layers = sortedMapOf<String, ByteArray>()
            for (member in members) {
                val hashes = native[member.index]
                val layer = ByteArray(member.pieces * HASH_BYTES)
                try {
                    if (hashes.size != member.pieces) return null
                    for (index in 0 until hashes.size) {
                        val hash = hashes[index]
                        try {
                            if (hash.is_all_zeros()) return null
                            hash.to_hex().hexToByteArray().copyInto(layer, index * HASH_BYTES)
                        } finally { hash.delete() }
                    }
                } finally { hashes.delete() }
                val previous = layers.put(member.root, layer)
                if (previous != null && !previous.contentEquals(layer)) return null
            }
            return encodePeerDefinition(raw, layers)
        } finally { native.delete() }
    }
}

private fun encodePeerDefinition(raw: ByteArray, layers: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().apply {
    write("d4:info".toByteArray())
    write(raw)
    write("12:piece layersd".toByteArray())
    for ((key, layer) in layers) {
        write("32:".toByteArray())
        write(key.hexToByteArray())
        write("${layer.size}:".toByteArray())
        write(layer)
    }
    write("ee".toByteArray())
}.toByteArray()
