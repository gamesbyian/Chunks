package io.github.gamesbyian.chunks.snapshots

import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/** One observed target roster, validated for exact comparisons. Callers establish that the read was complete. */
internal class SnapshotTargetInventory private constructor(val hashes: Set<String>) {
    companion object {
        const val MAX_ROWS = 20_000

        fun requireValid(values: Collection<String>): SnapshotTargetInventory =
            requireValid(values) { it }

        fun read(values: Collection<String>?): SnapshotTargetInventory? =
            if (values == null) null else read(values) { it }

        fun <T> read(rows: Collection<T>, observedHash: (T) -> String): SnapshotTargetInventory? =
            try { requireValid(rows, observedHash) } catch (_: IllegalArgumentException) { null }

        private fun <T> requireValid(rows: Collection<T>, observedHash: (T) -> String): SnapshotTargetInventory {
            require(rows.size <= MAX_ROWS) { tr("snapshots.snapshot_target_inventory.target_inventory_too_large_for_a_bounded",
                "Target inventory too large for a bounded restore comparison") }
            val hashes = LinkedHashSet<String>(rows.size)
            for (row in rows) {
                val hash = observedHash(row).lowercase(Locale.ROOT)
                require((hash.length == 40 || hash.length == 64) && hash.all { it in '0'..'9' || it in 'a'..'f' }) {
                    tr("snapshots.snapshot_target_inventory.target_inventory_contains_unsupported_or_malformed_v1",
                        "Target inventory contains unsupported or malformed v1 identity")
                }
                hashes.add(hash)
            }
            require(hashes.size == rows.size) { tr("snapshots.snapshot_target_inventory.target_inventory_contains_duplicate_identities",
                "Target inventory contains duplicate identities") }
            return SnapshotTargetInventory(hashes)
        }
    }
}
