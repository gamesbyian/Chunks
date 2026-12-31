package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Extract a *single*, exact-identity-verified v1 torrent definition from an
 * already-validated snapshot. The target is an independent SAF document, never
 * a torrent engine's backing files. Does not create an import or Add action.
 */
internal object SnapshotVerifiedTorrentDocumentV1 {
    data class Prepared(
        val infoHashV1: String,
        val originalName: String,
        /** Deliberately avoids leaking private torrent names as document names. */
        val suggestedFilename: String,
        val bytes: ByteArray,
        val multiFile: Boolean,
        private val originalDigest: String = SnapshotArchiveV1.digest(bytes)
    ) {
        val byteCount: Int get() = bytes.size

        fun matchesOriginalBytes(observed: ByteArray?): Boolean =
            observed != null && SnapshotArchiveV1.digest(observed) == originalDigest

        fun copyVerifiedBytes(): ByteArray = bytes.copyOf().also {
            require(matchesOriginalBytes(it)) {
                tr("snapshots.snapshot_verified_torrent_document_v1.original_torrent_bytes_changed_after_preparation",
                    "Original torrent bytes changed after preparation")
            }
        }
    }

    fun prepare(
        source: SnapshotManifestV1.Verified,
        infoHashV1: String
    ): Prepared {
        val (item, frozen) = source.originalV1Definition(infoHashV1)
        val parsed = try {
            TorrentMetainfoReader.preview(frozen)
        } catch (invalid: Exception) {
            throw IllegalArgumentException(
                tr("snapshots.snapshot_verified_torrent_document_v1.snapshot_torrent_definition_failed_independent_verificat",
                    "Snapshot torrent definition failed independent verification"), invalid
            )
        }
        require(parsed.infoHashV1 == infoHashV1 && parsed.name == item.originalName) {
            tr("snapshots.snapshot_verified_torrent_document_v1.torrent_name_or_infohash_differs_from_the",
                "Torrent name or infohash differs from the verified snapshot")
        }
        return Prepared(
            infoHashV1,
            item.originalName,
            "chunks-" + infoHashV1.take(12) + ".torrent",
            frozen,
            multiFile = parsed.files.isNotEmpty()
        )
    }
}

private val v1Hash = Regex("[0-9a-f]{40}")

private fun SnapshotManifestV1.Verified.originalV1Definition(
    hash: String
): Pair<SnapshotManifestV1.Item, ByteArray> {
    require(v1Hash.matches(hash)) { tr("snapshots.snapshot_verified_torrent_document_v1.invalid_v1_torrent_identity",
        "Invalid v1 torrent identity") }
    val item = manifest.items.singleOrNull { it.infoHashV1 == hash }
        ?: throw IllegalArgumentException(tr("snapshots.snapshot_verified_torrent_document_v1.torrent_is_absent_from_this_archive",
            "Torrent is absent from this archive"))
    require(item.recovery == SnapshotManifestV1.Recovery.METAINFO) {
        tr("snapshots.snapshot_verified_torrent_document_v1.this_item_has_no_complete_original_torrent",
            "This item has no complete original torrent definition")
    }
    val bytes = verifiedMetainfo(hash)
        ?: throw IllegalArgumentException(tr("snapshots.snapshot_verified_torrent_document_v1.verified_torrent_definition_missing",
            "Verified torrent definition missing"))
    require(bytes.size in 1..SnapshotArchiveV1.MAX_TORRENT_BYTES) {
        tr("snapshots.snapshot_verified_torrent_document_v1.torrent_definition_is_empty_or_too_large",
            "Torrent definition is empty or too large")
    }
    return item to bytes
}

internal fun SnapshotManifestV1.Verified.addSource(
    hash: String, row: SnapshotManifestV1.Bep52Inventory?
): Pair<LocalMetainfoPreview, ByteArray> {
    if (row != null) {
        require(hash == row.identity.v2)
        return checkedDefinition(row)
    }
    val (item, bytes) = originalV1Definition(hash)
    val preview = TorrentMetainfoReader.preview(bytes)
    require(preview.infoHashV1 == hash && preview.name == item.originalName)
    return preview to bytes
}
