package io.github.gamesbyian.chunks.snapshots

import java.util.Locale
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only missing-only import proposal. The target inventory MUST be fully
 * loaded from one engine/profile before callers can claim an item is absent.
 *
 * No Add RPC, storage-path change, source deletion or local-engine operation is
 * exposed by this class. A review candidate is NOT an executable transaction:
 * its target Place, capability, privacy, consent and exact-hash postcondition
 * remain independent gates.
 */
internal object SnapshotRestorePreviewV1 {
    data class LocalObservation(val locator: String, val identity: TorrentIdentity?,
                                val registration: String, val place: String) {
        override fun toString() = "Local snapshot observation"
    }

    fun observe(status: LocalTransferStatus) = LocalObservation(status.infoHash,
        when {
            status.identityUnresolved || !status.metadataKnown -> null
            status.verifiedV2Identity != null -> status.verifiedV2Identity
            else -> TorrentIdentity.decode("1:" + status.infoHash.lowercase(Locale.ROOT) + ":")
        }, status.nativeReviewToken, status.savePath)

    enum class Decision {
        ALREADY_PRESENT,
        METADATA_NEEDS_REVIEW,
        MAGNET_NEEDS_REVIEW,
        INVENTORY_ONLY,
        SOURCE_FAILED
    }

    data class Entry(
        val infoHashV1: String,
        val originalName: String,
        val decision: Decision,
        /** Missing, potentially recoverable records are selected for review. */
        val selectedForReview: Boolean,
        /** Untrusted historical display suggestion, never a target Place. */
        val historicalDirectoryHint: String?,
        val displayAlias: String? = null,
        val fileMappings: List<SnapshotFilePriorities.Mapping> = emptyList()
    )

    data class Preview(
        val entries: List<Entry>,
        val targetInventoryCount: Int,
        val containsSettings: Boolean = false,
        val bep52Count: Int = 0,
        val bep52Matches: Int? = null,
        val blockedLocators: Int = 0
    ) {
        val alreadyPresentCount: Int get() = entries.count {
            it.decision == Decision.ALREADY_PRESENT
        }
        val candidateCount: Int get() = entries.count { it.selectedForReview }
        val unavailableCount: Int get() = bep52Count + entries.count {
            it.decision == Decision.INVENTORY_ONLY || it.decision == Decision.SOURCE_FAILED
        }
        /** Never implies Add completed or bytes transferred. */
        val mutationsExecuted: Int get() = 0
    }

    fun plan(
        archive: SnapshotManifestV1.Verified,
        targetObservedHashes: Collection<String>,
        targetInventoryComplete: Boolean,
        local: List<LocalObservation>? = null
    ): Preview {
        require(targetInventoryComplete) {
            tr("snapshots.snapshot_restore_preview_v1.target_inventory_is_not_complete_cannot_safely",
                "Target inventory is not complete; cannot safely identify missing transfers")
        }
        val targetSet = SnapshotTargetInventory.requireValid(targetObservedHashes).hashes
        val identities = local?.let { rows ->
            require(rows.size == targetSet.size)
            rows.associate { row ->
                val locator = row.locator.lowercase(Locale.ROOT)
                require(row.identity == null || row.identity.legacyLocator() == locator)
                locator to row.identity
            }.also { require(it.keys == targetSet) }
        }
        val blocked = identities.orEmpty().filterValues { it == null || it.v2 != null }.keys
        val rows = archive.manifest.items.map { item ->
            val decision = when {
                item.infoHashV1 in blocked -> Decision.INVENTORY_ONLY
                item.infoHashV1 in targetSet -> Decision.ALREADY_PRESENT
                item.recovery == SnapshotManifestV1.Recovery.METAINFO ->
                    Decision.METADATA_NEEDS_REVIEW
                item.recovery == SnapshotManifestV1.Recovery.MAGNET ->
                    Decision.MAGNET_NEEDS_REVIEW
                item.recovery == SnapshotManifestV1.Recovery.INVENTORY ->
                    Decision.INVENTORY_ONLY
                else -> Decision.SOURCE_FAILED
            }
            Entry(
                infoHashV1 = item.infoHashV1,
                originalName = item.originalName,
                decision = decision,
                selectedForReview = decision == Decision.METADATA_NEEDS_REVIEW ||
                    decision == Decision.MAGNET_NEEDS_REVIEW,
                historicalDirectoryHint = item.sourceDirectoryHint,
                displayAlias = item.settings?.displayAlias,
                fileMappings = archive.fileMappings[item.infoHashV1].orEmpty()
            )
        }
        return Preview(rows, targetSet.size,
            archive.manifest.items.any { it.settings != null }, archive.manifest.bep52.size,
            identities?.let { current ->
                archive.manifest.bep52.count { current[it.identity.legacyLocator()] == it.identity }
            }, rows.count { it.infoHashV1 in blocked })
    }
}
