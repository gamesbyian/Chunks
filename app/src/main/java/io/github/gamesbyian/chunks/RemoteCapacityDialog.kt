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
        plain: (suspend () -> ClientOperationOutcome)? = null): ClientOperationOutcome {
        fun stage(value: String) {
            if (client is io.github.gamesbyian.chunks.rpc.QBittorrentClient)
                android.util.Log.i("ChunksQueueWitness", "CHUNKS_SAFE_DIAG qbit-step stage=$value")
        }
        confirmed = null
        evidence = emptyList()
        fun refuse(reason: String) = ClientOperationOutcome.Refused(receiptHash, reason)
        val unready = "Could not verify this transfer's files. Check them in the client before starting"
        val lease = consent.lease ?: return refuse("Open this transfer again")
        if (operations.client !== client) return refuse("Reconnect to this account")
        val plan = try { client.reviewAdmission(hash) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: io.github.gamesbyian.chunks.rpc.UnqualifiedAdmissionVersion) {
                return refuse("Full-queue Start has not been verified for this Transmission version. No changes sent")
            }
            catch (_: Exception) {
                return refuse(if (client is io.github.gamesbyian.chunks.rpc.DelugeClient)
                    "Check that this WebUI has one daemon and up to 16 automatic v1 transfers without ratio stops or completion moves. Refresh before starting."
                else "Could not confirm this queue. Check for transfers that are being checked, moved or have errors, and refresh")
            }
        RemoteWriteOwnerFence.check()
        if (consent.lease !== lease) return refuse("Open this transfer again")
        if (plan == null) return if (plain != null) plain() else operations.setStarted(hash, true)
        if (!ready()) return refuse(unready)
        // Deletion uses the same exact-folder and shared-file proof as Details. v2 and hybrid jobs keep their own review there.
        val deletable = if (plan.stopOnly || ClientCapability.REMOVE_WITH_DATA !in operations.session().capabilities) emptySet()
            else plan.active.filter { it.key.registration == null && ClientHashes.usableDirectory(it.directory) }.mapTo(mutableSetOf()) { it.hash }
        RemoteWriteOwnerFence.check()
        stage("before-approval")
        val choice = consent.review(Request(plan, deletable), lease)
            ?: return refuse("Review cancelled. No changes sent")
        val holds = choice.holds.toSet()
        val removals = choice.removals.toSet()
        val deletes = choice.deletes.toSet()
        if (consent.lease !== lease || !plan.permits(choice.mode, holds, removals) ||
            !removals.containsAll(deletes) || !deletable.containsAll(deletes) || plan.active.any { it.hash in holds && receipts.blocksWrite(key(it.receiptHash)) })
            return refuse("Check pending commands and review the queue again")
        stage("after-approval")
        val selected = plan.active.filter { it.hash in holds }
        val done = linkedSetOf<String>()
        fun action(row: RemoteAdmission.Job) = when (row.hash) {
            in deletes -> "Remove job and delete files"
            in removals -> "Remove job"
            else -> "Stop"
        }
        val lines = selected.map { "${it.name} · ${action(it)} not attempted" }.toMutableList()
        evidence = lines.toList()
        for ((index, row) in selected.withIndex()) {
            stage("before-stop-$index")
            RemoteWriteOwnerFence.check()
            val full = row.key.registration != null
            val kind = if (row.hash in deletes) ProtocolOperationKind.REMOVE_DATA else if (row.hash in removals) { if (full) ProtocolOperationKind.FULL_REMOVE_JOB else ProtocolOperationKind.REMOVE }
                else if (full) ProtocolOperationKind.QBITTORRENT_STOP else ProtocolOperationKind.STOP
            val ticket = receipts.begin(key(row.receiptHash), generation, kind)
                ?: return refuse("Start withheld. Check prior requests")
            try {
                val outcome = withContext(ClientOperationWriteBoundary {
                    if (consent.lease !== lease || !receipts.possibleWrite(ticket)) throw ClientRefusedException("Action unavailable")
                    stage("stop-dispatch-$index")
                    lines[index] = "${row.name} · ${action(row)} unconfirmed"
                }) {
                    // The next step compares the complete queue, so a job that is still there stops the sequence.
                    if (row.hash in deletes) operations.removeReviewedPayload(row.hash, row.directory)
                    else client.applyAdmissionStep(plan, choice.mode, holds, done, removals)
                }
                val result = when (outcome) {
                    is ClientOperationOutcome.Refused -> when (outcome.reason) {
                        "Queue or account changed. Review again" -> "changed"
                        "Could not confirm the complete reviewed queue" -> "unreadable"
                        "Review all selected jobs again" -> "selection"
                        else -> "refused"
                    }
                    is ClientOperationOutcome.Verified -> "verified"
                    is ClientOperationOutcome.Pending -> "pending"
                    is ClientOperationOutcome.Uncertain -> "uncertain"
                }
                stage("stop-outcome-$index-$result")
                val cleared = receipts.completeAdmissionStep(ticket, if (outcome.hash == row.hash) outcome.under(row.receiptHash) else outcome)
                if (receipts.receipt(ticket.key)?.clearancePending == true) {
                    lines[index] = "${row.name} · ${action(row)} · $RECEIPT_SAVE_FAILURE"
                    return refuse("Start withheld. $RECEIPT_SAVE_FAILURE")
                }
                if (!cleared || outcome.hash != row.hash) {
                    if (outcome is ClientOperationOutcome.Refused) lines[index] = "${row.name} · ${action(row)} refused"
                    return refuse("Start withheld. Check the selected jobs before continuing")
                }
                lines[index] = "${row.name} · ${action(row)} " +
                    if (row.hash in deletes) "· Job removed. File deletion is not independently verified" else "confirmed"
                done += row.hash
                stage("after-stop-commit-$index")
            } finally {
                receipts.cancel(ticket)
                evidence = lines.toList()
            }
        }
        stage("before-target-owner-check")
        RemoteWriteOwnerFence.check()
        stage("after-target-owner-check")
        if (consent.lease !== lease || done != holds) {
            stage(if (consent.lease !== lease) "target-review-lease-changed" else "target-stops-incomplete")
            return refuse("Refresh before starting")
        }
        if (!ready()) {
            stage("target-files-unverified")
            return refuse(unready)
        }
        RemoteWriteOwnerFence.check()
        if (consent.lease !== lease) {
            stage("target-review-lease-changed-after-files")
            return refuse("Refresh before starting")
        }
        stage("before-target")
        val result = client.applyAdmissionStep(plan, choice.mode, holds, done, removals).under(receiptHash)
        stage("after-target")
        val backend = when {
            plan.transmission -> "Transmission"
            plan.deluge -> "Deluge"
            else -> "qBittorrent"
        }
        val category = if (plan.target.seed) "Seed" else "Download"
        if (result is ClientOperationOutcome.Verified) confirmed = when (choice.mode) {
            Mode.WAIT -> "Queued next on $backend. Waiting for a ${category.lowercase()} slot."
            Mode.FORCE -> if (plan.transmission) "Transmission confirmed an active ${category.lowercase()} above the normal limit."
                else "Forced ${category.lowercase()} confirmed on $backend. Stop to end the override."
            Mode.MAKE_ROOM -> if (removals.isEmpty()) "$category admitted on $backend after ${done.size} confirmed stops."
                else "$category admitted on $backend. Stopped · ${done.size - removals.size}. Removed · ${removals.size}. " +
                    if (deletes.isEmpty()) "No data deletion requested." else "File deletion requested · ${deletes.size}."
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
    fun cap(title: String, value: NativeQueue.Limit, before: Int, after: Int): String =
        "$title · $before → $after · " + (if (value.limited) "limit ${value.slots}" else "unlimited") +
            (if (value.limited && before >= value.slots && title != "Checking") " · full" else "")
    Dialog(onDismissRequest = { finish(null) }) {
        Surface(shape = MaterialTheme.shapes.large) {
            LazyColumn(state = list, modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { SelectTextAction() }
                item {
                    Text("Queue full · $label", Modifier.semantics { heading() })
                    Text("Start · ${plan.target.name} · ${plan.target.shownHash}")
                    if (plan.target.seed) Text("Starting as a seed. A download slot cannot satisfy a seed limit.")
                    Text("Observed → predicted if admitted. " + if (plan.stalledMinutes != null) "Stalled transfers may stop counting after ${plan.stalledMinutes} minutes." else if (plan.countsSlow) "Slow transfers count." else "Slow-job exemptions may apply.")
                    Text(cap("Downloads", plan.limits.downloads, plan.downloads, predicted - afterSeeds))
                    plan.limits.total?.let { Text(cap("Overall", it, plan.active.size, predicted)) }
                        ?: Text("No overall or checking limit reported.")
                    Text(cap("Seeds", plan.limits.seeds, plan.seeds, afterSeeds))
                    plan.limits.checking?.let { Text(cap("Checking", it, 0, 0)) }
                    Text("${selected.size} selected of ${plan.active.size} active", Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                    })
                    if (plan.stopOnly) Text("Stop can free a slot. Registration removal is unavailable on this version.")
                    if (!plan.ready) Text("Changes unavailable. Check slow-job exemptions, forced jobs, waiting jobs and limits.")
                    else if (chosen == null) {
                        Text("Pause and Stop both hold until resumed. These jobs are already managed." +
                            if (plan.stopOnly) "" else " Remove unregisters a job" +
                                if (deletable.isEmpty()) ". Deleting data needs a separate Details review." else ", and can also delete its files.")
                        Text("Exclude a transfer to keep it out of this review’s actions. The client’s queue rules still apply.")
                        if (plan.active.size > 1) {
                            ClearableTransferSearchField(filter, { filter = it.take(200) }, "Find active transfers by name or hash")
                            if (filter.isNotBlank()) Text("${matches.size} matches. Selected transfers stay visible.")
                        }
                        if (suggestion != null) {
                            OutlinedButton(onClick = { selected = selected + suggestion.hash }, modifier = touch) {
                                Text("Select suggested Stop · ${suggestion.name} · ${suggestion.shownHash}")
                            }
                        } else if (!plan.permits(Mode.MAKE_ROOM, selected)) {
                            Text("No matching Stop can free this slot. Check the filter and exclusions.")
                        }
                        ResponsiveActionGroup(maxColumns = 2) { place ->
                            OutlinedButton(onClick = {
                                selected = selected + available
                                removals = removals - available
                                deletes = deletes - available
                            }, enabled = available.isNotEmpty(), modifier = place) {
                                Text(when {
                                    filter.isNotBlank() -> "Set eligible matches to Stop"
                                    excluded.isEmpty() -> "Select all for Stop"
                                    else -> "Select all except excluded for Stop"
                                })
                            }
                            OutlinedButton(onClick = { selected = emptySet(); removals = emptySet(); deletes = emptySet() }, modifier = place) { Text("Clear selection") }
                        }
                    }
                }
                val visible = if (chosen != null) plan.active else plan.active.filter { it.hash in matches || it.hash in selected }
                items(visible, key = { it.hash }) { row ->
                    val checked = row.hash in selected
                    Column {
                        Text(row.name, Modifier.semantics { heading() })
                        Text("$label · ${row.shownHash}")
                        Text((if (plan.transmission) "${if (row.seed) "Seeds" else "Downloads"} · Position ${row.key.priority}" else if (row.seed) "Seeds · Overall" else "Downloads · Overall · Position ${row.key.priority}") +
                            if (row.state == RemoteAdmission.State.FORCED) " · Forced" else "")
                        Text(row.details)
                        val isExcluded = row.hash in excluded
                        if (chosen == null && plan.ready) {
                            val change = if (isExcluded) "Allow selection" else "Exclude from actions"
                            OutlinedButton(onClick = {
                                selected = selected - row.hash
                                removals = removals - row.hash
                                deletes = deletes - row.hash
                                excluded = if (isExcluded) excluded - row.hash else excluded + row.hash
                            }, modifier = touch.semantics {
                                contentDescription = "$change · ${row.name} · ${row.hash} · $label"
                            }) { Text(change) }
                        }
                        if (isExcluded) Text("Excluded from this review")
                        else if (chosen == null && plan.ready) {
                            Column(touch.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = {
                                removals = removals - row.hash
                                deletes = deletes - row.hash
                                selected = if (it) selected + row.hash else selected - row.hash
                            }).semantics { contentDescription = "Select · ${row.name} · ${row.hash} · $label" }) {
                                Checkbox("RemoteCapacityDialog.1", checked, onCheckedChange = null)
                                Text(when (row.hash) {
                                    in deletes -> "Remove and delete files"
                                    in removals -> "Remove, keep files"
                                    else -> "Pause / Stop"
                                })
                            }
                            if (checked && !plan.stopOnly) {
                                val remove = row.hash in removals
                                val change = if (remove) "Switch to Stop" else "Switch to Remove, keep files"
                                OutlinedButton(onClick = {
                                    removals = if (remove) removals - row.hash else removals + row.hash
                                    deletes = deletes - row.hash
                                }, modifier = touch.semantics {
                                    contentDescription = "$change · ${row.name} · ${row.hash} · $label"
                                }) { Text(change) }
                                if (remove && row.hash in deletable) {
                                    val files = if (row.hash in deletes) "Keep files instead" else "Also delete its files"
                                    OutlinedButton(onClick = {
                                        deletes = if (row.hash in deletes) deletes - row.hash else deletes + row.hash
                                    }, modifier = touch.semantics {
                                        contentDescription = "$files · ${row.name} · ${row.hash} · $label"
                                    }) { Text(files) }
                                }
                            }
                        } else Text(when {
                            row.hash in deletes -> "Remove registration and delete files"
                            row.hash in removals -> "Remove registration, keep files"
                            checked -> "Stop until resumed"
                            else -> "No action"
                        })
                        if (chosen != null && row.hash in deletes) {
                            Text("Folder on $label: ${row.directory}", style = MaterialTheme.typography.bodySmall)
                            deleteSpace(row.hash)
                        }
                    }
                }
                item {
                    if (plan.ready && chosen == null) {
                        if (selected.isEmpty()) {
                            if (!plan.canWait) Text(when {
                                !plan.deluge && !plan.transmission && plan.target.seed ->
                                    "Queue next unavailable. qBittorrent reports no queue position for seeds."
                                !plan.deluge && !plan.transmission && plan.seeds > 0 &&
                                    (!plan.limits.downloads.limited || plan.downloads.toLong() < plan.limits.downloads.slots) ->
                                    "Queue next unavailable. A normal Start could take an active seed’s slot."
                                else -> "Queue next unavailable. Starting in this position could displace another transfer."
                            })
                            ResponsiveActionGroup(maxColumns = 2) { place ->
                                OutlinedButton(onClick = { mode = Mode.WAIT }, enabled = plan.canWait, modifier = place) { Text("Queue next") }
                                OutlinedButton(onClick = { mode = Mode.FORCE }, enabled = plan.canForce, modifier = place) { Text("Review Start anyway") }
                            }
                            if (plan.deluge) Text("Deluge has no verified forced Start. Choose active transfers to free capacity.")
                            else if (!plan.canForce) Text("Forced Start is unavailable for this combination of limits.")
                        } else {
                            val sufficient = plan.permits(Mode.MAKE_ROOM, selected, removals)
                            if (!sufficient) Text(if (plan.target.seed) "Choose at least one active seed."
                                else "Choose at least one active download.",
                                Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            Button(onClick = { mode = Mode.MAKE_ROOM }, enabled = sufficient, modifier = touch) {
                                Text("Review Make room and start")
                            }
                        }
                    } else if (chosen != null) {
                        Text(when (chosen) {
                            Mode.WAIT -> "Request the next ${if (plan.target.seed) "seed" else "download"} slot. Later changes to queue order can affect admission."
                            Mode.FORCE -> if (plan.transmission)
                                "Request Start Now above the ${if (plan.target.seed) "seed" else "download"} limit. This can increase network and disk usage. Transmission reports activity without a persistent forced flag."
                            else if (plan.target.seed) "Force this seed beyond normal limits until stopped. It can upload immediately and use additional bandwidth."
                            else "Force this job beyond the normal limits until stopped. This can increase network and disk usage."
                            Mode.MAKE_ROOM -> if (removals.isEmpty())
                                "Stop every selected transfer before starting. A later refusal leaves confirmed stops in place."
                            else "Remove ${removals.size} registrations and stop ${selected.size - removals.size} transfers before starting. " +
                                "Removal loses the client entry and its history. " +
                                (if (deletes.isEmpty()) "Files are kept by request. " else "The client is asked to delete the files of ${deletes.size}, " +
                                    "after a check that no other transfer uses them. This cannot be undone. ") +
                                "Chunks cannot verify the remote disk. Earlier changes remain in place if a later step fails."
                        })
                        Button(onClick = {
                            if (selected.none { it in excluded } && plan.permits(chosen, selected, removals)) {
                                val run = { finish(RemoteCapacityDialog.Choice(chosen, selected, removals, deletes)) }
                                if (deletes.isNotEmpty()) confirmSensitive("Delete the files of ${deletes.size} transfers", run)
                                else if (removals.size > 1) confirmSensitive("Remove ${removals.size} transfers", run) else run()
                            }
                        }, modifier = touch) {
                            Text(when (chosen) {
                                Mode.WAIT -> "Confirm Queue next"
                                Mode.FORCE -> "Start anyway"
                                Mode.MAKE_ROOM -> if (removals.isEmpty()) "Apply stops and start"
                                    else if (deletes.isEmpty()) "Remove, keep files and apply choices" else "Remove, delete chosen files and start"
                            })
                        }
                        OutlinedButton(onClick = { mode = null }, modifier = touch) { Text("Edit choices") }
                    }
                    OutlinedButton(onClick = { finish(null) }, modifier = touch) { Text("Cancel without changes") }
                }
            }
        }
    }
}

internal fun matchesCapacitySearch(filter: String, name: String, hash: String): Boolean {
    val term = filter.trim()
    return term.isEmpty() || name.contains(term, ignoreCase = true) || hash.contains(term, ignoreCase = true)
}
