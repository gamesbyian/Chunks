package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.media.rememberConfirmedMediaAssignments
import io.github.gamesbyian.chunks.model.AliasReviewPlanner
import io.github.gamesbyian.chunks.model.AliasReviewProposal
import io.github.gamesbyian.chunks.model.AliasReviewWrite
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Exact Local Device stored identity: v1, v2-only or a verified hybrid pair. */
internal fun isLocalAliasIdentity(identity: String): Boolean =
    runCatching { UnifiedTransferKey.restore(EnvironmentSnapshots.LOCAL, identity).storedIdentity() == identity }.getOrDefault(false)

/**
 * Batch list-name review for transfers on this device. Proposals lead with the confirmed media
 * identity, then filename cleanup; nothing is selected or saved without explicit review, existing
 * names are never replaced and the last batch can be undone while unchanged. Chunks-only labels:
 * no engine command, torrent metadata or file change.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalNamesReviewPanel(
    transfers: List<LocalTransferStatus>,
    stale: Boolean,
    aliasStore: TransferAliasStore,
    aliasRevision: Int,
    onAliasesChanged: () -> Unit
) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = !open }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .semantics { stateDescription = if (open) "Expanded" else "Collapsed" }) {
        Text(if (open) "Hide transfer name review" else "Review transfer names on this device")
    }
    if (open) LocalNamesReview(transfers, stale, aliasStore, aliasRevision, onAliasesChanged)
}

private class LocalNameItem(val identity: String, val name: String, val mediaKey: MediaTransferKey)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalNamesReview(
    transfers: List<LocalTransferStatus>,
    stale: Boolean,
    aliasStore: TransferAliasStore,
    aliasRevision: Int,
    onAliasesChanged: () -> Unit
) {
    val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
    val confirmed = rememberConfirmedMediaAssignments().value
    val coroutines = rememberCoroutineScope()
    val pages = remember { NameReviewPages() }
    val (total, shown) = remember(transfers, pages.query, pages.page) {
        AliasReviewPlanner.page(transfers, pages.query, pages.page) { it.name }
    }
    // Preferences reads happen off the main thread; null until the review is ready.
    val proposals by androidx.compose.runtime.key(pages.query, pages.page) {
        produceState<List<AliasReviewProposal>?>(null, shown, aliasRevision, confirmed) {
            value = withContext(Dispatchers.IO) {
                val items = shown.mapNotNull { t ->
                    localTransferKey(t)?.let { k -> LocalNameItem(k.storedIdentity(), t.name, MediaTransferKey.of(k)) }
                }
                AliasReviewPlanner.discoverFrom(items, { it.identity }, { it.name },
                    hasAlias = { aliasStore.get(scope, it.identity) != null },
                    identified = { identifiedMediaNameSuggestions(confirmed[it.mediaKey], it.name) },
                    validIdentity = ::isLocalAliasIdentity)
            }
        }
    }
    val selected = remember { mutableStateMapOf<String, Boolean>() }
    val edits = remember { mutableStateMapOf<String, String>() }
    var awaiting by remember { mutableStateOf<List<AliasReviewWrite>>(emptyList()) }
    var undoable by remember { mutableStateOf<List<AliasReviewWrite>>(emptyList()) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Clean up transfer names", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text("Proposals use identified media first, then the filename. Chunks saves names locally; no torrent, file or seeding data changes.",
            style = MaterialTheme.typography.bodySmall)
        feedback?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (undoable.isNotEmpty()) OutlinedButton(enabled = !working, onClick = {
            val batch = undoable; working = true
            coroutines.launch {
                val undone = withContext(Dispatchers.IO) { aliasStore.undoReviewedBatch(scope, batch) }
                undoable = emptyList(); working = false
                feedback = if (undone) "Restored the original names for that batch."
                    else "Some names have changed since; nothing was undone."
                if (undone) onAliasesChanged()
            }
        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Undo last batch (${undoable.size})") }

        if (awaiting.isEmpty()) pages.Controls(total, !working) { selected.clear(); edits.clear(); feedback = null }
        val list = proposals
        when {
            list == null -> Text("Preparing suggestions…", style = MaterialTheme.typography.bodySmall)
            awaiting.isNotEmpty() -> ConfirmLocalNames(awaiting, stale || working,
                onBack = { awaiting = emptyList() },
                onApply = {
                    val batch = awaiting; working = true
                    coroutines.launch {
                        val saved = withContext(Dispatchers.IO) {
                            runCatching { aliasStore.saveReviewedBatch(scope, batch, ::isLocalAliasIdentity) }.getOrDefault(false)
                        }
                        working = false; awaiting = emptyList()
                        if (saved) {
                            undoable = batch; selected.clear(); edits.clear(); onAliasesChanged()
                            feedback = "Saved ${batch.size} names on this device."
                        } else feedback = "No names were changed. One or more already have a name, or saving failed. Review again."
                    }
                })
            list.isEmpty() -> Text("No suggestions on this page. Existing names are never overwritten.",
                style = MaterialTheme.typography.bodySmall)
            else -> {
                val count = list.count { selected[it.hash] == true }
                Text("${list.size} suggestions on this page",
                    style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { list.forEach { selected[it.hash] = true }; feedback = null },
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Select shown") }
                    TextButton(onClick = { selected.clear(); feedback = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear") }
                    Button(enabled = count > 0 && !stale, onClick = {
                        val names = list.filter { selected[it.hash] == true }.associate { it.hash to (edits[it.hash] ?: it.suggestedName) }
                        try {
                            awaiting = AliasReviewPlanner.prepare(list, names, ::isLocalAliasIdentity); feedback = null
                        } catch (failure: IllegalArgumentException) {
                            feedback = failure.message ?: "Fix invalid names before continuing."
                        }
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Review $count selected") }
                }
                if (stale) Text("Waiting for a current list from this device before names can be saved.",
                    style = MaterialTheme.typography.bodySmall)
                val blocked = LocalMutationFence.revision.blockingState.value
                val fence = LocalMutationFence.revision.snapshot()
                val names = remember(shown) { shown.associate { localTransferKey(it)?.storedIdentity() to it.name } }
                list.forEach { item ->
                    val proposal = edits[item.hash] ?: item.suggestedName
                    LocalNameProposalRow(item, selected[item.hash] == true, edits[item.hash],
                        onSelect = { selected[item.hash] = it; feedback = null }, onEdit = { edits[item.hash] = it })
                    NameProposalSelection(item, proposal, fence) {
                        !blocked && !stale && !working && awaiting.isEmpty() && LocalMutationFence.revision.isCurrent(fence) &&
                            names[item.hash] == item.originalName && (edits[item.hash] ?: item.suggestedName) == proposal
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalNameProposalRow(item: AliasReviewProposal, checked: Boolean, edit: String?,
                                 onSelect: (Boolean) -> Unit, onEdit: (String) -> Unit) {
    Card {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Checkbox(checked = checked, onCheckedChange = onSelect,
                    modifier = Modifier.semantics { contentDescription = "Select proposed name for " + item.originalName })
                Column(Modifier.weight(1f)) {
                    Text(item.originalName, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text("Proposed: " + (edit ?: item.suggestedName), style = MaterialTheme.typography.bodyMedium)
                    Text(item.explanation, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (checked) {
                if (item.alternatives.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    item.alternatives.forEach { s ->
                        OutlinedButton(onClick = { onEdit(s.name) }, modifier = Modifier.heightIn(min = 48.dp)
                            .semantics { contentDescription = "Use ${s.name} · ${s.explanation}" }) { Text(s.name, maxLines = 2) }
                    }
                }
                OutlinedTextField(value = edit ?: item.suggestedName, onValueChange = onEdit,
                    label = { Text("Name for " + item.originalName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    maxLines = 3, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ConfirmLocalNames(writes: List<AliasReviewWrite>, busy: Boolean, onBack: () -> Unit, onApply: () -> Unit) {
    Card {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Confirm ${writes.size} names", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
            writes.forEach { w ->
                Text(w.originalName, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("→ " + w.alias, fontWeight = FontWeight.Bold)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to editing") }
                Button(onClick = onApply, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Save names") }
            }
        }
    }
}
