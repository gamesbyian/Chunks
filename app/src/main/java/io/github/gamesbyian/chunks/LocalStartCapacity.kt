package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalQueueActivity
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** A review of manual Start against native automatic thresholds, never a scheduling promise. */
internal class LocalStartCapacity(
    val target: LocalTransferStatus,
    val roster: List<LocalTransferStatus>,
    val limits: LocalQueueActivity,
    val protected: Set<String>
) {
    enum class Action(private val labelMessage: Message) {
        HOLD(message("common.pause_stop", "Pause / Stop")), RETURN(message("common.return_to_queue", "Return to queue")), REMOVE(message("local_start_capacity.remove_and_keep_data", "Remove and keep data")), DELETE(message("local_start_capacity.remove_and_delete_data",
            "Remove and delete data"));
        val label: String get() = labelMessage.text
    }

    enum class Slot(private val labelMessage: Message) {
        DOWNLOAD(message("common.downloads", "Downloads")), SEED(message("common.seeds", "Seeds")), CHECK(message("common.checking_2", "Checking")), TOTAL(message("common.overall", "Overall"));
        val label: String get() = labelMessage.text
    }

    data class Count(val slot: Slot, val observed: Int, val predicted: Int, val limit: Int) {
        val over get() = limit >= 0 && predicted > limit
        val binding get() = over && predicted > observed
        fun line() = "${slot.label} · $observed → $predicted · " +
            (if (limit == -1) tr("common.unlimited_2", "unlimited") else tr("local_start_capacity.limit", "limit {limit}", limit)) +
            (if (binding) " · full" else if (over) " · over" else "")
    }

    private val byHash by lazy { roster.associateBy { it.infoHash } }
    val active by lazy { roster.filter(::occupiesSlot).sortedBy { it.infoHash } }
    val eligible by lazy { active.filter { it.infoHash !in protected } }
    private val byEligibleId by lazy { eligible.associateBy { it.infoHash } }

    private fun occupiesSlot(row: LocalTransferStatus) = !row.stopped && !row.waitingForSlot

    // A live metadata fetch occupies download capacity even before it can be verified as a payload job.
    fun category(job: LocalTransferStatus) = when (job.state) {
        LocalTransferState.DOWNLOADING, LocalTransferState.DOWNLOADING_METADATA -> Slot.DOWNLOAD
        LocalTransferState.SEEDING, LocalTransferState.FINISHED -> Slot.SEED
        LocalTransferState.CHECKING -> Slot.CHECK
        else -> null
    }

    private val occupied by lazy {
        IntArray(Slot.entries.size).apply {
            for (row in roster) if (occupiesSlot(row)) {
                this[Slot.TOTAL.ordinal]++
                category(row)?.let { this[it.ordinal]++ }
            }
        }
    }

    fun counts(selected: Set<String> = emptySet()): List<Count> {
        val released = if (selected.isEmpty()) null else IntArray(Slot.entries.size).apply {
            for (row in active) {
                if (row.infoHash !in selected) continue
                this[Slot.TOTAL.ordinal]++
                category(row)?.let { this[it.ordinal]++ }
            }
        }
        val targetSlot = category(target)
        return Slot.entries.map { slot ->
            val cap = when (slot) {
                Slot.DOWNLOAD -> limits.downloads
                Slot.SEED -> limits.seeds
                Slot.CHECK -> limits.checking
                Slot.TOTAL -> limits.overall
            }
            val now = occupied[slot.ordinal]
            val added = if (slot == Slot.TOTAL || slot == targetSlot) 1 else 0
            Count(slot, now, now - (released?.get(slot.ordinal) ?: 0) + added, cap)
        }
    }

    private val queueByRegistration by lazy { limits.jobs.associateBy { it.registration } }
    val waiters by lazy { roster.filter { it.waitingForSlot }.sortedBy { queueByRegistration[it.nativeReviewToken]?.position } }
    val queueLabel get() = if (waiters.isEmpty()) tr("common.queue_next", "Queue next") else tr("local_start_capacity.join_waiting_downloads",
        "Join waiting downloads")

    // Manual starts bypass native quotas. Seeds can be displaced at an overall cap.
    // No competing waiters, position changes, or exemptions may be assumed away.
    fun canQueueNext() = queueNextBlock() == null

    private val queueNextProblem by lazy { reviewQueueNext() }

    fun queueNextBlock(): String? = queueNextProblem

    private fun reviewQueueNext(): String? {
        if (target.selectionHeld) return tr("local_start_capacity.start_the_reviewed_files_directly_or_keep",
            "Start the reviewed files directly or keep this magnet stopped.")
        if (limits.sessionHeld) return tr("local_start_capacity.the_whole_session_is_paused", "The whole session is paused.")
        if (limits.ignoreSlow) return tr("local_start_capacity.slow_transfers_may_be_exempt_queue_activity",
            "Slow transfers may be exempt. Queue activity can count them at next engine start.")
        if (limits.downloads <= 0 || limits.downloads != active.size)
            return tr("local_start_capacity.this_requires_a_positive_download_limit_filled",
                "This requires a positive download limit filled by automatic downloads.")
        if (limits.overall != -1 && limits.overall < active.size)
            return tr("local_start_capacity.the_current_roster_exceeds_the_overall_limit", "The current roster exceeds the overall limit.")
        if (active.size != eligible.size) return tr("local_start_capacity.an_active_transfer_is_protected_from_queue",
            "An active transfer is protected from queue changes.")
        if (!target.stopped || target.automaticallyManaged || target.state != LocalTransferState.DOWNLOADING ||
            !target.metadataKnown || target.error != null || target.stopsAfterCheck || target.uploadOnly)
            return tr("local_start_capacity.the_selected_job_must_be_a_stopped",
                "The selected job must be a stopped download with verified metadata and no holds.")
        val positions = queueByRegistration
        if (limits.jobs.size != roster.size || positions.size != roster.size)
            return tr("local_start_capacity.the_complete_queue_could_not_be_confirmed", "The complete queue could not be confirmed.")
        val rank = positions[target.nativeReviewToken]?.takeIf { it.paused && !it.managed }?.position
            ?: return tr("local_start_capacity.the_selected_download_has_no_confirmed_queue",
                "The selected download has no confirmed queue position.")
        var last = -1
        val seen = mutableSetOf<Int>()
        for (row in active) {
            val job = positions[row.nativeReviewToken] ?: return tr("local_start_capacity.an_active_registration_changed",
                "An active registration changed.")
            if (!row.automaticallyManaged || row.state != LocalTransferState.DOWNLOADING ||
                !job.managed || job.paused || job.error || job.hash != row.infoHash)
                return tr("local_start_capacity.all_active_transfers_must_be_automatic_downloads",
                    "All active transfers must be automatic downloads without errors.")
            if (job.position !in 0 until rank || !seen.add(job.position))
                return tr("local_start_capacity.the_selected_download_must_follow_every_active",
                    "The selected download must follow every active download.")
            last = maxOf(last, job.position)
        }
        for (row in waiters) {
            val job = positions[row.nativeReviewToken] ?: return tr("local_start_capacity.a_waiting_registration_changed",
                "A waiting registration changed.")
            if (row.infoHash in protected || !row.automaticallyManaged || row.stopped ||
                row.state != LocalTransferState.DOWNLOADING || row.identityUnresolved || !row.metadataKnown ||
                row.stopsAfterCheck || row.error != null || row.uploadOnly || !job.managed || !job.paused ||
                job.error || job.hash != row.infoHash || job.verifiedV2Identity != row.verifiedV2Identity ||
                job.state != row.state) return tr("local_start_capacity.every_waiting_job_must_be_a_verified",
                    "Every waiting job must be a verified automatic download without holds.")
            if (job.position <= last || job.position >= rank)
                return tr("local_start_capacity.the_selected_download_must_follow_all_active",
                    "The selected download must follow all active and waiting downloads in order.")
            last = job.position
        }
        return null
    }

    /** Keep existing individual choices, including explicit Returns that cannot guarantee a slot. */
    fun addHolds(choices: Map<String, Action>, slot: Slot): Map<String, Action> =
        eligible.filter { category(it) == slot }.associate { it.infoHash to Action.HOLD } + choices

    /** Changing the draft never dispatches an action. Each category hold also frees an overall slot. */
    fun suggestHolds(choices: Map<String, Action>): Map<String, Action>? {
        val group = category(target) ?: return null
        val projected = counts(freed(choices))
        fun needed(slot: Slot) = projected.single { it.slot == slot }.let {
            if (it.over) it.predicted - it.limit else 0
        }
        val required = needed(group)
        val total = maxOf(required, needed(Slot.TOTAL))
        if (total == 0) return null
        val candidates = eligible.filter { it.infoHash !in choices && category(it) != null }
            .sortedWith(compareBy<LocalTransferStatus> { category(it) == Slot.CHECK }
                .thenBy { it.downloadPayloadRateBytesPerSecond.toLong() + it.uploadPayloadRateBytesPerSecond })
        val specific = candidates.filter { category(it) == group }.take(required)
        if (specific.size < required || candidates.size < total) return null
        val selected = specific.mapTo(mutableSetOf()) { it.infoHash }
        for (row in candidates) {
            if (selected.size == total) break
            selected.add(row.infoHash)
        }
        return (choices + selected.associateWith { Action.HOLD }).takeIf(::approved)
    }

    fun remainingSlots(choices: Map<String, Action>): List<String> {
        val free = freed(choices)
        return counts(free).filter { it.over && (it.slot == Slot.TOTAL || it.slot == category(target)) }.map { cap ->
            val needed = cap.predicted - cap.limit
            val available = eligible.count { it.infoHash !in free && (cap.slot == Slot.TOTAL || category(it) == cap.slot) }
            when {
                cap.limit == 0 -> tr("local_start_capacity.zero_slots_allowed_pausing_other_jobs_cannot",
                    "{slotLabel} · Zero slots allowed. Pausing other jobs cannot make room.",
                    cap.slot.label)
                needed > available -> tr("local_start_capacity.need_more_slots_only_can_be_freed",
                    "{slotLabel} · Need {needed} more slots. Only {available} can be freed.",
                    cap.slot.label, needed, available)
                else -> tr("local_start_capacity.still_need_more_slot",
                    "{slotLabel} · Still need {needed} more {needed, plural, one {slot.} other {slots.}}",
                    cap.slot.label, needed)
            }
        }
    }

    private val hasManaged by lazy { roster.any { it.automaticallyManaged } }

    fun returnBlock(row: LocalTransferStatus): String? = when {
        row.automaticallyManaged -> tr("local_start_capacity.already_automatically_managed", "Already automatically managed.")
        hasManaged -> tr("local_start_capacity.returning_this_transfer_could_displace_another_automatic",
            "Returning this transfer could displace another automatically managed job.")
        category(row) !in setOf(Slot.DOWNLOAD, Slot.SEED) -> tr("local_start_capacity.only_downloading_or_seeding_jobs_can_return",
            "Only downloading or seeding jobs can return.")
        byEligibleId[row.infoHash] != row -> tr("local_start_capacity.refresh_the_eligible_jobs_first", "Refresh the eligible jobs first.")
        else -> null
    }

    fun canReturn(row: LocalTransferStatus) = returnBlock(row) == null

    fun protectionReason(row: LocalTransferStatus): String = when {
        row.error != null -> tr("local_start_capacity.the_transfer_has_an_engine_error", "The transfer has an engine error.")
        row.stopsAfterCheck -> tr("local_start_capacity.the_transfer_must_stop_after_checking", "The transfer must stop after checking.")
        row.uploadOnly -> tr("local_start_capacity.upload_only_mode_or_an_engine_hold", "Upload-only mode or an engine hold is active.")
        !row.metadataKnown -> tr("local_start_capacity.transfer_metadata_is_incomplete", "Transfer metadata is incomplete.")
        row.name.isBlank() || !row.savePath.startsWith("/") -> tr("local_start_capacity.the_transfer_name_or_folder_could_not",
            "The transfer name or folder could not be confirmed.")
        category(target) == null || active.any { category(it) == null } -> tr("local_start_capacity.at_least_one_slot_category_is_unknown",
            "At least one slot category is unknown.")
        else -> tr("local_start_capacity.another_start_target_or_a_registration_that",
            "Another Start target or a registration that could not be verified.")
    }

    // Automatic jobs may keep running or immediately regain admission.
    fun freed(choices: Map<String, Action>) = choices.filterValues { it != Action.RETURN }.keys

    fun approved(choices: Map<String, Action>) = sufficient(freed(choices)) &&
        choices.all { (id, action) ->
            val row = byEligibleId[id] ?: return@all false
            when (action) {
                Action.RETURN -> canReturn(row)
                Action.HOLD, Action.REMOVE -> true
                Action.DELETE -> !row.identityUnresolved && row.verifiedV2Identity?.let { it.legacyLocator() == row.infoHash } != false
            }
        }

    fun sufficient(selected: Set<String>): Boolean =
        selected.isNotEmpty() && byEligibleId.keys.containsAll(selected) &&
            counts(selected).none { (it.slot == Slot.TOTAL || it.slot == category(target)) && it.over }

    /** Rates and byte counters move naturally. A category transition or a new registration invalidates review. */
    fun matches(current: LocalStartCapacity, done: Map<String, Action>, queued: Boolean = false): Boolean {
        if (target.infoHash != current.target.infoHash ||
            limits.copy(jobs = emptyList()) != current.limits.copy(jobs = emptyList())) return false
        val actual = current.byHash
        if (actual.size != current.roster.size) return false
        var expected = 0
        for (old in roster) {
            val action = done[old.infoHash]
            if (action == Action.REMOVE || action == Action.DELETE) continue
            expected++
            val row = actual[old.infoHash] ?: return false
            val enrolling = queued && old.infoHash == target.infoHash
            val managed = enrolling || action == Action.RETURN || (old.automaticallyManaged && action != Action.HOLD)
            val exact = row.automaticallyManaged == managed &&
                (action == Action.RETURN || row.waitingForSlot == (enrolling || old.waitingForSlot)) &&
                old.nativeReviewToken.isNotBlank() && old.nativeReviewToken == row.nativeReviewToken &&
                old.identityUnresolved == row.identityUnresolved &&
                old.verifiedV2Identity == row.verifiedV2Identity &&
                old.name == row.name && old.savePath == row.savePath && old.state == row.state &&
                old.selectionHeld == row.selectionHeld && old.deferredStartNotice == row.deferredStartNotice &&
                old.metadataKnown == row.metadataKnown && old.uploadOnly == row.uploadOnly &&
                old.error == row.error && old.stopsAfterCheck == row.stopsAfterCheck &&
                row.stopped == (!enrolling && old.stopped || action == Action.HOLD)
            if (!exact) return false
        }
        return expected == actual.size
    }
}
