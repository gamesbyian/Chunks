package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.LocalStartCapacity.Action
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalQueueDeletion
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReadback
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

/** Runs only inside runCombinedLifecycle's Local lease. Every operation uses the existing engine command. */
internal class LocalCapacityStartReview(
    private val engine: LocalTorrentEngine,
    private val hash: String,
    private val batch: Set<String>,
    private val current: () -> Boolean,
    private val verifyPolicy: () -> Boolean,
    private val evidence: MutableList<String>,
    private val owner: ProtocolOperationReceiptOwner = ProtocolOperationReceipts.owner,
    private val selected: UnifiedTransferKey = UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, hash),
    private val generation: String? = null
) {
    class Request(val plan: LocalStartCapacity, val deletionScopes: Map<String, LocalQueueDeletion.Scope>,
        val unavailable: Map<String, String> = emptyMap(),
        val pending: io.github.gamesbyian.chunks.engine.LocalPendingRequest? = null,
        val heldFiles: List<LocalTransferFile>? = null)
    class Approval(val choices: Map<String, Action>, val deletionConsent: Set<String>, val overrideLimit: Boolean,
        val queueNext: Boolean = false, val confirmFiles: Boolean = false)

    private fun receiptKey(row: LocalTransferStatus): ProtocolOperationReceiptOwner.Key {
        val key = if (row.infoHash == hash) selected else UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row)
        return ProtocolOperationReceiptOwner.Key(key.environment.value, key.storedIdentity())
    }

    /** One outstanding journal record per actual dispatch. Never persist names, scopes or callbacks. */
    private suspend fun recorded(
        row: LocalTransferStatus,
        kind: ProtocolOperationKind,
        deletionScope: LocalQueueDeletion.Scope? = null,
        send: suspend () -> LocalCommandOutcome
    ): LocalCommandOutcome {
        val key = receiptKey(row)
        val ticket = (if (kind == ProtocolOperationKind.FULL_REMOVE_DATA) {
            deletionScope?.let { owner.beginReviewedLocalQueueDelete(key, row.nativeReviewToken, it) }
        } else owner.begin(key, row.nativeReviewToken, kind)) ?: return LocalCommandOutcome.REFUSED
        try {
            if (!owner.possibleWrite(ticket)) {
                evidence += tr("local_capacity_start_review.could_not_save_the_pending_action_no",
                    "Could not save the pending action. No request sent for this transfer.")
                return LocalCommandOutcome.REFUSED
            }
            val outcome = send()
            if (outcome == LocalCommandOutcome.VERIFIED)
                owner.complete(ticket, ClientOperationOutcome.Verified(ticket.key.hash, null))
            else if (outcome == LocalCommandOutcome.REFUSED)
                owner.complete(ticket, ClientOperationOutcome.Refused(ticket.key.hash, tr("local_capacity_start_review.refused_before_dispatch",
                    "Refused before dispatch")))
            return outcome
        } finally {
            // Leaves possible writes UNKNOWN on cancellation, lost readback or exception.
            owner.cancel(ticket)
        }
    }

    private fun read(queued: Boolean = false): LocalStartCapacity? = synchronized(engine) {
        val limits = engine.queueActivity() ?: return null
        val roster = engine.baseInventory()
        if (limits.jobs.size != roster.size || roster.any { it.nativeReviewToken.isBlank() }) return null
        val target = roster.singleOrNull { it.infoHash == hash && (if (queued) it.waitingForSlot else it.stopped) } ?: return null
        if (!matchesTarget(target)) return null
        val protected = roster.filter { row ->
            row.infoHash in batch || row.stopsAfterCheck || row.error != null || row.uploadOnly ||
                !row.metadataKnown || row.identityUnresolved || row.name.isBlank() || !row.savePath.startsWith("/")
        }.mapTo(mutableSetOf()) { it.infoHash }
        LocalStartCapacity(target, roster, limits, protected)
    }

    private fun matchesTarget(row: LocalTransferStatus): Boolean =
        selected.environment == EnvironmentSnapshots.LOCAL && selected.identity.legacyLocator() == hash &&
            row.infoHash == hash && (!row.metadataKnown || !row.identityUnresolved) && (generation == null || generation == row.nativeReviewToken) &&
            row.verifiedV2Identity == selected.identity.takeIf { it.v2 != null } &&
            (selected.identity.v2 == null || verified(row))

    private fun resume(target: LocalTransferStatus, authorize: () -> Boolean): LocalCommandOutcome {
        val result = engine.resumeFromCapacityReview(hash, authorize)
        if (result.outcome != LocalCommandOutcome.VERIFIED) return result.outcome
        val observed = result.status ?: return LocalCommandOutcome.UNCERTAIN
        return if (observed.nativeReviewToken == target.nativeReviewToken && matchesTarget(observed))
            LocalCommandOutcome.VERIFIED else LocalCommandOutcome.UNCERTAIN
    }

    private fun verified(row: LocalTransferStatus): Boolean {
        val registration = engine.readVerifiedInfohashes(row.infoHash) ?: return false
        return registration.nativeRegistration == row.nativeReviewToken &&
            if (row.infoHash == hash) registration.identity == selected.identity
            else registration.identity == UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row).identity
    }

    suspend fun start(review: suspend (Request) -> Approval?): LocalCommandOutcome {
        val context = currentCoroutineContext()
        var approvedFiles: List<LocalTransferFile>? = null
        fun files() = engine.readFilePriorities(hash, io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.MAX_FILES)
        fun allowed() = context.isActive && current() && engine.capacityStartAllowed() &&
            (approvedFiles == null || files() == approvedFiles)
        fun refuse(message: String): LocalCommandOutcome {
            evidence += message
            return LocalCommandOutcome.REFUSED
        }
        val plan = read() ?: return refuse(tr("local_capacity_start_review.refresh_the_complete_local_queue_before_starting",
            "Refresh the complete Local queue before starting."))
        if (owner.blocksWrite(receiptKey(plan.target)))
            return refuse(tr("local_capacity_start_review.check_the_previous_operation_in_details_before",
                "Check the previous operation in Details before starting."))
        if (!allowed() || !verifyPolicy()) return refuse(tr("local_capacity_start_review.check_this_devices_start_conditions_and_speed",
            "Check this device’s Start conditions and speed limits."))
        if (plan.target.selectionHeld) {
            val target = plan.target
            val registration = LocalFolderOwner(selected.identity, target.nativeReviewToken, target.savePath)
            val shown = files()?.takeIf { list -> list.any { it.wanted } && list.all { it.registration == registration } }
                ?: return refuse(tr("local_capacity_start_review.check_the_held_magnets_file_selection_in",
                    "Check the held magnet’s file selection in Details before starting."))
            val decision = review(Request(plan, emptyMap(), heldFiles = shown))
            if (decision == null || !decision.confirmFiles || decision.queueNext || decision.overrideLimit ||
                decision.choices.isNotEmpty() || decision.deletionConsent.isNotEmpty())
                return refuse(tr("local_capacity_start_review.file_review_cancelled_no_queue_changes_sent",
                    "File review cancelled. No queue changes sent."))
            approvedFiles = shown
            if (!allowed() || !verifyPolicy() || owner.blocksWrite(receiptKey(target)) ||
                read()?.let { plan.matches(it, emptyMap()) } != true)
                return refuse(tr("local_capacity_start_review.the_files_queue_or_policy_changed_review",
                    "The files, queue or policy changed. Review again."))
        }
        if (plan.counts().none { it.binding }) {
            // Pending topics do not yet identify a durable transfer. Every resolved
            // registration, including v1 without a binding limit, uses the queue journal.
            if (plan.target.metadataKnown) return recorded(plan.target, ProtocolOperationKind.START) {
                resume(plan.target) { allowed() && read()?.let { plan.matches(it, emptyMap()) } == true }
            }
            return resume(plan.target) {
                allowed() && read()?.let { plan.matches(it, emptyMap()) } == true
            }
        }
        if (!plan.target.metadataKnown) {
            // A pending registration can authorize its own metadata fetch, never
            // changes to a different job or a bypass of the later payload review.
            val target = plan.target
            fun pending() = engine.pendingRequest(hash, target.nativeReviewToken, target.savePath)
            val request = pending() ?: return refuse(tr("local_capacity_start_review.refresh_the_saved_magnet_before_fetching_metadata",
                "Refresh the saved magnet before fetching metadata."))
            if (plan.limits.sessionHeld || request.startRequested || target.error != null ||
                target.state != io.github.gamesbyian.chunks.engine.LocalTransferState.DOWNLOADING_METADATA)
                return refuse(tr("local_capacity_start_review.check_the_stopped_magnet_and_session_before",
                    "Check the stopped magnet and session before starting."))
            val protected = LocalStartCapacity(target, plan.roster, plan.limits, plan.roster.map { it.infoHash }.toSet())
            val approval = review(Request(protected, emptyMap(), pending = request))
                ?: return refuse(tr("local_capacity_start_review.metadata_lookup_cancelled_no_queue_changes_sent",
                    "Metadata lookup cancelled. No queue changes sent."))
            if (!approval.overrideLimit || approval.queueNext || approval.choices.isNotEmpty() ||
                approval.deletionConsent.isNotEmpty() || !verifyPolicy())
                return refuse(tr("local_capacity_start_review.only_this_magnet_lookup_can_be_started",
                    "Only this magnet lookup can be started here."))
            return resume(target) {
                allowed() && !owner.blocksWrite(receiptKey(target)) &&
                    read()?.let { plan.matches(it, emptyMap()) } == true && pending()?.let {
                        !it.startRequested && it.v1 == request.v1 && it.proposedV2 == request.proposedV2 &&
                            it.indices == request.indices
                    } == true
            }
        }
        if (!verified(plan.target) || plan.limits.sessionHeld)
            return refuse(tr("local_capacity_start_review.the_target_identity_or_session_state_needs",
                "The target identity or session state needs a fresh review."))
        val knownCategories = plan.category(plan.target) != null && plan.active.all { plan.category(it) != null }
        val eligible = if (knownCategories) plan.eligible.filter { verified(it) && !owner.blocksWrite(receiptKey(it)) } else emptyList()
        val reviewed = LocalStartCapacity(plan.target, plan.roster, plan.limits,
            plan.protected + (plan.eligible - eligible.toSet()).map { it.infoHash } +
                plan.waiters.filter { !verified(it) || owner.blocksWrite(receiptKey(it)) }.map { it.infoHash })
        val unavailable = mutableMapOf<String, String>()
        val fetching = plan.active.any { !it.metadataKnown }
        val scopes = eligible.mapNotNull { row ->
            if (fetching) {
                unavailable[row.infoHash] = tr("local_capacity_start_review.wait_for_active_metadata_fetches_to_finish",
                    "Wait for active metadata fetches to finish before reviewing file deletion.")
                return@mapNotNull null
            }
            when (val result = engine.queueDeletionScope(row)) {
                is LocalQueueDeletion.Blocked -> { unavailable[row.infoHash] = result.reason; null }
                is LocalQueueDeletion.Scope -> row.infoHash to result
            }
        }.toMap()
        if (!allowed()) return refuse(tr("local_capacity_start_review.the_reviewed_client_changed", "The reviewed client changed."))
        val approval = review(Request(reviewed, scopes, unavailable)) ?: return refuse(tr("local_capacity_start_review.queue_review_cancelled_no_queue_changes_sent",
            "Queue review cancelled. No queue changes sent."))
        val choices = approval.choices.toMap()
        val deletes = choices.filterValues { it == Action.DELETE }.keys
        if (approval.queueNext) {
            if (approval.overrideLimit || choices.isNotEmpty() || approval.deletionConsent.isNotEmpty() ||
                !reviewed.canQueueNext()) return refuse(tr("local_capacity_start_review.review_queue_next_again",
                    "Review Queue next again."))
            fun sameQueue(queued: Boolean): Boolean {
                if (!allowed()) return false
                val latest = read(queued) ?: return false
                val expectedQueue = reviewed.limits.jobs
                val currentQueue = latest.limits.jobs
                return reviewed.matches(latest, emptyMap(), queued) && currentQueue.size == expectedQueue.size &&
                    expectedQueue.indices.all {
                        currentQueue[it].registration == expectedQueue[it].registration &&
                            currentQueue[it].position == expectedQueue[it].position
                    } &&
                    (queued || latest.canQueueNext()) && verified(plan.target) &&
                    (eligible + reviewed.waiters).all { verified(it) && !owner.blocksWrite(receiptKey(it)) }
            }
            if (!verifyPolicy() || !sameQueue(false)) return refuse(tr("local_capacity_start_review.the_queue_changed_review_again",
                "The queue changed. Review again."))
            return recorded(plan.target, ProtocolOperationKind.RETURN_TO_QUEUE) {
                val result = engine.enqueuePausedDownload(plan.target) { sameQueue(false) }
                if (result == LocalCommandOutcome.REFUSED) return@recorded result
                if (result != LocalCommandOutcome.VERIFIED || !sameQueue(true)) return@recorded LocalCommandOutcome.UNCERTAIN
                delay(500)
                if (!sameQueue(true)) return@recorded LocalCommandOutcome.UNCERTAIN
                val position = if (reviewed.waiters.isEmpty()) tr("local_capacity_start_review.queued_next", "Queued next") else
                    tr("local_capacity_start_review.joined_the_queue_downloads_ahead_waiting_for",
                        "Joined the queue · downloads ahead waiting for a slot · {waitersCount}",
                        reviewed.waiters.size)
                evidence += tr("local_capacity_start_review.on_this_device_waiting_for_a_download",
                    "{targetName} · {position} on this device. Waiting for a download slot.",
                    plan.target.name, position)
                LocalCommandOutcome.VERIFIED
            }
        }
        if (deletes != approval.deletionConsent || !scopes.keys.containsAll(deletes) ||
            (if (approval.overrideLimit) choices.isNotEmpty() else !reviewed.approved(choices)))
            return refuse(tr("local_capacity_start_review.review_all_selected_actions_and_deletion_scopes",
                "Review all selected actions and deletion scopes again."))
        val done = linkedMapOf<String, Action>()
        fun fresh(): Boolean {
            if (!allowed()) return false
            val latest = read() ?: return false
            return reviewed.matches(latest, done) && verified(plan.target) &&
                eligible.all { row ->
                    row.infoHash !in choices || row.infoHash in done || verified(row) &&
                        (row.infoHash !in deletes || engine.queueDeletionScope(row) == scopes[row.infoHash])
                }
        }
        if (!verifyPolicy() || !fresh()) return refuse(tr("local_capacity_start_review.queue_or_policy_changed_no_changes_sent",
            "Queue or policy changed. No changes sent. Review again."))
        val selected = eligible.filter { it.infoHash in choices }
        if (selected.any { owner.blocksWrite(receiptKey(it)) })
            return refuse(tr("local_capacity_start_review.check_previous_operations_in_details_before_changing",
                "Check previous operations in Details before changing the queue."))
        val receipts = selected.map { row -> tr("local_capacity_start_review.not_attempted",
            "{rowName} · {getValueLabel} · not attempted",
            row.name, choices.getValue(row.infoHash).label) }.toMutableList()
        try {
            for ((index, row) in selected.withIndex()) {
                context.ensureActive()
                val key = row.infoHash
                val action = choices.getValue(key)
                val label = "${row.name} · ${action.label}"
                if (!verifyPolicy() || !fresh()) return refuse(tr("local_capacity_start_review.queue_changed_remaining_actions_and_start_withheld",
                    "Queue changed. Remaining actions and Start withheld."))
                val kind = when (action) {
                    Action.HOLD -> ProtocolOperationKind.STOP
                    Action.RETURN -> ProtocolOperationKind.RETURN_TO_QUEUE
                    Action.REMOVE -> ProtocolOperationKind.REMOVE
                    Action.DELETE -> if (row.verifiedV2Identity?.let { it.v1 == null } == true)
                        ProtocolOperationKind.FULL_REMOVE_DATA else ProtocolOperationKind.REMOVE_DATA
                }
                val outcome = recorded(row, kind, scopes[key]) {
                    if (!verifyPolicy() || !fresh()) return@recorded LocalCommandOutcome.REFUSED
                    receipts[index] = "$label · uncertain"
                    val confirmed = when (action) {
                        Action.RETURN -> {
                            val result = engine.returnToQueueIfMatching(row, ::fresh)
                            if (result != LocalCommandOutcome.VERIFIED) return@recorded result
                            verified(row)
                        }
                        Action.HOLD -> {
                            val stopped = engine.pauseIfMatching(row, 5_000) { !it.stopped && fresh() }
                            stopped.outcome == LocalCommandOutcome.VERIFIED &&
                                stopped.status?.let { engine.saveReviewedStop(it, 5_000) } == true && verified(row)
                        }
                        Action.REMOVE -> synchronized(engine) {
                            if (!fresh()) return@recorded LocalCommandOutcome.REFUSED
                            if (row.verifiedV2Identity != null)
                                EngineLocalDetailsPort(engine).removeVerifiedKeepingData(row)
                            else engine.removeKeepingDataIfMatching(key, row.name, row.savePath, row.nativeReviewToken)
                        } && drained(key) && (row.verifiedV2Identity == null ||
                            !readLocalQueueMembership(engine, receiptKey(row).hash))
                        Action.DELETE -> {
                            val receipt = synchronized(engine) {
                                if (!fresh()) return@recorded LocalCommandOutcome.REFUSED
                                engine.removeQueuePayload(row, scopes.getValue(key))
                            }
                            val absence = receipt.awaitReadback()
                            val retired = drained(key)
                            receipts[index] = tr("local_capacity_start_review.job_absence_confirmed_files",
                                "{label} · job absence {retired, select, yes {confirmed} other {unconfirmed}} · files {absence}",
                                label, retired, absence)
                            receipt.dispatch == LocalDeleteDataDispatch.REQUESTED && retired &&
                                absence == LocalDeleteDataReadback.ABSENT &&
                                (row.verifiedV2Identity == null || !readLocalQueueMembership(engine, receiptKey(row).hash))
                        }
                    }
                    if (confirmed) LocalCommandOutcome.VERIFIED else LocalCommandOutcome.UNCERTAIN
                }
                if (outcome != LocalCommandOutcome.VERIFIED)
                    return refuse(tr("local_capacity_start_review.action_not_confirmed_start_withheld_check_transfers",
                        "Action not confirmed. Start withheld. Check Transfers before another change."))
                done[key] = action
                receipts[index] = if (action == Action.DELETE) tr("local_capacity_start_review.job_and_file_absence_confirmed",
                    "{label} · job and file absence confirmed",
                    label)
                    else "$label · confirmed"
                if (!fresh()) return refuse(tr("local_capacity_start_review.the_observed_queue_changed_remaining_actions_and",
                    "The observed queue changed. Remaining actions and Start withheld."))
            }
            if (!verifyPolicy() || !fresh()) return refuse(tr("local_capacity_start_review.start_withheld_review_current_policy_and_capacity",
                "Start withheld. Review current policy and capacity."))
            return recorded(plan.target, ProtocolOperationKind.START) {
                if (!verifyPolicy()) return@recorded LocalCommandOutcome.REFUSED
                resume(plan.target) {
                    fresh() && (approval.overrideLimit || read()?.counts()?.none { it.binding } == true)
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return LocalCommandOutcome.UNCERTAIN
        } finally {
            evidence.addAll(receipts)
        }
    }

    private suspend fun drained(key: String): Boolean = withTimeoutOrNull(5_000) {
        while (!engine.retiredNativeHandleDrained(key)) delay(100)
        engine.completeIdentityInventory()?.contains(key) == false
    } == true
}


internal fun LocalCapacityDialog.startHandler(
    context: Context, chosen: Set<UnifiedTransferKey>, results: MutableList<String>, current: () -> Boolean
): suspend (LocalTorrentEngine, UnifiedTransferKey, String) -> LocalCommandOutcome {
    val batch = chosen.filter { it.environment == EnvironmentSnapshots.LOCAL }.map { it.identity.legacyLocator() }.toSet()
    return handler@{ engine, key, generation ->
        if (key !in chosen || generation.isBlank()) return@handler LocalCommandOutcome.REFUSED
        val hash = key.identity.legacyLocator()
        LocalCapacityStartReview(engine, hash, batch,
            current = { current() && LocalEngineHolder.current() === engine },
            verifyPolicy = { LocalEngineHolder.verifySpeedForStart(context, engine) },
            evidence = results, selected = key, generation = generation).start(::review)
    }
}
