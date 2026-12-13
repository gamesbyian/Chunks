package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.libtorrent4j.TorrentInfo

/** Untrusted BEP 9 bytes only. Do the expensive hashing after retiring the scratch handle. */
internal class LocalPeerLayers private constructor(
    private val owner: TorrentIdentity, private val raw: ByteArray, private val pieceSize: Int
) {
    companion object {
        const val LIMIT = 8 * 1024 * 1024

        fun capture(info: TorrentInfo, digest: String, size: Int): LocalPeerLayers? {
            val owner = LocalResumeIdentity.read(info)
            val storage = info.files()
            val pieceSize = storage.pieceLength()
            if (owner.v2 != digest || info.isPrivate || size !in 1..LIMIT ||
                pieceSize !in 16_384..LIMIT || pieceSize.countOneBits() != 1 ||
                storage.numFiles() !in 1..2) return null
            val index = (0 until storage.numFiles()).singleOrNull { !storage.padFileAt(it) } ?: return null
            if (storage.fileSize(index) != size.toLong() || storage.fileOffset(index) != 0L) return null
            val raw = LocalResumeIdentity.rawInfoSection(info) ?: return null
            return LocalPeerLayers(owner, raw, pieceSize)
        }
    }

    fun rebuild(payload: ByteArray): ByteArray? {
        if (payload.size !in 1..LIMIT) return null
        val hasher = TorrentMetainfoBuilder.V2FileHasher(pieceSize)
        hasher.update(payload, payload.size)
        val (root, layer) = hasher.finish(payload.size.toLong()) ?: return null
        val entry = if (layer == null) byteArrayOf()
            else "32:".toByteArray() + root + "${layer.size}:".toByteArray() + layer
        val bytes = "d4:info".toByteArray() + raw + "12:piece layersd".toByteArray() + entry + "ee".toByteArray()
        // Authenticate the original info and reconstructed layer before native decoding.
        val checked = try { TorrentMetainfoReader.reviewLocalFile(bytes) } catch (_: IllegalArgumentException) { return null }
        if (checked.isPrivate || checked.identity != owner) return null
        val definition = LocalResumeIdentity.verifyV2Definition(bytes, TorrentInfo.bdecode(bytes)) ?: return null
        if (definition.files.singleOrNull()?.length != payload.size.toLong() ||
            definition.pieceLength != pieceSize.toLong()) return null
        var offset = 0
        while (offset < payload.size) {
            val piece = definition.piece(0, (offset / pieceSize).toLong()) ?: return null
            if (!piece.matchesBlocks { start, block, count ->
                    payload.copyInto(block, 0, offset + start, offset + start + count)
                }) return null
            offset += piece.length
        }
        return bytes
    }
}
