package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.l10n.tr

/**
 * A source-exact background-media inventory, independent of display filters and composed
 * list rows. Every key needs a complete, fresh, LIVE read AND a currently authorized account scope.
 *
 * Old in-flight callbacks may only continue while the exact profile, original
 * title and environment/hash still belong to a freshly observed current inventory.
 * A newer LIVE read of the same account/job is continuity, not a new identity:
 * invalidating on every fresh timestamp would starve offscreen work. A changed
 * privacy lifecycle/policy generation nevertheless revokes old provider callbacks
 * even if the identical profile and title later become unlocked again.
 * Caller passes this snapshot as the expected state and compares it with the latest
 * snapshot at the moment of *each* network or storage commit.
 */
class AuthorizedMediaInventorySnapshot private constructor(
    private val witnesses: Map<MediaTransferKey, Witness>,
    /** The privacy lifecycle/policy generation every witness in this snapshot was built under. */
    val privacyEpoch: String
) {
    private data class Witness(val accountScope: String, val originalName: String)

    // Most inventory ticks equal the previous one. Materialize controller rows only when used.
    val entries: List<Pair<MediaTransferKey, String>> by lazy {
        buildList(witnesses.size) { witnesses.forEach { (key, witness) -> add(key to witness.originalName) } }
    }

    internal fun isEmpty(): Boolean = witnesses.isEmpty()
    internal operator fun contains(key: MediaTransferKey): Boolean = key in witnesses

    // Row order is the controller's work order. Compare observations without building another row list.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AuthorizedMediaInventorySnapshot || privacyEpoch != other.privacyEpoch ||
            witnesses.size != other.witnesses.size) return false
        val expected = other.witnesses.entries.iterator()
        return witnesses.entries.all { it == expected.next() }
    }

    override fun hashCode(): Int = 31 * witnesses.hashCode() + privacyEpoch.hashCode()

    fun stillAuthorizes(key: MediaTransferKey, current: AuthorizedMediaInventorySnapshot): Boolean =
        privacyEpoch == current.privacyEpoch && witnesses[key]?.let { it == current.witnesses[key] } == true

    companion object {
        fun build(sources: List<EnvironmentTransferSnapshot>,
                  ownerScopes: Map<EnvironmentId, String>,
                  privacyEpoch: String): AuthorizedMediaInventorySnapshot {
            require(privacyEpoch.isNotBlank()) { tr("common.privacy_generation_witness_must_be_explicit",
                "Privacy generation witness must be explicit") }
            // Multiple snapshots claiming one environment would make profile identity
            // ambiguous. Fail the entire projection closed rather than guess.
            val environments = HashSet<EnvironmentId>()
            if (!sources.all { environments.add(it.environment) })
                return AuthorizedMediaInventorySnapshot(emptyMap(), privacyEpoch)
            val found = LinkedHashMap<MediaTransferKey, Witness>()
            for (source in sources) {
                // A timestamped LIVE label without a *complete* inventory is
                // insufficient: rTorrent may have returned a filtered view, or
                // the local/remote adapter may have dropped duplicate/invalid jobs.
                // Neither incomplete state authorizes third-party name disclosure.
                // Fresh read time is a precondition, not a fingerprint: continued
                // valid reads of the same account/job should not starve lookups.
                if (!source.canClaimCompleteLiveInventory) continue
                val scope = ownerScopes[source.environment]?.takeIf { it.isNotBlank() } ?: continue
                for (job in source.transfers) {
                    val key = MediaTransferKey.of(job.privateRecordKey ?: continue)
                    found[key] = Witness(scope, job.originalName)
                }
            }
            return AuthorizedMediaInventorySnapshot(found, privacyEpoch)
        }
    }
}
