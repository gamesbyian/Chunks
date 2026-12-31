package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientHashes
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.NativeQueue
import io.github.gamesbyian.chunks.rpc.RemoteAdmission
import io.github.gamesbyian.chunks.rpc.RemoteAdmission.Mode
import io.github.gamesbyian.chunks.rpc.ReviewedAdmissionClient
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Details already owns the target ticket and connection fence. Each selected action gets its own ticket. */
internal class RemoteCapacityDialog(
    private val client: ReviewedAdmissionClient,
    private val profile: String,
    private val generation: String,
    private val receipts: ProtocolOperationReceiptOwner
) {
    /** [deletes] are the [removals] whose downloaded files go too. */
    class Choice(val mode: Mode, val holds: Set<String>, val removals: Set<String>, val deletes: Set<String> = emptySet())
    private class Request(val plan: RemoteAdmission, val deletable: Set<String>)
    private val consent = CapacityReviewHost<Request, Choice>()
    var confirmed: String? = null
        private set
    private var evidence by mutableStateOf<List<String>>(emptyList())

    private fun key(hash: String) = ProtocolOperationReceiptOwner.Key(profile, hash)

    /**
     * [receiptHash] is the target's own receipt key and [plain] its Start while a place is free. [ready] proves again,
     * without a write, that this exact target may start.
     */
    suspend fun start(hash: String, operations: ClientOperations, receiptHash: String = hash,
        ready: suspend () -> Boolean = { true },
        onReviewed: () -> Unit = {},
        plain: (suspend () -> ClientOperationOutcome)? = null): ClientOperationOutcome {
        confirmed = null
        evidence = emptyList()
        fun refuse(reason: String) = ClientOperationOutcome.Refused(receiptHash, reason)
        val unready = tr("remote_capacity_dialog.could_not_verify_this_transfers_files_check",
            "Could not verify this transfer's files. Check them in the client before starting")
        val lease = consent.lease ?: return refuse(tr("remote_capacity_dialog.open_this_transfer_again", "Open this transfer again"))
        if (operations.client !== client) return refuse(tr("remote_capacity_dialog.reconnect_to_this_account", "Reconnect to this account"))
        val plan = try { client.reviewAdmission(hash) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: io.github.gamesbyian.chunks.rpc.UnqualifiedAdmissionVersion) {
                return refuse(tr("remote_capacity_dialog.full_queue_start_has_not_been_verified",
                    "Full-queue Start has not been verified for this Transmission version. No changes sent"))
            }
            catch (_: Exception) {
                return refuse(if (client is io.github.gamesbyian.chunks.rpc.DelugeClient)
                    tr("remote_capacity_dialog.check_that_this_webui_has_one_daemon",
                        "Check that this WebUI has one daemon and up to 16 automatic v1 transfers without ratio stops or completion " +
                        "moves. Refresh before starting.")
                else tr("remote_capacity_dialog.could_not_confirm_this_queue_check_for",
                    "Could not confirm this queue. Check for transfers that are being checked, moved or have errors, and refresh"))
            }
        RemoteWriteOwnerFence.check()
        if (consent.lease !== lease) return refuse(tr("remote_capacity_dialog.open_this_transfer_again", "Open this transfer again"))
        if (plan == null) return if (plain != null) plain() else operations.setStarted(hash, true)
        if (!ready()) return refuse(unready)
        // Deletion uses the same exact-folder and shared-file proof as Details. v2 and hybrid jobs keep their own review there.
        val deletable = if (plan.stopOnly || ClientCapability.REMOVE_WITH_DATA !in operations.session().capabilities) emptySet()
            else plan.active.filter { it.key.registration == null && ClientHashes.usableDirectory(it.directory) }.mapTo(mutableSetOf()) { it.hash }
        RemoteWriteOwnerFence.check()
        val choice = consent.review(Request(plan, deletable), lease)
            ?: return refuse(tr("remote_capacity_dialog.review_cancelled_no_changes_sent", "Review cancelled. No changes sent"))
        val holds = choice.holds.toSet()
        val removals = choice.removals.toSet()
        val deletes = choice.deletes.toSet()
        if (consent.lease !== lease || !plan.permits(choice.mode, holds, removals) ||
            !removals.containsAll(deletes) || !deletable.containsAll(deletes) || plan.active.any { it.hash in holds && receipts.blocksWrite(key(it.receiptHash)) })
            return refuse(tr("remote_capacity_dialog.check_pending_commands_and_review_the_queue",
                "Check pending commands and review the queue again"))
        RemoteWriteOwnerFence.check()
        onReviewed()
        val selected = plan.active.filter { it.hash in holds }
        val done = linkedSetOf<String>()
        fun action(row: RemoteAdmission.Job) = when (row.hash) {
            in deletes -> tr("remote_capacity_dialog.remove_job_and_delete_files", "Remove job and delete files")
            in removals -> tr("common.remove_job", "Remove job")
            else -> tr("common.stop", "Stop")
        }
        val lines = selected.map { tr("remote_capacity_dialog.not_attempted", "{name} · {action} not attempted", it.name, action(it)) }.toMutableList()
        evidence = lines.toList()
        for ((index, row) in selected.withIndex()) {
            RemoteWriteOwnerFence.check()
            val full = row.key.registration != null
            val kind = if (row.hash in deletes) ProtocolOperationKind.REMOVE_DATA else if (row.hash in removals) { if (full) ProtocolOperationKind.FULL_REMOVE_JOB else ProtocolOperationKind.REMOVE }
                else if (full) ProtocolOperationKind.QBITTORRENT_STOP else ProtocolOperationKind.STOP
            val ticket = receipts.begin(key(row.receiptHash), generation, kind)
                ?: return refuse(tr("remote_capacity_dialog.start_withheld_check_prior_requests", "Start withheld. Check prior requests"))
            try {
                val outcome = withContext(ClientOperationWriteBoundary {
                    if (consent.lease !== lease || !receipts.possibleWrite(ticket)) throw ClientRefusedException(tr("remote_capacity_dialog.action_unavailable",
                        "Action unavailable"))
                    lines[index] = tr("remote_capacity_dialog.unconfirmed", "{rowName} · {action} unconfirmed", row.name, action(row))
                }) {
                    // The next step compares the complete queue, so a job that is still there stops the sequence.
                    if (row.hash in deletes) operations.removeReviewedPayload(row.hash, row.directory)
                    else client.applyAdmissionStep(plan, choice.mode, holds, done, removals)
                }
                val cleared = receipts.completeAdmissionStep(ticket, if (outcome.hash == row.hash) outcome.under(row.receiptHash) else outcome)
                if (receipts.receipt(ticket.key)?.clearancePending == true) {
                    lines[index] = "${row.name} · ${action(row)} · $RECEIPT_SAVE_FAILURE"
                    return refuse(tr("common.start_withheld", "Start withheld. {receiptSAVEFAILURE}", RECEIPT_SAVE_FAILURE))
                }
                if (!cleared || outcome.hash != row.hash) {
                    if (outcome is ClientOperationOutcome.Refused) lines[index] = tr("remote_capacity_dialog.refused",
                        "{rowName} · {action} refused",
                        row.name, action(row))
                    return refuse(tr("remote_capacity_dialog.start_withheld_check_the_selected_jobs_before",
                        "Start withheld. Check the selected jobs before continuing"))
                }
                lines[index] = tr("remote_capacity_dialog.job_removed_file_deletion_is_not_independently",
                    "{rowName} · {action} {hash, select, yes {· Job removed. File deletion is not independently verified} other " +
                    "{confirmed}}",
                    row.name, action(row), row.hash in deletes)
                done += row.hash
            } finally {
                receipts.cancel(ticket)
                evidence = lines.toList()
            }
        }
        RemoteWriteOwnerFence.check()
        if (consent.lease !== lease || done != holds) return refuse(tr("remote_capacity_dialog.refresh_before_starting",
            "Refresh before starting"))
        if (!ready()) return refuse(unready)
        RemoteWriteOwnerFence.check()
        if (consent.lease !== lease) return refuse(tr("remote_capacity_dialog.refresh_before_starting", "Refresh before starting"))
        val result = client.applyAdmissionStep(plan, choice.mode, holds, done, removals).under(receiptHash)
        val backend = when {
            plan.transmission -> tr("common.transmission", "Transmission")
            plan.deluge -> tr("common.deluge", "Deluge")
            else -> tr("remote_capacity_dialog.qbittorrent", "qBittorrent")
        }
        val category = if (plan.target.seed) tr("remote_capacity_dialog.seed", "Seed") else tr("common.download", "Download")
        if (result is ClientOperationOutcome.Verified) confirmed = when (choice.mode) {
            Mode.WAIT -> tr("remote_capacity_dialog.queued_next_on_waiting_for_a_slot",
                "Queued next on {backend}. Waiting for a {category} slot.",
                backend, category.lowercase())
            Mode.FORCE -> if (plan.transmission) tr("remote_capacity_dialog.transmission_confirmed_an_active_above_the_normal",
                "Transmission confirmed an active {category} above the normal limit.",
                category.lowercase())
                else tr("remote_capacity_dialog.forced_confirmed_on_stop_to_end_the",
                    "Forced {category} confirmed on {backend}. Stop to end the override.",
                    category.lowercase(), backend)
            Mode.MAKE_ROOM -> if (removals.isEmpty()) tr("remote_capacity_dialog.admitted_on_after_confirmed_stops",
                "{category} admitted on {backend} after {doneCount} confirmed stops.",
                category, backend, done.size)
                else tr("remote_capacity_dialog.admitted_on_stopped_removed",
                    "{category} admitted on {backend}. Stopped · {doneCount}. Removed · {removalsCount}. {detail}",
                    category, backend, done.size - removals.size, removals.size, if (deletes.isEmpty()) tr("remote_capacity_dialog.no_data_deletion_requested", "No data deletion requested.") else tr("remote_capacity_dialog.file_deletion_requested",
                        "File deletion requested · {deletesCount}.",
                        deletes.size))
        }
        return result
    }

    @Composable
    fun Host(label: String, visible: Boolean) {
        if (visible) evidence.forEach { Text(it) }
        consent.Host(visible) { request, finish ->
            RemoteCapacityPrompt(request.plan, label, request.deletable,
                { RemoteDeleteSpace(it, label, client as TorrentClient) }, finish)
        }
    }
}

@Composable
internal fun RemoteCapacityPrompt(plan: RemoteAdmission, label: String,
    deletable: Set<String> = emptySet(), deleteSpace: @Composable (String) -> Unit = {},
    finish: (RemoteCapacityDialog.Choice?) -> Unit) {
    var selected by remember(plan) { mutableStateOf(emptySet<String>()) }
    var excluded by remember(plan) { mutableStateOf(emptySet<String>()) }
    var removals by remember(plan) { mutableStateOf(emptySet<String>()) }
    var deletes by remember(plan) { mutableStateOf(emptySet<String>()) }
    var mode by remember(plan) { mutableStateOf<Mode?>(null) }
    val touch = Modifier.heightIn(min = 48.dp)
    val list = androidx.compose.runtime.key(mode) { rememberLazyListState() }
    val confirmSensitive = rememberSensitiveActionGate()
    val chosen = mode
    var filter by remember(plan) { mutableStateOf("") }
    val matches = remember(plan, filter) {
        plan.active.filter { matchesCapacitySearch(filter, it.name, it.hash) }.mapTo(mutableSetOf()) { it.hash }
    }
    val available = matches - excluded
    val suggestion = remember(plan, selected, excluded, matches) {
        plan.suggestStop(selected, excluded + plan.active.map { it.hash }.filterNot { it in matches || it in selected })
    }
    val predicted = plan.active.size - selected.size + if (chosen == Mode.WAIT) 0 else 1
    val afterSeeds = plan.active.count { it.seed && it.hash !in selected } +
        if (plan.target.seed && chosen != Mode.WAIT) 1 else 0
    fun cap(title: String, value: NativeQueue.Limit, before: Int, after: Int, checking: Boolean = false): String =
        "$title · $before → $after · " + (if (value.limited) tr("remote_capacity_dialog.limit", "limit {slots}", value.slots) else tr("common.unlimited_2", "unlimited")) +
            (if (value.limited && before >= value.slots && !checking) " · full" else "")
    Dialog(onDismissRequest = { finish(null) }) {
        Surface(shape = MaterialTheme.shapes.large) {
            LazyColumn(state = list, modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { SelectTextAction() }
                item {
                    Text(tr("remote_capacity_dialog.queue_full", "Queue full · {label}", label), Modifier.semantics { heading() })
                    Text(tr("remote_capacity_dialog.start", "Start · {targetName} · {shownHash}", plan.target.name, plan.target.shownHash))
                    if (plan.target.seed) Text(tr("remote_capacity_dialog.starting_as_a_seed_a_download_slot",
                        "Starting as a seed. A download slot cannot satisfy a seed limit."))
                    Text(tr("remote_capacity_dialog.observed_predicted_if_admitted",
                        "Observed → predicted if admitted. {detail}",
                        if (plan.stalledMinutes != null) tr("remote_capacity_dialog.stalled_transfers_may_stop_counting_after_minutes",
                        "Stalled transfers may stop counting after {stalledMinutes} minutes.",
                        plan.stalledMinutes) else if (plan.countsSlow) tr("remote_capacity_dialog.slow_transfers_count",
                        "Slow transfers count.") else tr("remote_capacity_dialog.slow_job_exemptions_may_apply",
                        "Slow-job exemptions may apply.")))
                    Text(cap(tr("common.downloads", "Downloads"), plan.limits.downloads, plan.downloads, predicted - afterSeeds))
                    plan.limits.total?.let { Text(cap(tr("common.overall", "Overall"), it, plan.active.size, predicted)) }
                        ?: Text(tr("remote_capacity_dialog.no_overall_or_checking_limit_reported", "No overall or checking limit reported."))
                    Text(cap(tr("common.seeds", "Seeds"), plan.limits.seeds, plan.seeds, afterSeeds))
                    plan.limits.checking?.let { Text(cap(tr("common.checking_2", "Checking"), it, 0, 0, checking = true)) }
                    Text(tr("remote_capacity_dialog.selected_of_active",
                        "{selectedCount} selected of {activeCount} active",
                        selected.size, plan.active.size), Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                    })
                    if (plan.stopOnly) Text(tr("remote_capacity_dialog.stop_can_free_a_slot_registration_removal",
                        "Stop can free a slot. Registration removal is unavailable on this version."))
                    if (!plan.ready) Text(tr("remote_capacity_dialog.changes_unavailable_check_slow_job_exemptions_forced",
                        "Changes unavailable. Check slow-job exemptions, forced jobs, waiting jobs and limits."))
                    else if (chosen == null) {
                        Text(tr("remote_capacity_dialog.pause_and_stop_both_hold_until_resumed",
                            "Pause and Stop both hold until resumed. These jobs are already managed.{detail}",
                            if (plan.stopOnly) "" else tr("remote_capacity_dialog.remove_unregisters_a_job_deleting_data_needs",
                                " Remove unregisters a job{isEmpty, select, yes {. Deleting data needs a separate Details review.} " +
                                "other {, and can also delete its files.}}",
                                deletable.isEmpty())))
                        Text(tr("remote_capacity_dialog.exclude_a_transfer_to_keep_it_out",
                            "Exclude a transfer to keep it out of this review’s actions. The client’s queue rules still apply."))
                        if (plan.active.size > 1) {
                            ClearableTransferSearchField(filter, { filter = it.take(200) }, tr("common.find_active_transfers_by_name_or_hash",
                                "Find active transfers by name or hash"))
                            if (filter.isNotBlank()) Text(tr("remote_capacity_dialog.matches_selected_transfers_stay_visible",
                                "{matchesCount} matches. Selected transfers stay visible.",
                                matches.size))
                        }
                        if (suggestion != null) {
                            OutlinedButton(onClick = { selected = selected + suggestion.hash }, modifier = touch) {
                                Text(tr("remote_capacity_dialog.select_suggested_stop",
                                    "Select suggested Stop · {suggestionName} · {shownHash}",
                                    suggestion.name, suggestion.shownHash))
                            }
                        } else if (!plan.permits(Mode.MAKE_ROOM, selected)) {
                            Text(tr("remote_capacity_dialog.no_matching_stop_can_free_this_slot",
                                "No matching Stop can free this slot. Check the filter and exclusions."))
                        }
                        ResponsiveActionGroup(maxColumns = 2) { place ->
                            OutlinedButton(onClick = {
                                selected = selected + available
                                removals = removals - available
                                deletes = deletes - available
                            }, enabled = available.isNotEmpty(), modifier = place) {
                                Text(when {
                                    filter.isNotBlank() -> tr("remote_capacity_dialog.set_eligible_matches_to_stop",
                                        "Set eligible matches to Stop")
                                    excluded.isEmpty() -> tr("remote_capacity_dialog.select_all_for_stop", "Select all for Stop")
                                    else -> tr("remote_capacity_dialog.select_all_except_excluded_for_stop",
                                        "Select all except excluded for Stop")
                                })
                            }
                            OutlinedButton(onClick = { selected = emptySet(); removals = emptySet(); deletes = emptySet() }, modifier = place) { Text(tr("common.clear_selection",
                                "Clear selection")) }
                        }
                    }
                }
                val visible = if (chosen != null) plan.active else plan.active.filter { it.hash in matches || it.hash in selected }
                items(visible, key = { it.hash }) { row ->
                    val checked = row.hash in selected
                    Column {
                        Text(row.name, Modifier.semantics { heading() })
                        Text("$label · ${row.shownHash}")
                        Text((if (plan.transmission) tr("remote_capacity_dialog.seeds_position",
                            "{seed, select, yes {Seeds} other {Downloads}} · Position {priority}",
                            row.seed, row.key.priority) else if (row.seed) tr("remote_capacity_dialog.seeds_overall",
                            "Seeds · Overall") else tr("remote_capacity_dialog.downloads_overall_position",
                            "Downloads · Overall · Position {priority}",
                            row.key.priority)) +
                            if (row.state == RemoteAdmission.State.FORCED) tr("remote_capacity_dialog.forced", " · Forced") else "")
                        Text(row.details)
                        val isExcluded = row.hash in excluded
                        if (chosen == null && plan.ready) {
                            val change = if (isExcluded) tr("remote_capacity_dialog.allow_selection", "Allow selection") else tr("remote_capacity_dialog.exclude_from_actions",
                                "Exclude from actions")
                            OutlinedButton(onClick = {
                                selected = selected - row.hash
                                removals = removals - row.hash
                                deletes = deletes - row.hash
                                excluded = if (isExcluded) excluded - row.hash else excluded + row.hash
                            }, modifier = touch.semantics {
                                contentDescription = "$change · ${row.name} · ${row.hash} · $label"
                            }) { Text(change) }
                        }
                        if (isExcluded) Text(tr("remote_capacity_dialog.excluded_from_this_review", "Excluded from this review"))
                        else if (chosen == null && plan.ready) {
                            Column(touch.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = {
                                removals = removals - row.hash
                                deletes = deletes - row.hash
                                selected = if (it) selected + row.hash else selected - row.hash
                            }).semantics { contentDescription = tr("remote_capacity_dialog.select",
                                "Select · {rowName} · {hash} · {label}",
                                row.name, row.hash, label) }) {
                                Checkbox("RemoteCapacityDialog.1", checked, onCheckedChange = null)
                                Text(when (row.hash) {
                                    in deletes -> tr("common.remove_and_delete_files", "Remove and delete files")
                                    in removals -> tr("common.remove_keep_files", "Remove, keep files")
                                    else -> tr("common.pause_stop", "Pause / Stop")
                                })
                            }
                            if (checked && !plan.stopOnly) {
                                val remove = row.hash in removals
                                val change = if (remove) tr("remote_capacity_dialog.switch_to_stop", "Switch to Stop") else tr("remote_capacity_dialog.switch_to_remove_keep_files",
                                    "Switch to Remove, keep files")
                                OutlinedButton(onClick = {
                                    removals = if (remove) removals - row.hash else removals + row.hash
                                    deletes = deletes - row.hash
                                }, modifier = touch.semantics {
                                    contentDescription = "$change · ${row.name} · ${row.hash} · $label"
                                }) { Text(change) }
                                if (remove && row.hash in deletable) {
                                    val files = if (row.hash in deletes) tr("remote_capacity_dialog.keep_files_instead",
                                        "Keep files instead") else tr("remote_capacity_dialog.also_delete_its_files",
                                        "Also delete its files")
                                    OutlinedButton(onClick = {
                                        deletes = if (row.hash in deletes) deletes - row.hash else deletes + row.hash
                                    }, modifier = touch.semantics {
                                        contentDescription = "$files · ${row.name} · ${row.hash} · $label"
                                    }) { Text(files) }
                                }
                            }
                        } else Text(when {
                            row.hash in deletes -> tr("remote_capacity_dialog.remove_registration_and_delete_files",
                                "Remove registration and delete files")
                            row.hash in removals -> tr("remote_capacity_dialog.remove_registration_keep_files",
                                "Remove registration, keep files")
                            checked -> tr("remote_capacity_dialog.stop_until_resumed", "Stop until resumed")
                            else -> tr("remote_capacity_dialog.no_action", "No action")
                        })
                        if (chosen != null && row.hash in deletes) {
                            Text(tr("remote_capacity_dialog.folder_on", "Folder on {label}: {directory}", label, row.directory), style = MaterialTheme.typography.bodySmall)
                            deleteSpace(row.hash)
                        }
                    }
                }
                item {
                    if (plan.ready && chosen == null) {
                        if (selected.isEmpty()) {
                            if (!plan.canWait) Text(when {
                                !plan.deluge && !plan.transmission && plan.target.seed ->
                                    tr("remote_capacity_dialog.queue_next_unavailable_qbittorrent_reports_no_queue",
                                        "Queue next unavailable. qBittorrent reports no queue position for seeds.")
                                !plan.deluge && !plan.transmission && plan.seeds > 0 &&
                                    (!plan.limits.downloads.limited || plan.downloads.toLong() < plan.limits.downloads.slots) ->
                                    tr("remote_capacity_dialog.queue_next_unavailable_a_normal_start_could",
                                        "Queue next unavailable. A normal Start could take an active seed’s slot.")
                                else -> tr("remote_capacity_dialog.queue_next_unavailable_starting_in_this_position",
                                    "Queue next unavailable. Starting in this position could displace another transfer.")
                            })
                            ResponsiveActionGroup(maxColumns = 2) { place ->
                                OutlinedButton(onClick = { mode = Mode.WAIT }, enabled = plan.canWait, modifier = place) { Text(tr("common.queue_next",
                                    "Queue next")) }
                                OutlinedButton(onClick = { mode = Mode.FORCE }, enabled = plan.canForce, modifier = place) { Text(tr("common.review_start_anyway",
                                    "Review Start anyway")) }
                            }
                            if (plan.deluge) Text(tr("remote_capacity_dialog.deluge_has_no_verified_forced_start_choose",
                                "Deluge has no verified forced Start. Choose active transfers to free capacity."))
                            else if (!plan.canForce) Text(tr("remote_capacity_dialog.forced_start_is_unavailable_for_this_combination",
                                "Forced Start is unavailable for this combination of limits."))
                        } else {
                            val sufficient = plan.permits(Mode.MAKE_ROOM, selected, removals)
                            if (!sufficient) Text(if (plan.target.seed) tr("remote_capacity_dialog.choose_at_least_one_active_seed",
                                "Choose at least one active seed.")
                                else tr("remote_capacity_dialog.choose_at_least_one_active_download",
                                    "Choose at least one active download."),
                                Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            Button(onClick = { mode = Mode.MAKE_ROOM }, enabled = sufficient, modifier = touch) {
                                Text(tr("common.review_make_room_and_start", "Review Make room and start"))
                            }
                        }
                    } else if (chosen != null) {
                        Text(when (chosen) {
                            Mode.WAIT -> tr("remote_capacity_dialog.request_the_next_seed_slot_later_changes",
                                "Request the next {seed, select, yes {seed} other {download}} slot. Later changes to queue order can " +
                                "affect admission.",
                                plan.target.seed)
                            Mode.FORCE -> if (plan.transmission)
                                tr("remote_capacity_dialog.request_start_now_above_the_seed_limit",
                                    "Request Start Now above the {seed, select, yes {seed} other {download}} limit. This can increase " +
                                    "network and disk usage. Transmission reports activity without a persistent forced flag.",
                                    plan.target.seed)
                            else if (plan.target.seed) tr("remote_capacity_dialog.force_this_seed_beyond_normal_limits_until",
                                "Force this seed beyond normal limits until stopped. It can upload immediately and use additional " +
                                "bandwidth.")
                            else tr("remote_capacity_dialog.force_this_job_beyond_the_normal_limits",
                                "Force this job beyond the normal limits until stopped. This can increase network and disk usage.")
                            Mode.MAKE_ROOM -> if (removals.isEmpty())
                                tr("remote_capacity_dialog.stop_every_selected_transfer_before_starting_a",
                                    "Stop every selected transfer before starting. A later refusal leaves confirmed stops in place.")
                            else tr("remote_capacity_dialog.remove_registrations_and_stop_transfers_before_starting",
                                "Remove {removalsCount} registrations and stop {selectedCount} transfers before starting. Removal " +
                                "loses the client entry and its history. {detail}Chunks cannot verify the remote disk. Earlier " +
                                "changes remain in place if a later step fails.",
                                removals.size, selected.size - removals.size, (if (deletes.isEmpty()) tr("remote_capacity_dialog.files_are_kept_by_request",
                                    "Files are kept by request. ") else tr("remote_capacity_dialog.the_client_is_asked_to_delete_the",
                                    "The client is asked to delete the files of {deletesCount}, after a check that no other transfer " +
                                    "uses them. This cannot be undone. ",
                                    deletes.size)))
                        })
                        Button(onClick = {
                            if (selected.none { it in excluded } && plan.permits(chosen, selected, removals)) {
                                val run = { finish(RemoteCapacityDialog.Choice(chosen, selected, removals, deletes)) }
                                if (deletes.isNotEmpty()) confirmSensitive(tr("remote_capacity_dialog.delete_the_files_of_transfers",
                                    "Delete the files of {deletesCount} transfers",
                                    deletes.size), run)
                                else if (removals.size > 1) confirmSensitive(tr("remote_capacity_dialog.remove_transfers",
                                    "Remove {removalsCount} transfers",
                                    removals.size), run) else run()
                            }
                        }, modifier = touch) {
                            Text(when (chosen) {
                                Mode.WAIT -> tr("remote_capacity_dialog.confirm_queue_next", "Confirm Queue next")
                                Mode.FORCE -> tr("common.start_anyway", "Start anyway")
                                Mode.MAKE_ROOM -> if (removals.isEmpty()) tr("remote_capacity_dialog.apply_stops_and_start",
                                    "Apply stops and start")
                                    else if (deletes.isEmpty()) tr("remote_capacity_dialog.remove_keep_files_and_apply_choices",
                                        "Remove, keep files and apply choices") else tr("remote_capacity_dialog.remove_delete_chosen_files_and_start",
                                        "Remove, delete chosen files and start")
                            })
                        }
                        OutlinedButton(onClick = { mode = null }, modifier = touch) { Text(tr("common.edit_choices", "Edit choices")) }
                    }
                    OutlinedButton(onClick = { finish(null) }, modifier = touch) { Text(tr("common.cancel_without_changes",
                        "Cancel without changes")) }
                }
            }
        }
    }
}

internal fun matchesCapacitySearch(filter: String, name: String, hash: String): Boolean {
    val term = filter.trim()
    return term.isEmpty() || name.contains(term, ignoreCase = true) || hash.contains(term, ignoreCase = true)
}
