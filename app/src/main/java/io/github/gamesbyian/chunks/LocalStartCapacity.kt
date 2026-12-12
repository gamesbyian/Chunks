package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalQueueActivity
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus

/** A review of manual Start against native automatic thresholds, never a scheduling promise. */
internal class LocalStartCapacity(
    val target: LocalTransferStatus,
    val roster: List<LocalTransferStatus>,
    val limits: LocalQueueActivity,
    val protected: Set<String>
) {
    enum class Action(val label: String) {
        HOLD("Pause / Stop"), REMOVE("Remove and keep data"), DELETE("Remove and delete data")
    }

    enum class Slot(val label: String) {
        DOWNLOAD("Downloads"), SEED("Seeds"), CHECK("Checking"), TOTAL("Overall")
    }

    data class Count(val slot: Slot, val observed: Int, val predicted: Int, val limit: Int) {
        val over get() = limit >= 0 && predicted > limit
        val binding get() = over && predicted > observed
        fun line() = "${slot.label} · $observed → $predicted · " +
            (if (limit == -1) "unlimited" else "limit $limit") +
            (if (binding) " · full" else if (over) " · over" else "")
    }

    val active = roster.filterNot { it.stopped }.sortedBy { it.infoHash }
    val eligible = active.filter { it.infoHash !in protected }
    fun category(job: LocalTransferStatus) = when (job.state) {
        LocalTransferState.DOWNLOADING -> Slot.DOWNLOAD
        LocalTransferState.SEEDING, LocalTransferState.FINISHED -> Slot.SEED
        LocalTransferState.CHECKING -> Slot.CHECK
        else -> null
    }

    fun counts(selected: Set<String> = emptySet()): List<Count> = Slot.entries.map { kind ->
        val cap = when (kind) {
            Slot.DOWNLOAD -> limits.downloads
            Slot.SEED -> limits.seeds
            Slot.CHECK -> limits.checking
            Slot.TOTAL -> limits.overall
        }
        fun occupies(row: LocalTransferStatus) = kind == Slot.TOTAL || category(row) == kind
        val now = active.count(::occupies)
        Count(kind, now, active.count { it.infoHash !in selected && occupies(it) } +
            (if (occupies(target)) 1 else 0), cap)
    }

    fun sufficient(selected: Set<String>): Boolean =
        selected.isNotEmpty() && eligible.map { it.infoHash }.containsAll(selected) &&
            counts(selected).none { (it.slot == Slot.TOTAL || it.slot == category(target)) && it.over }

    /** Rates and byte counters move naturally. A category transition or a new registration invalidates review. */
    fun matches(current: LocalStartCapacity, done: Map<String, Action>): Boolean {
        if (target.infoHash != current.target.infoHash ||
            limits.copy(jobs = emptyList()) != current.limits.copy(jobs = emptyList())) return false
        val expected = roster.filter { done[it.infoHash] == null || done[it.infoHash] == Action.HOLD }
        val byHash = current.roster.associateBy { it.infoHash }
        return expected.size == byHash.size && byHash.size == current.roster.size && expected.all { old ->
            val row = byHash[old.infoHash] ?: return@all false
            old.nativeReviewToken.isNotBlank() && old.nativeReviewToken == row.nativeReviewToken &&
                old.name == row.name && old.savePath == row.savePath && old.state == row.state &&
                old.metadataKnown == row.metadataKnown && old.uploadOnly == row.uploadOnly &&
                old.error == row.error && old.stopsAfterCheck == row.stopsAfterCheck &&
                row.stopped == (old.stopped || done[old.infoHash] == Action.HOLD)
        }
    }
}
