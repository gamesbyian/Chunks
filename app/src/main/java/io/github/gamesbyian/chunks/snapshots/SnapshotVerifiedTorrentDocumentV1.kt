package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader

/**
 * Extract a *single*, exact-identity-verified v1 torrent definition from an
 * already-validated snapshot. The target is an independent SAF document, never
 * a torrent engine's backing files. Does not create an import or Add action.
 */
internal object SnapshotVerifiedTorrentDocumentV1 {
    private val hashPattern = Regex("[0-9a-f]{40}")
    private const val MAX_TORRENT_BYTES = SnapshotArchiveV1.MAX_TORRENT_BYTES

    data class Prepared(
        val infoHashV1: String,
        val originalName: String,
        /** Deliberately avoids leaking private torrent names as document names. */
        val suggestedFilename: String,
        val bytes: ByteArray,
        private val originalDigest: String = SnapshotArchiveV1.digest(bytes)
    ) {
        val byteCount: Int get() = bytes.size

        fun matchesOriginalBytes(observed: ByteArray?): Boolean =
            observed != null && SnapshotArchiveV1.digest(observed) == originalDigest

        fun copyVerifiedBytes(): ByteArray = bytes.copyOf().also {
            require(matchesOriginalBytes(it)) {
                "Original torrent bytes changed after preparation"
            }
        }
    }

    fun prepare(
        source: SnapshotManifestV1.Verified,
        infoHashV1: String
    ): Prepared {
        require(hashPattern.matches(infoHashV1)) { "Invalid v1 torrent identity" }
        val item = source.manifest.items.singleOrNull { it.infoHashV1 == infoHashV1 }
            ?: throw IllegalArgumentException("Torrent is absent from this archive")
        require(item.recovery == SnapshotManifestV1.Recovery.METAINFO) {
            "This item has no complete original torrent definition"
        }
        val frozen = source.verifiedMetainfo(infoHashV1)
            ?: throw IllegalArgumentException("Verified torrent definition missing")
        require(frozen.isNotEmpty() && frozen.size <= MAX_TORRENT_BYTES) {
            "Torrent definition is empty or too large"
        }
        val parsed = try {
            TorrentMetainfoReader.preview(frozen)
        } catch (invalid: Exception) {
            throw IllegalArgumentException(
                "Snapshot torrent definition failed independent verification", invalid
            )
        }
        require(parsed.infoHashV1 == infoHashV1 && parsed.name == item.originalName) {
            "Torrent name or infohash differs from the verified snapshot"
        }
        return Prepared(
            infoHashV1,
            item.originalName,
            "chunks-" + infoHashV1.take(12) + ".torrent",
            frozen
        )
    }
}

internal fun SnapshotManifestV1.Verified.addSource(
    hash: String, row: SnapshotManifestV1.Bep52Inventory?
): Pair<io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview, ByteArray> {
    val bytes = if (row == null) SnapshotVerifiedTorrentDocumentV1.prepare(this, hash).copyVerifiedBytes()
    else {
        require(hash == row.identity.v2)
        originalDefinition(row)
    }
    val preview = TorrentMetainfoReader.reviewLocalFile(bytes)
    if (row == null) require(preview.v2InfoHash == null && preview.infoHashV1 == hash)
    else require(preview.identity == row.identity)
    return preview to bytes
}
