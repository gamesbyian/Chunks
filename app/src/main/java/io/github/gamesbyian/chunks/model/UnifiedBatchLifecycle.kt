package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.rpc.LifecycleOutcome
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Evidence for one transfer's command, using the same words in every
 * environment. ACKNOWLEDGED means the engine accepted the request but a
 * readback has not yet shown the requested state; UNCERTAIN means it may or
 * may not have applied and must be reconciled by a fresh read, never retried.
 */
enum class CommandEvidence { VERIFIED, ALREADY_SATISFIED, ACKNOWLEDGED, REFUSED, UNCERTAIN, NOT_ATTEMPTED }

/** Engine-neutral reply from an environment's existing guarded adapter. */
/** HELD: nothing was sent; this one needs its own review, and the rest of the batch may continue. */
enum class LifecycleReply { VERIFIED, ACKNOWLEDGED, REFUSED, UNCERTAIN, NOT_FOUND, HELD }

/**
 * Reviewed Start/Stop over an explicit cross-environment selection.
 *
 * Every selected key is executed only by the adapter registered for its own
 * environment; there is no fallback to another engine. An environment that
 * is not LIVE, has no adapter or has an incomplete inventory refuses its
 * items. The first unverified, UNCERTAIN or failed attempted command halts the whole batch: later
 * items in every environment are NOT_ATTEMPTED and nothing is retried.
 */
object UnifiedBatchLifecycle {
    const val MAX_ITEMS = 512

    data class Target(val key: UnifiedTransferKey, val started: Boolean?)

    fun interface Adapter {
        suspend fun setStarted(key: UnifiedTransferKey, start: Boolean): LifecycleReply
    }

    data class ItemResult(val key: UnifiedTransferKey, val evidence: CommandEvidence, val reason: String? = null)

    data class EnvironmentReport(val environment: EnvironmentId, val items: List<ItemResult>) {
        fun count(evidence: CommandEvidence) = items.count { it.evidence == evidence }
    }

    data class Report(
        val start: Boolean,
        val environments: List<EnvironmentReport>,
        /** First rejected/uncertain executed command that halted later items. */
        val haltedOn: UnifiedTransferKey?
    ) {
        val items: List<ItemResult> get() = environments.flatMap { it.items }

        /** Only every item VERIFIED or already in state counts as complete success. */
        val fullyVerified: Boolean
            get() = environments.all { report -> report.items.all { it.evidence == CommandEvidence.VERIFIED ||
                it.evidence == CommandEvidence.ALREADY_SATISFIED } }
    }

    suspend fun run(
        targets: List<Target>,
        start: Boolean,
        sources: List<EnvironmentTransferSnapshot>,
        adapters: Map<EnvironmentId, Adapter>,
        /** Environments the caller could not lease (busy, awaiting readback, signed out), with why. */
        refusals: Map<EnvironmentId, String> = emptyMap(),
        /** Rechecked per item, including no-ops, after earlier commands may have suspended. */
        sourceIsFresh: (EnvironmentTransferSnapshot) -> Boolean = { true },
        /** Exact identity-specific refusal before a backend call. Never treated as an attempted failure. */
        preflightRefusals: Map<UnifiedTransferKey, String> = emptyMap()
    ): Report {
        require(targets.isNotEmpty() && targets.size <= MAX_ITEMS) { tr("common.select_1_to_transfers",
            "Select 1 to {maxITEMS} transfers",
            MAX_ITEMS) }
        val selected = targets.mapTo(HashSet(targets.size)) { it.key }
        require(selected.size == targets.size) { tr("common.batch_contains_duplicate_identities", "Batch contains duplicate identities") }
        val byEnvironment = sources.associateBy { it.environment }
        require(byEnvironment.size == sources.size) { tr("model.unified_batch_lifecycle.duplicate_client_snapshots_cannot_be_merged_by",
            "Duplicate client snapshots cannot be merged by guessing") }
        val observations by lazy(LazyThreadSafetyMode.NONE) { selectedRows(sources, selected) }
        // First selection fixes the environment order; later selections append to its report.
        val results = LinkedHashMap<EnvironmentId, MutableList<ItemResult>>()
        var halted: UnifiedTransferKey? = null

        for (target in targets) {
            val environment = target.key.environment
            val out = results.getOrPut(environment) { ArrayList() }
            if (halted != null) {
                out += ItemResult(target.key, CommandEvidence.NOT_ATTEMPTED, tr("model.unified_batch_lifecycle.batch_halted_earlier",
                    "Batch halted earlier"))
                continue
            }
            val refusal = refusals[environment] ?: preflightRefusals[target.key]
                ?: refusal(byEnvironment[environment], adapters[environment]) ?: when {
                    target.key !in observations -> tr("model.unified_batch_lifecycle.not_in_this_clients_current_list",
                        "Not in this client's current list")
                    observations.getValue(target.key).started != target.started ->
                        tr("model.unified_batch_lifecycle.selected_state_has_changed_review_the_current",
                            "Selected state has changed; review the current list before acting")
                    target.started == null -> tr("model.unified_batch_lifecycle.current_state_is_unknown_refresh_first",
                        "Current state is unknown; refresh first")
                    else -> null
                }
            if (refusal != null) {
                out += ItemResult(target.key, CommandEvidence.REFUSED, refusal)
                continue
            }
            if (!sourceIsFresh(byEnvironment.getValue(environment))) {
                out += ItemResult(target.key, CommandEvidence.REFUSED,
                    tr("common.transfer_list_is_out_of_date_refresh", "Transfer list is out of date; refresh first"))
                continue
            }
            if (target.started == start) {
                out += ItemResult(target.key, CommandEvidence.ALREADY_SATISFIED)
                continue
            }
            val reply = try {
                adapters.getValue(environment).setStarted(target.key, start)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            when (reply) {
                LifecycleReply.VERIFIED -> out += ItemResult(target.key, CommandEvidence.VERIFIED)
                LifecycleReply.ACKNOWLEDGED -> {
                    out += ItemResult(target.key, CommandEvidence.ACKNOWLEDGED,
                        tr("model.unified_batch_lifecycle.accepted_but_not_yet_confirmed_refresh_before",
                            "Accepted but not yet confirmed; refresh before issuing another change"))
                    // An accepted request without a fresh readback is an
                    // unresolved mutation: later targets must not be issued.
                    halted = target.key
                }
                LifecycleReply.REFUSED -> {
                    out += ItemResult(target.key, CommandEvidence.REFUSED,
                        tr("model.unified_batch_lifecycle.engine_refused_this_change_inspect_the_transfers",
                            "Engine refused this change; inspect the transfer's storage warning"))
                    halted = target.key
                }
                LifecycleReply.HELD -> out += ItemResult(target.key, CommandEvidence.REFUSED,
                    tr("model.unified_batch_lifecycle.open_it_in_details_it_needs_a",
                        "Open it in Details: it needs a queue choice, fresh details or an earlier request checked"))
                LifecycleReply.NOT_FOUND -> {
                    out += ItemResult(target.key, CommandEvidence.REFUSED, tr("model.unified_batch_lifecycle.no_longer_in_this_client",
                        "No longer in this client"))
                    // Actual adapter readback invalidated the reviewed list.
                    // Preflight refusals need not halt, but a failed attempted
                    // command must stop all later targets, even on other hosts.
                    halted = target.key
                }
                LifecycleReply.UNCERTAIN, null -> {
                    out += ItemResult(target.key, CommandEvidence.UNCERTAIN,
                        tr("model.unified_batch_lifecycle.may_have_applied_refresh_before_trying_again",
                            "May have applied; refresh before trying again"))
                    halted = target.key
                }
            }
        }
        return Report(start, results.map { (id, items) -> EnvironmentReport(id, items) }, halted)
    }

    internal fun selectedRows(
        sources: List<EnvironmentTransferSnapshot>, selected: Set<UnifiedTransferKey>
    ): Map<UnifiedTransferKey, UnifiedTransferObservation> {
        val environments = selected.mapTo(HashSet()) { it.environment }
        return buildMap {
            for (source in sources) {
                if (source.environment !in environments) continue
                for (row in source.transfers) {
                    if (row.key in selected) put(row.key, row)
                    if (size == selected.size) return@buildMap
                }
            }
        }
    }

    private fun refusal(source: EnvironmentTransferSnapshot?, adapter: Adapter?): String? = when {
        source == null -> tr("model.unified_batch_lifecycle.client_is_not_configured_or_not_loaded",
            "Client is not configured or not loaded")
        source.availability == EnvironmentAvailability.LOCKED -> tr("common.client_is_locked", "Client is locked")
        source.availability == EnvironmentAvailability.OFFLINE -> tr("common.client_is_offline", "Client is offline")
        source.availability == EnvironmentAvailability.STALE -> tr("common.transfer_list_is_out_of_date_refresh",
            "Transfer list is out of date; refresh first")
        !source.inventoryComplete -> tr("model.unified_batch_lifecycle.transfer_list_is_incomplete_refresh_the_full",
            "Transfer list is incomplete; refresh the full inventory first")
        source.observedAtEpochMillis == null -> tr("model.unified_batch_lifecycle.transfer_list_has_no_verified_observation_refresh",
            "Transfer list has no verified observation; refresh first")
        adapter == null -> tr("model.unified_batch_lifecycle.this_client_does_not_support_start_stop",
            "This client does not support Start/Stop here")
        else -> null
    }
}

/** Maps the local device engine's readback outcome without upgrading it. */
fun LocalCommandOutcome.toLifecycleReply(): LifecycleReply = when (this) {
    LocalCommandOutcome.VERIFIED -> LifecycleReply.VERIFIED
    LocalCommandOutcome.REFUSED -> LifecycleReply.REFUSED
    LocalCommandOutcome.UNCERTAIN -> LifecycleReply.UNCERTAIN
    LocalCommandOutcome.NOT_FOUND -> LifecycleReply.NOT_FOUND
}

/** A "verified" readback of the opposite state is not success; treat it as uncertain. */
fun LifecycleOutcome.toLifecycleReply(requestedStart: Boolean): LifecycleReply =
    when (this) {
        is LifecycleOutcome.Verified ->
            if (started == requestedStart) LifecycleReply.VERIFIED else LifecycleReply.UNCERTAIN
        is LifecycleOutcome.Pending -> LifecycleReply.ACKNOWLEDGED
        is LifecycleOutcome.Uncertain -> LifecycleReply.UNCERTAIN
    }

/** Plain per-environment wording for a finished batch; never "all done" unless every item is verified. */
fun UnifiedBatchLifecycle.Report.describe(label: (EnvironmentId) -> String): List<String> {
    val verb = if (start) tr("common.started_2", "started") else tr("common.stopped_3", "stopped")
    val lines = environments.map { env ->
        val parts = buildList {
            env.count(CommandEvidence.VERIFIED).takeIf { it > 0 }?.let { add(tr("model.unified_batch_lifecycle.confirmed",
                "{value} confirmed {verb}",
                it, verb)) }
            env.count(CommandEvidence.ALREADY_SATISFIED).takeIf { it > 0 }?.let { add(tr("model.unified_batch_lifecycle.already",
                "{value} already {verb}",
                it, verb)) }
            env.count(CommandEvidence.ACKNOWLEDGED).takeIf { it > 0 }?.let { add(tr("model.unified_batch_lifecycle.accepted_not_yet_confirmed",
                "{value} accepted, not yet confirmed",
                it)) }
            env.count(CommandEvidence.UNCERTAIN).takeIf { it > 0 }?.let { add(tr("model.unified_batch_lifecycle.uncertain",
                "{value} uncertain",
                it)) }
            env.count(CommandEvidence.REFUSED).takeIf { it > 0 }?.let { n ->
                val why = env.items.firstOrNull { it.evidence == CommandEvidence.REFUSED }?.reason
                add(tr("model.unified_batch_lifecycle.not_attempted", "{n} not attempted{why}", n, (why?.let { " ($it)" } ?: "")))
            }
            env.count(CommandEvidence.NOT_ATTEMPTED).takeIf { it > 0 }?.let { add(tr("model.unified_batch_lifecycle.skipped_after_the_halt",
                "{value} skipped after the halt",
                it)) }
        }
        label(env.environment) + ": " + parts.joinToString(", ") + "."
    }
    val haltedEvidence = items.firstOrNull { it.key == haltedOn }?.evidence
    return when {
        haltedOn == null -> lines
        haltedEvidence == CommandEvidence.REFUSED ->
            lines + (tr("model.unified_batch_lifecycle.stopped_early_one_requested_change_was_explicitly",
                "Stopped early: one requested change was explicitly refused or the transfer disappeared. Review the owning client; " +
                "nothing was retried."))
        haltedEvidence == CommandEvidence.ACKNOWLEDGED ->
            lines + (tr("model.unified_batch_lifecycle.stopped_early_one_request_was_accepted_but",
                "Stopped early: one request was accepted but its resulting state has not been verified. Refresh each list before " +
                "continuing; nothing was retried."))
        else -> lines + (tr("model.unified_batch_lifecycle.stopped_early_one_result_was_uncertain_refresh",
            "Stopped early: one result was uncertain. Refresh each list before trying again; nothing was retried."))
    }
}
