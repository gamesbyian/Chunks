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
        HOLD("Pause / Stop"), RETURN("Return to queue"), REMOVE("Remove and keep data"), DELETE("Remove and delete data")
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

    val active = roster.filterNot { it.stopped || it.waitingForSlot }.sortedBy { it.infoHash }
    val eligible = active.filter { it.infoHash !in protected }
    private val byEligibleId = eligible.associateBy { it.infoHash }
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

    private val hasManaged = roster.any { it.automaticallyManaged }

    fun returnBlock(row: LocalTransferStatus): String? = when {
        row.automaticallyManaged -> "Already automatically managed."
        hasManaged -> "Returning this transfer could displace another automatically managed job."
        category(row) !in setOf(Slot.DOWNLOAD, Slot.SEED) -> "Only downloading or seeding jobs can return."
        byEligibleId[row.infoHash] != row -> "Refresh the eligible jobs first."
        else -> null
    }

    fun canReturn(row: LocalTransferStatus) = returnBlock(row) == null

    fun protectionReason(row: LocalTransferStatus): String = when {
        row.error != null -> "The transfer has an engine error."
        row.stopsAfterCheck -> "The transfer must stop after checking."
        row.uploadOnly -> "Upload-only mode or an engine hold is active."
        !row.metadataKnown -> "Transfer metadata is incomplete."
        row.name.isBlank() || !row.savePath.startsWith("/") -> "The transfer name or folder could not be confirmed."
        category(target) == null || active.any { category(it) == null } -> "At least one slot category is unknown."
        else -> "Another Start target or a registration that could not be verified."
    }

    // Automatic jobs may keep running or immediately regain admission.
    fun freed(choices: Map<String, Action>) = choices.filterValues { it != Action.RETURN }.keys

    fun approved(choices: Map<String, Action>) = sufficient(freed(choices)) &&
        choices.all { (id, action) ->
            val row = byEligibleId[id] ?: return@all false
            when (action) {
                Action.RETURN -> canReturn(row)
                Action.HOLD, Action.REMOVE -> true
                Action.DELETE -> row.verifiedV2Identity == null
            }
        }

    fun sufficient(selected: Set<String>): Boolean =
        selected.isNotEmpty() && eligible.map { it.infoHash }.containsAll(selected) &&
            counts(selected).none { (it.slot == Slot.TOTAL || it.slot == category(target)) && it.over }

    /** Rates and byte counters move naturally. A category transition or a new registration invalidates review. */
    fun matches(current: LocalStartCapacity, done: Map<String, Action>): Boolean {
        if (target.infoHash != current.target.infoHash ||
            limits.copy(jobs = emptyList()) != current.limits.copy(jobs = emptyList())) return false
        val expected = roster.filter { done[it.infoHash] !in setOf(Action.REMOVE, Action.DELETE) }
        val byHash = current.roster.associateBy { it.infoHash }
        return expected.size == byHash.size && byHash.size == current.roster.size && expected.all { old ->
            val row = byHash[old.infoHash] ?: return@all false
            val action = done[old.infoHash]
            val managed = action == Action.RETURN || (old.automaticallyManaged && action != Action.HOLD)
            row.automaticallyManaged == managed &&
                (action == Action.RETURN || row.waitingForSlot == old.waitingForSlot) &&
                old.nativeReviewToken.isNotBlank() && old.nativeReviewToken == row.nativeReviewToken &&
                old.identityUnresolved == row.identityUnresolved &&
                old.verifiedV2Identity == row.verifiedV2Identity &&
                old.name == row.name && old.savePath == row.savePath && old.state == row.state &&
                old.metadataKnown == row.metadataKnown && old.uploadOnly == row.uploadOnly &&
                old.error == row.error && old.stopsAfterCheck == row.stopsAfterCheck &&
                row.stopped == (old.stopped || done[old.infoHash] == Action.HOLD)
        }
    }
}
