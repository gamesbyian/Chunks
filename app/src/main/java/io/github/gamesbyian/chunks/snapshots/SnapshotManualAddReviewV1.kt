package io.github.gamesbyian.chunks.snapshots

import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * A reviewed snapshot definition may populate the existing local Add form.
 * This never mutates an engine or writes a file, and MUST NOT be mistaken for
 * an authorized journal-backed restore transaction. The user still reviews
 * an actual destination and separately confirms Add.
 */
internal object SnapshotManualAddReviewV1 {
    fun prepareDocument(
        verified: SnapshotManifestV1.Verified,
        reviewedEntry: SnapshotRestorePreviewV1.Entry,
        frozenTargetHashes: List<String>,
        currentTargetHashes: List<String>,
        frozenGeneration: Long,
        currentGeneration: Long,
        completeFreshTarget: Boolean
    ): SnapshotVerifiedTorrentDocumentV1.Prepared {
        require(completeFreshTarget && frozenGeneration == currentGeneration &&
            frozenTargetHashes == currentTargetHashes) {
            tr("snapshots.snapshot_manual_add_review_v1.local_inventory_changed_after_snapshot_comparison_reopen",
                "Local inventory changed after snapshot comparison; reopen the archive")
        }
        require(reviewedEntry.decision ==
            SnapshotRestorePreviewV1.Decision.METADATA_NEEDS_REVIEW &&
            reviewedEntry.selectedForReview) {
            tr("snapshots.snapshot_manual_add_review_v1.only_missing_verified_torrent_definitions_can_populate",
                "Only missing verified torrent definitions can populate Add review")
        }
        val target = verifiedTargetHashes(currentTargetHashes)
        require(reviewedEntry.infoHashV1 !in target) {
            tr("snapshots.snapshot_manual_add_review_v1.torrent_already_exists_in_the_local_device",
                "Torrent already exists in the local device inventory")
        }
        val matched = verified.manifest.items.singleOrNull {
            it.infoHashV1 == reviewedEntry.infoHashV1 &&
                it.originalName == reviewedEntry.originalName
        } ?: throw IllegalArgumentException(tr("snapshots.snapshot_manual_add_review_v1.snapshot_row_does_not_match_reviewed_torrent",
            "Snapshot row does not match reviewed torrent"))
        require(matched.recovery == SnapshotManifestV1.Recovery.METAINFO) {
            tr("snapshots.snapshot_manual_add_review_v1.original_complete_torrent_definition_is_absent",
                "Original complete torrent definition is absent")
        }
        return SnapshotVerifiedTorrentDocumentV1.prepare(verified, reviewedEntry.infoHashV1)
    }

    /**
     * The same fences for a magnet-only record: it can only prefill an Add
     * draft, and only when its btih is exactly the reviewed missing identity.
     */
    fun prepareMagnet(
        verified: SnapshotManifestV1.Verified,
        reviewedEntry: SnapshotRestorePreviewV1.Entry,
        frozenTargetHashes: List<String>,
        currentTargetHashes: List<String>,
        frozenGeneration: Long,
        currentGeneration: Long,
        completeFreshTarget: Boolean
    ): String {
        require(completeFreshTarget && frozenGeneration == currentGeneration &&
            frozenTargetHashes == currentTargetHashes) {
            tr("snapshots.snapshot_manual_add_review_v1.target_inventory_changed_after_snapshot_comparison_reope",
                "Target inventory changed after snapshot comparison; reopen the archive")
        }
        require(reviewedEntry.decision == SnapshotRestorePreviewV1.Decision.MAGNET_NEEDS_REVIEW &&
            reviewedEntry.selectedForReview) {
            tr("snapshots.snapshot_manual_add_review_v1.only_missing_magnet_records_can_populate_an",
                "Only missing magnet records can populate an Add review")
        }
        val target = verifiedTargetHashes(currentTargetHashes)
        require(reviewedEntry.infoHashV1 !in target) {
            tr("snapshots.snapshot_manual_add_review_v1.torrent_already_exists_in_the_target_inventory",
                "Torrent already exists in the target inventory")
        }
        val matched = verified.manifest.items.singleOrNull {
            it.infoHashV1 == reviewedEntry.infoHashV1 && it.originalName == reviewedEntry.originalName
        } ?: throw IllegalArgumentException(tr("snapshots.snapshot_manual_add_review_v1.snapshot_row_does_not_match_reviewed_torrent",
            "Snapshot row does not match reviewed torrent"))
        val magnet = requireNotNull(matched.magnet?.takeIf {
            matched.recovery == SnapshotManifestV1.Recovery.MAGNET
        }) { tr("snapshots.snapshot_manual_add_review_v1.snapshot_record_has_no_magnet", "Snapshot record has no magnet") }
        val btih = Regex("(?i)[?&]xt=urn:btih:([0-9a-f]{40})(?:&|$)").findAll(magnet)
            .map { it.groupValues[1].lowercase(Locale.ROOT) }.toList()
        require(magnet.startsWith("magnet:?") && btih == listOf(reviewedEntry.infoHashV1)) {
            tr("snapshots.snapshot_manual_add_review_v1.snapshot_magnet_does_not_name_exactly_the",
                "Snapshot magnet does not name exactly the reviewed identity")
        }
        return magnet
    }

    /**
     * A complete inventory is only useful as an absence proof when every
     * identity is well-formed and unambiguous. Apply the same fail-closed
     * check to both original-metainfo and magnet-only manual Add drafts.
     */
    private fun verifiedTargetHashes(hashes: List<String>): Set<String> {
        require(hashes.size <= SnapshotTargetInventory.MAX_ROWS) { tr("snapshots.snapshot_manual_add_review_v1.target_inventory_exceeds_comparison_limit",
            "Target inventory exceeds comparison limit") }
        return requireNotNull(SnapshotTargetInventory.read(hashes)) {
            tr("snapshots.snapshot_manual_add_review_v1.target_inventory_contains_unsupported_or_duplicated_iden",
                "Target inventory contains unsupported or duplicated identities")
        }.hashes
    }
}
