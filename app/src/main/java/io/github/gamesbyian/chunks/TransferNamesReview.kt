package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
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
import androidx.compose.ui.platform.LocalContext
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
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Exact Local Device stored identity: v1, v2-only or a verified hybrid pair. */
internal fun isLocalAliasIdentity(identity: String): Boolean =
    isAliasIdentity(EnvironmentSnapshots.LOCAL, identity)

/**
 * Batch list-name review for transfers on this device. Proposals lead with the confirmed media
 * identity, then filename cleanup; nothing is selected or saved without explicit review, existing
 * names are never replaced and the last batch can be undone while unchanged. Chunks-only labels:
 * no engine command, torrent metadata or file change.
 */
@Composable
internal fun LocalNamesReviewPanel(
    transfers: List<LocalTransferStatus>,
    stale: Boolean,
    aliasStore: TransferAliasStore,
    aliasRevision: Int,
    onAliasesChanged: () -> Unit
) {
    val state = remember { TransferNamesReviewState() }
    OutlinedButton(onClick = { state.open = !state.open }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .semantics { stateDescription = if (state.open) "Expanded" else "Collapsed" }) {
        Text(if (state.open) "Hide transfer name review" else "Review transfer names on this device")
    }
    val coroutines = rememberCoroutineScope()
    val blocked = LocalMutationFence.revision.blockingState.value
    val fence = LocalMutationFence.revision.snapshot()
    val rows = remember(transfers) { transfers.mapNotNull { t -> localTransferKey(t)?.let { TransferNameRow(it, t.name) } } }
    if (state.open) TransferNamesReview(EnvironmentSnapshots.LOCAL, TransferCollectionStore.LOCAL_ENGINE_SCOPE, rows, stale,
        aliasStore, aliasRevision, state, coroutines, fence,
        { !blocked && LocalMutationFence.revision.isCurrent(fence) }, onAliasesChanged)
}

/**
 * One exact client's name review. [identity] is that client's alias key: a v1 or v2 digest, or a
 * verified pair. A truncated client locator never reaches this list.
 */
internal class TransferNameRow(val key: UnifiedTransferKey, val name: String) {
    val identity: String get() = key.storedIdentity()
}

/** Held by the caller so scrolling a list cannot drop selections or edits. Bound to one exact client. */
internal class TransferNamesReviewState {
    var open by mutableStateOf(false)
    val pages = NameReviewPages()
    val selected = mutableStateMapOf<String, Boolean>()
    val edits = mutableStateMapOf<String, String>()
    var awaiting by mutableStateOf<List<AliasReviewWrite>>(emptyList())
    var undoable by mutableStateOf<List<AliasReviewWrite>>(emptyList())
    var feedback by mutableStateOf<String?>(null)
    var working by mutableStateOf(false)
}

/** Exact stored identity in one environment: v1, full v2 or a verified pair. */
internal fun isAliasIdentity(environment: EnvironmentId, identity: String): Boolean =
    runCatching { UnifiedTransferKey.restore(environment, identity).storedIdentity() == identity }.getOrDefault(false)

/**
 * The shared batch list-name review for a saved or connected remote client. The caller supplies only
 * rows its privacy and account checks currently allow. Same store, preview, batch save and Undo as
 * this device; nothing is sent to the client.
 */
@Composable
internal fun ClientNamesReviewPanel(
    clientLabel: String, environment: EnvironmentId, aliasScope: String, rows: List<TransferNameRow>, stale: Boolean,
    aliasStore: TransferAliasStore, state: TransferNamesReviewState, coroutines: CoroutineScope, generation: Long,
    current: () -> Boolean
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = { state.open = !state.open }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .semantics { stateDescription = if (state.open) "Expanded" else "Collapsed" }) {
            Text(if (state.open) "Hide name review for $clientLabel" else "Review transfer names on $clientLabel")
        }
        if (state.open) TransferNamesReview(environment, aliasScope, rows, stale, aliasStore, TransferAliasStore.revision,
            state, coroutines, generation, current) {}
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferNamesReview(
    environment: EnvironmentId,
    scope: String,
    transfers: List<TransferNameRow>,
    stale: Boolean,
    aliasStore: TransferAliasStore,
    aliasRevision: Int,
    state: TransferNamesReviewState,
    coroutines: CoroutineScope,
    generation: Long,
    current: () -> Boolean,
    onAliasesChanged: () -> Unit
) {
    val confirmed = rememberConfirmedMediaAssignments().value
    val pages = state.pages
    val validIdentity = { identity: String -> isAliasIdentity(environment, identity) }
    val (total, shown) = remember(transfers, pages.query, pages.page) {
        AliasReviewPlanner.page(transfers, pages.query, pages.page) { it.name }
    }
    // Preferences reads happen off the main thread; null until the review is ready.
    val proposals by androidx.compose.runtime.key(pages.query, pages.page) {
        produceState<List<AliasReviewProposal>?>(null, shown, aliasRevision, confirmed) {
            value = withContext(Dispatchers.IO) {
                AliasReviewPlanner.discoverFrom(shown, { it.identity }, { it.name },
                    hasAlias = { aliasStore.get(scope, it.identity) != null },
                    identified = { identifiedMediaNameSuggestions(confirmed[MediaTransferKey.of(it.key)], it.name) },
                    validIdentity = validIdentity)
            }
        }
    }
    val selected = state.selected
    val edits = state.edits

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Clean up transfer names", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text("Proposals use identified media first, then the filename. Chunks saves names locally; no torrent, file or seeding data changes.",
            style = MaterialTheme.typography.bodySmall)
        state.feedback?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (state.undoable.isNotEmpty()) OutlinedButton(enabled = !state.working, onClick = {
            val batch = state.undoable; state.working = true
            coroutines.launch {
                val undone = withContext(Dispatchers.IO) { aliasStore.undoReviewedBatch(scope, batch) }
                state.undoable = emptyList(); state.working = false
                state.feedback = if (undone) "Restored the original names for that batch."
                    else "Some names have changed since; nothing was undone."
                if (undone) onAliasesChanged()
            }
        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Undo last batch (${state.undoable.size})") }

        if (state.awaiting.isEmpty()) pages.Controls(total, !state.working) { selected.clear(); edits.clear(); state.feedback = null }
        val list = proposals
        when {
            list == null -> Text("Preparing suggestions…", style = MaterialTheme.typography.bodySmall)
            state.awaiting.isNotEmpty() -> ConfirmNames(state.awaiting, stale || state.working,
                onBack = { state.awaiting = emptyList() },
                onApply = apply@{
                    if (!current()) return@apply
                    val batch = state.awaiting; state.working = true
                    coroutines.launch {
                        val saved = withContext(Dispatchers.IO) {
                            runCatching { aliasStore.saveReviewedBatch(scope, batch, validIdentity) }.getOrDefault(false)
                        }
                        state.working = false; state.awaiting = emptyList()
                        if (saved) {
                            state.undoable = batch; selected.clear(); edits.clear(); onAliasesChanged()
                            state.feedback = "Saved ${batch.size} names on this device."
                        } else state.feedback = "No names were changed. One or more already have a name, or saving failed. Review again."
                    }
                })
            list.isEmpty() -> Text("No suggestions on this page. Existing names are never overwritten.",
                style = MaterialTheme.typography.bodySmall)
            else -> {
                val count = list.count { selected[it.hash] == true }
                Text("${list.size} suggestions on this page",
                    style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { list.forEach { selected[it.hash] = true }; state.feedback = null },
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Select shown") }
                    TextButton(onClick = { selected.clear(); state.feedback = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear") }
                    Button(enabled = count > 0 && !stale, onClick = {
                        val names = list.filter { selected[it.hash] == true }.associate { it.hash to (edits[it.hash] ?: it.suggestedName) }
                        try {
                            state.awaiting = AliasReviewPlanner.prepare(list, names, validIdentity); state.feedback = null
                        } catch (failure: IllegalArgumentException) {
                            state.feedback = failure.message ?: "Fix invalid names before continuing."
                        }
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Review $count selected") }
                }
                if (stale) Text("Waiting for a current list before names can be saved.",
                    style = MaterialTheme.typography.bodySmall)
                val names = remember(shown) { shown.associate { it.identity to it.name } }
                list.forEach { item ->
                    val proposal = edits[item.hash] ?: item.suggestedName
                    NameProposalRow(item, selected[item.hash] == true, edits[item.hash],
                        onSelect = { selected[item.hash] = it; state.feedback = null }, onEdit = { edits[item.hash] = it })
                    NameProposalSelection(item, proposal, generation) {
                        current() && !stale && !state.working && state.awaiting.isEmpty() &&
                            names[item.hash] == item.originalName && (edits[item.hash] ?: item.suggestedName) == proposal
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NameProposalRow(item: AliasReviewProposal, checked: Boolean, edit: String?,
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
private fun ConfirmNames(writes: List<AliasReviewWrite>, busy: Boolean, onBack: () -> Unit, onApply: () -> Unit) {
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

/** Batch tools for saved clients. This device and the connected rTorrent account keep their existing entries. */
internal fun LazyListScope.combinedNameReviews(
    sources: List<EnvironmentTransferSnapshot>, scopes: Map<EnvironmentId, String>, labels: Map<EnvironmentId, String>,
    states: MutableMap<EnvironmentId, TransferNamesReviewState>, coroutines: CoroutineScope, snapshotRevision: Long,
    current: () -> Boolean
) {
    sources.forEach { source ->
        if (source.availability != EnvironmentAvailability.LIVE && source.availability != EnvironmentAvailability.STALE) return@forEach
        val scope = scopes[source.environment] ?: return@forEach
        item(key = "name-review-" + source.environment.value) {
            val store = LocalContext.current.let { remember(it) { TransferAliasStore(it) } }
            val rows = remember(source.transfers) {
                source.transfers.mapNotNull { row -> row.aliasOwner?.let { TransferNameRow(it, row.originalName) } }
            }
            ClientNamesReviewPanel(labels[source.environment] ?: "this client", source.environment, scope, rows,
                stale = !source.canClaimCompleteLiveInventory, store,
                states.getOrPut(source.environment) { TransferNamesReviewState() }, coroutines, snapshotRevision, current)
        }
    }
}
