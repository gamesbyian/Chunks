package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Exclude progress and rates so a routine poll does not dismiss a valid review. */
private data class BatchOwner(
    val identity: String, val registration: String, val path: String,
    val metadataKnown: Boolean, val unresolved: Boolean, val stopped: Boolean
)

/**
 * Explicit, source-safe local Collection assignment. A transfer's Collection
 * membership is independent of native libtorrent metadata and download paths.
 *
 * Only observed displayed results are selectable; if the engine list changes,
 * the selection is discarded rather than silently targeting stale identities.
 */
@Composable
internal fun LocalBatchCollectionPanel(
    transfers: List<LocalTransferStatus>,
    shown: List<LocalTransferStatus>,
    inventoryStale: Boolean,
    store: TransferCollectionStore,
    onMembershipChanged: () -> Unit,
    /** Reviewed Start (true) / Stop (false) of exactly the selected identities. */
    onBatchLifecycle: ((List<String>, Boolean) -> Unit)? = null,
    /** Signed-in server host for batch Copy Transfer to server; null hides it. */
    copyServerLabel: String? = null,
    onBatchCopyToServer: ((List<String>) -> Unit)? = null,
    /** Batch Move step 1 (verified destination Adds + journal); null hides it. */
    onBatchMoveToServer: ((List<String>) -> Unit)? = null
) = key(
    // Retire open reviews immediately if the same locator now denotes another job.
    transfers.map { Triple(it.localRecordIdentity(), it.nativeReviewToken, it.identityUnresolved || !it.metadataKnown) }.sortedBy { it.first },
    inventoryStale
) {
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var draft by remember { mutableStateOf("") }
    var confirming by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = {
            expanded = !expanded
            selected = emptySet()
            confirming = false
            message = null
        }, enabled = !saving && !inventoryStale && transfers.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(if (expanded) tr("local_batch_collection_panel.close_local_batch_selection", "Close local batch selection") else tr("local_batch_collection_panel.batch_organize_local_transfers",
                "Batch organize local transfers"))
        }
        if (!expanded) return@Column
        val chosen = transfers.filter { it.infoHash in selected }
        val owners = chosen.map {
            BatchOwner(it.localRecordIdentity(), it.nativeReviewToken, it.savePath,
                it.metadataKnown, it.identityUnresolved, it.stopped)
        }
        var lifecycleConfirm by remember(owners) { mutableStateOf<Boolean?>(null) }
        var copyConfirm by remember(owners) { mutableStateOf(false) }
        var moveConfirm by remember(owners) { mutableStateOf(false) }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr("local_batch_collection_panel.add_selected_transfers_to_a_collection", "Add selected transfers to a Collection"),
                    style = MaterialTheme.typography.titleMedium)
                Text(tr("local_batch_collection_panel.selected_this_only_changes_chunks_metadata_on",
                    "{selectedCount} selected. This only changes Chunks metadata on this device. No torrent, download file, folder, " +
                    "or seeding behavior changes.",
                    selected.size),
                    style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val next = selected + shown.map { it.infoHash }
                        if (next.size > 512) message = tr("local_batch_collection_panel.limit_512_transfers_per_batch_narrow_the",
                            "Limit 512 transfers per batch. Narrow the results.")
                        else { selected = next; confirming = false; message = null }
                    }, enabled = !saving && !inventoryStale && shown.isNotEmpty(),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text(tr("local_batch_collection_panel.select_shown", "Select shown ({shownCount})", shown.size))
                    }
                    OutlinedButton(onClick = { selected = emptySet(); confirming = false },
                        enabled = !saving && selected.isNotEmpty(),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text(tr("common.clear", "Clear"))
                    }
                }
                // One list of compact choices rather than duplicate heavy transfer cards.
                shown.take(20).forEach { transfer ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = transfer.infoHash in selected,
                            enabled = !saving && !inventoryStale,
                            role = Role.Checkbox,
                            onValueChange = { checked ->
                                selected = if (checked && selected.size < 512)
                                    selected + transfer.infoHash
                                else if (checked) selected
                                else selected - transfer.infoHash
                                confirming = false
                            }
                        ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox("LocalBatchCollectionPanel.1", checked = transfer.infoHash in selected, onCheckedChange = null)
                        Text(transfer.name, modifier = Modifier.weight(1f), maxLines = 2)
                    }
                }
                if (shown.size > 20) {
                    Text(tr("local_batch_collection_panel.only_the_first_20_results_have_individual",
                        "Only the first 20 results have individual checkboxes here. Use Select shown for all {shownCount} matching " +
                        "transfers.",
                        shown.size),
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedTextField(value = draft,
                    onValueChange = { draft = it; confirming = false },
                    label = { Text(tr("common.collection_name", "Collection name")) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                if (confirming) {
                    Text(tr("local_batch_collection_panel.confirm_saving_selected_memberships_to_on_this",
                        "Confirm saving {selectedCount} selected memberships to '{draft}' on this device.",
                        selected.size, draft.trim()))
                }
                Button(onClick = {
                    val name = CollectionMembershipRules.cleanName(draft)
                    val ids = transfers.filter { it.infoHash in selected }.mapNotNull { localTransferKey(it)?.storedIdentity() }
                    if (ids.size != selected.size) {
                        message = tr("local_batch_collection_panel.the_selected_transfers_changed_select_them_again",
                            "The selected transfers changed. Select them again.")
                        return@Button
                    }
                    if (name == null || ids.isEmpty()) {
                        message = tr("local_batch_collection_panel.select_transfers_and_enter_a_valid_collection",
                            "Select transfers and enter a valid Collection.")
                    } else if (!confirming) {
                        confirming = true
                    } else {
                        saving = true
                        scope.launch {
                            try {
                                val saved = withContext(Dispatchers.IO) {
                                    store.addBatch(TransferCollectionStore.LOCAL_ENGINE_SCOPE, ids, name)
                                }
                                if (saved) {
                                    message = tr("local_batch_collection_panel.saved_local_collection_memberships",
                                        "Saved {idsCount} local Collection memberships.",
                                        ids.size)
                                    selected = emptySet()
                                    expanded = false
                                    draft = ""
                                    onMembershipChanged()
                                } else {
                                    message = tr("local_batch_collection_panel.save_could_not_be_verified_inspect_current",
                                        "Save could not be verified. Inspect current Collection memberships before another attempt.")
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                message = tr("local_batch_collection_panel.save_outcome_uncertain_inspect_memberships_before_retry",
                                    "Save outcome uncertain; inspect memberships before retry.")
                            } finally {
                                confirming = false
                                saving = false
                            }
                        }
                    }
                }, enabled = !inventoryStale && !saving && selected.isNotEmpty() &&
                    CollectionMembershipRules.cleanName(draft) != null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(if (confirming) tr("local_batch_collection_panel.confirm_local_batch_collection", "Confirm local batch Collection") else
                        tr("local_batch_collection_panel.review_local_collection_assignment", "Review local Collection assignment"))
                }
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (onBatchCopyToServer != null && copyServerLabel != null) {
                    Text(tr("local_batch_collection_panel.copy_selected_to_the_remote_client", "Copy selected to the remote client"), style = MaterialTheme.typography.titleMedium)
                    OutlinedButton(onClick = { copyConfirm = !copyConfirm },
                        enabled = !saving && !inventoryStale && selected.isNotEmpty() &&
                            selected.size <= io.github.gamesbyian.chunks.model.BatchRemoteCopy.MAX_ITEMS,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(tr("local_batch_collection_panel.copy_transfer_to_remote_client",
                            "Copy Transfer to remote client ({selectedCount})…",
                            selected.size))
                    }
                    if (copyConfirm) {
                        Text(tr("local_batch_collection_panel.adds_each_selected_torrents_exact_definition_to",
                            "Adds each selected torrent's exact definition to {copyServerLabel} as a new, stopped job at the remote " +
                            "client's default Place, one at a time. Downloaded files are not transferred: the remote client downloads " +
                            "on its own, and these local transfers stay exactly as they are. Torrents already on the remote client " +
                            "are skipped. Tracker addresses (which can include private passkeys) go only to this remote client. If an " +
                            "Add cannot be confirmed, Chunks stops there without retrying.",
                            copyServerLabel),
                            style = MaterialTheme.typography.bodySmall)
                        Button(onClick = {
                            copyConfirm = false
                            val ids = transfers.filter { it.infoHash in selected }.map { it.infoHash }
                            selected = emptySet()
                            onBatchCopyToServer(ids)
                        }, enabled = !saving && !inventoryStale,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(tr("local_batch_collection_panel.confirm_copy_to_remote_client", "Confirm copy to remote client"))
                        }
                    }
                }
                if (onBatchMoveToServer != null && copyServerLabel != null) {
                    OutlinedButton(onClick = { moveConfirm = !moveConfirm },
                        enabled = !saving && !inventoryStale && selected.isNotEmpty() &&
                            selected.size <= io.github.gamesbyian.chunks.model.BatchRemoteCopy.MAX_ITEMS,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(tr("local_batch_collection_panel.move_transfer_to_remote_client",
                            "Move Transfer to remote client ({selectedCount})…",
                            selected.size))
                    }
                    if (moveConfirm) {
                        Text(tr("local_batch_collection_panel.moves_the_torrent_jobs_not_their_files",
                            "Moves the torrent jobs, not their files, in two steps. First Chunks adds each selected torrent to " +
                            "{copyServerLabel} as a stopped job and confirms it there. Then you review and separately confirm " +
                            "removing the original local jobs. Downloaded files stay on this device and keep using its storage; the " +
                            "remote client may download everything again.",
                            copyServerLabel), style = MaterialTheme.typography.bodySmall)
                        Button(onClick = {
                            moveConfirm = false
                            val ids = transfers.filter { it.infoHash in selected }.map { it.infoHash }
                            selected = emptySet()
                            onBatchMoveToServer(ids)
                        }, enabled = !saving && !inventoryStale,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(tr("local_batch_collection_panel.add_to_remote_client_then_review_removal",
                                "Add to remote client, then review removal"))
                        }
                    }
                }
                if (onBatchLifecycle != null) {
                    val toStart = chosen.count { it.stopped }
                    val toStop = chosen.size - toStart
                    Text(tr("local_batch_collection_panel.start_or_stop_selected", "Start or stop selected"), style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { lifecycleConfirm = true },
                            enabled = !saving && !inventoryStale && toStart > 0,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.start_2", "Start {toStart}", toStart)) }
                        OutlinedButton(onClick = { lifecycleConfirm = false },
                            enabled = !saving && !inventoryStale && toStop > 0,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.stop_2", "Stop {toStop}", toStop)) }
                    }
                    lifecycleConfirm?.let { start ->
                        Text(tr("local_batch_collection_panel.start_selected_local_transfers_one_at_a",
                            "{start, select, yes {Start} other {Stop}} {detail} selected local transfers one at a time. If any state " +
                            "cannot be confirmed, Chunks stops there without retrying. Files stay where they are.",
                            start, if (start) toStart else toStop),
                            style = MaterialTheme.typography.bodySmall)
                        Button(onClick = {
                            lifecycleConfirm = null
                            val ids = chosen.map { it.infoHash }
                            if (ids.size != selected.size || ids.toSet() != selected) return@Button
                            selected = emptySet()
                            onBatchLifecycle(ids, start)
                        }, enabled = !saving && !inventoryStale,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(if (start) tr("common.confirm_start", "Confirm Start") else tr("common.confirm_stop", "Confirm Stop"))
                        }
                    }
                }
            }
        }
    }
}
