package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.ByteArrayOutputStream
import org.libtorrent4j.TorrentInfo

/** Untrusted BEP 9 bytes only. Do the expensive hashing after retiring the scratch handle. */
internal class LocalPeerLayers private constructor(
    private val owner: TorrentIdentity, private val raw: ByteArray, private val pieceSize: Int,
    private val lengths: List<Int>
) {
    companion object {
        const val LIMIT = 8 * 1024 * 1024
        const val MAX_COPIES = 32

        fun validSizes(sizes: List<Int>) = sizes.size in 1..MAX_COPIES &&
            sizes.all { it in 1..LIMIT } && sizes.sum() <= LIMIT

        fun capture(info: TorrentInfo, digest: String, sizes: List<Int>): LocalPeerLayers? {
            val owner = LocalResumeIdentity.read(info)
            val storage = info.files()
            val pieceSize = storage.pieceLength()
            if (owner.v2 != digest || info.isPrivate || !validSizes(sizes) ||
                pieceSize !in 16_384..LIMIT || pieceSize.countOneBits() != 1 ||
                storage.numFiles() !in 1..2 * MAX_COPIES) return null
            val members = (0 until storage.numFiles()).filterNot { storage.padFileAt(it) }
            if (members.size !in 1..MAX_COPIES || storage.fileOffset(members.first()) != 0L) return null
            val available = members.map { storage.fileSize(it) }.toMutableList()
            for (size in sizes) if (!available.remove(size.toLong())) return null
            val raw = LocalResumeIdentity.rawInfoSection(info) ?: return null
            return LocalPeerLayers(owner, raw, pieceSize, sizes.sorted())
        }
    }

    fun rebuild(copies: List<ByteArray>): ByteArray? {
        if (copies.size != lengths.size || copies.map { it.size }.sorted() != lengths) return null
        // Match by content only. Hex ordering is unsigned byte ordering for the bencoded keys.
        val sources = mutableMapOf<String, ByteArray>()
        val layers = sortedMapOf<String, ByteArray>()
        for (copy in copies) {
            val hasher = TorrentMetainfoBuilder.V2FileHasher(pieceSize)
            hasher.update(copy, copy.size)
            val (root, layer) = hasher.finish(copy.size.toLong()) ?: return null
            val key = root.toHexString()
            if (sources.put(key, copy) != null) return null
            if (layer != null) layers[key] = layer
        }
        val bytes = ByteArrayOutputStream().apply {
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
        // The parser requires exactly the declared layers, including their lengths and roots.
        val checked = try { TorrentMetainfoReader.reviewLocalFile(bytes) } catch (_: IllegalArgumentException) { return null }
        if (checked.isPrivate || checked.identity != owner) return null
        val definition = LocalResumeIdentity.verifyV2Definition(bytes, TorrentInfo.bdecode(bytes)) ?: return null
        if (definition.pieceLength != pieceSize.toLong()) return null
        var remaining = LIMIT
        val matched = mutableSetOf<String>()
        for ((index, file) in definition.files.withIndex()) {
            val key = file.piecesRoot ?: continue
            val copy = sources[key] ?: continue
            // Repeated roots can have distinct hybrid v1 hashes at different offsets.
            if (file.length != copy.size.toLong() || copy.size > remaining) return null
            remaining -= copy.size
            var offset = 0
            while (offset < copy.size) {
                val piece = definition.piece(index, (offset / pieceSize).toLong()) ?: return null
                if (!piece.matchesBlocks { start, block, count ->
                        copy.copyInto(block, 0, offset + start, offset + start + count)
                    }) return null
                offset += piece.length
            }
            matched += key
        }
        return bytes.takeIf { matched == sources.keys }
    }
}
