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
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Exact Local Device stored identity: v1, v2-only or a verified hybrid pair. */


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
        .semantics { stateDescription = if (state.open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
        Text(if (state.open) tr("transfer_names_review.hide_transfer_name_review", "Hide transfer name review") else tr("transfer_names_review.review_transfer_names_on_this_device",
            "Review transfer names on this device"))
    }
    val coroutines = rememberCoroutineScope()
    if (!state.open) return
    val blocked = LocalMutationFence.revision.blockingState.value
    val fence = LocalMutationFence.revision.snapshot()
    val rows = remember(transfers) { transfers.mapNotNull { t -> localTransferKey(t)?.let { TransferNameRow(it, t.name) } } }
    TransferNamesReview(EnvironmentSnapshots.LOCAL, TransferCollectionStore.LOCAL_ENGINE_SCOPE, rows, stale,
        aliasStore, aliasRevision, state, coroutines, fence,
        { state.open && !blocked && LocalMutationFence.revision.isCurrent(fence) }, onAliasesChanged)
}

/**
 * One exact client's name review. [identity] is that client's alias key: a v1 or v2 digest, or a
 * verified pair. A truncated client locator never reaches this list.
 */
internal data class TransferNameRow(val identity: String, val name: String, val key: UnifiedTransferKey?) {
    constructor(key: UnifiedTransferKey, name: String) : this(key.storedIdentity(), name, key)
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
        private set

    fun clearDraft() {
        selected.clear()
        edits.clear()
        feedback = null
    }

    fun prepare(proposals: List<AliasReviewProposal>, validIdentity: (String) -> Boolean) {
        if (working) return
        val names = proposals.filter { selected[it.hash] == true }
            .associate { it.hash to (edits[it.hash] ?: it.suggestedName) }
        try {
            awaiting = AliasReviewPlanner.prepare(proposals, names, validIdentity)
            feedback = null
        } catch (failure: IllegalArgumentException) {
            feedback = failure.message ?: tr("transfer_names_review.fix_invalid_names_before_continuing",
                "Fix invalid names before continuing.")
        }
    }

    fun apply(coroutines: CoroutineScope, store: TransferAliasStore, scope: String,
        current: () -> Boolean, validIdentity: (String) -> Boolean, settled: (Boolean, Int) -> Unit) {
        val batch = awaiting
        if (batch.isEmpty()) return
        write(coroutines, current, { store.saveReviewedBatch(scope, batch, validIdentity, it) }) { saved ->
            awaiting = emptyList()
            if (saved) {
                clearDraft()
                undoable = batch
            }
            settled(saved, batch.size)
        }
    }

    fun undo(coroutines: CoroutineScope, store: TransferAliasStore, scope: String,
        current: () -> Boolean, settled: (Boolean) -> Unit) {
        val batch = undoable
        if (batch.isEmpty()) return
        write(coroutines, current, { store.undoReviewedBatch(scope, batch, it) }) { undone ->
            undoable = emptyList()
            settled(undone)
        }
    }

    private fun write(coroutines: CoroutineScope, current: () -> Boolean,
        change: (() -> Boolean) -> Boolean, settled: (Boolean) -> Unit) {
        if (working || !current()) return
        working = true
        coroutines.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val committed = withContext(Dispatchers.IO) {
                    val task = currentCoroutineContext()
                    try {
                        change { task.isActive && current() }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: RuntimeException) {
                        false
                    }
                }
                settled(committed)
            } finally {
                working = false
            }
        }
    }
}

/** Shared proposal read for the visible page of each name-review surface. */
@Composable
internal fun rememberNameProposals(shown: List<TransferNameRow>, aliasStore: TransferAliasStore,
    scope: String, aliasRevision: Int, validIdentity: (String) -> Boolean): List<AliasReviewProposal>? {
    val confirmed = rememberConfirmedMediaAssignments().value
    return androidx.compose.runtime.key(shown, scope, aliasRevision, confirmed) {
        produceState<List<AliasReviewProposal>?>(null) {
            value = withContext(Dispatchers.IO) {
                val task = currentCoroutineContext()
                val eligible = shown.filter { validIdentity(it.identity) }
                val aliases = aliasStore.getBatch(scope, eligible.mapTo(mutableSetOf()) { it.identity }) { task.ensureActive() }
                AliasReviewPlanner.discoverFrom(eligible, { it.identity }, { it.name },
                    hasAlias = { it.identity in aliases },
                    identified = { row -> identifiedMediaNameSuggestions(row.key?.let { confirmed[MediaTransferKey.of(it)] }, row.name) },
                    validIdentity = { true })
            }
        }.value
    }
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
    clientLabel: String, environment: EnvironmentId, aliasScope: String, rows: @Composable () -> List<TransferNameRow>, stale: Boolean,
    aliasStore: TransferAliasStore, state: TransferNamesReviewState, coroutines: CoroutineScope, generation: Long,
    current: () -> Boolean
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = { state.open = !state.open }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .semantics { stateDescription = if (state.open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
            Text(if (state.open) tr("transfer_names_review.hide_name_review_for", "Hide name review for {clientLabel}", clientLabel) else tr("transfer_names_review.review_transfer_names_on",
                "Review transfer names on {clientLabel}",
                clientLabel))
        }
        if (state.open) TransferNamesReview(environment, aliasScope, rows(), stale, aliasStore, TransferAliasStore.revision,
            state, coroutines, generation, { state.open && current() }) {}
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
    val pages = state.pages
    val validIdentity = { identity: String -> isAliasIdentity(environment, identity) }
    val (total, shown) = remember(transfers, pages.query, pages.page) {
        AliasReviewPlanner.page(transfers, pages.query, pages.page) { it.name }
    }
    val proposals = rememberNameProposals(shown, aliasStore, scope, aliasRevision, validIdentity)
    val selected = state.selected
    val edits = state.edits

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(tr("transfer_names_review.clean_up_transfer_names", "Clean up transfer names"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(tr("transfer_names_review.proposals_use_identified_media_first_then_the",
            "Proposals use identified media first, then the filename. Chunks saves names locally; no torrent, file or seeding data " +
            "changes."),
            style = MaterialTheme.typography.bodySmall)
        state.feedback?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (state.undoable.isNotEmpty()) OutlinedButton(enabled = !state.working, onClick = {
            state.undo(coroutines, aliasStore, scope, current) { undone ->
                state.feedback = if (undone) tr("transfer_names_review.restored_the_original_names_for_that_batch",
                    "Restored the original names for that batch.")
                    else tr("transfer_names_review.some_names_have_changed_since_nothing_was",
                        "Some names have changed since; nothing was undone.")
                if (undone) onAliasesChanged()
            }
        }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("transfer_names_review.undo_last_batch",
            "Undo last batch ({undoableCount})",
            state.undoable.size)) }

        if (state.awaiting.isEmpty()) pages.Controls(total, !state.working, state::clearDraft)
        val list = proposals
        when {
            list == null -> Text(tr("common.preparing_suggestions", "Preparing suggestions…"), style = MaterialTheme.typography.bodySmall)
            state.awaiting.isNotEmpty() -> ConfirmNames(state.awaiting, stale || state.working,
                onBack = { state.awaiting = emptyList() },
                onApply = {
                    state.apply(coroutines, aliasStore, scope, current, validIdentity) { saved, count ->
                        if (saved) onAliasesChanged()
                        state.feedback = if (saved) tr("transfer_names_review.saved_names_on_this_device",
                            "Saved {count} names on this device.",
                            count)
                            else tr("transfer_names_review.no_names_were_changed_one_or_more",
                                "No names were changed. One or more already have a name, or saving failed. Review again.")
                    }
                })
            list.isEmpty() -> Text(tr("transfer_names_review.no_suggestions_on_this_page_existing_names",
                "No suggestions on this page. Existing names are never overwritten."),
                style = MaterialTheme.typography.bodySmall)
            else -> {
                val count = list.count { selected[it.hash] == true }
                Text(tr("transfer_names_review.suggestions_on_this_page", "{listCount} suggestions on this page", list.size),
                    style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { list.forEach { selected[it.hash] = true }; state.feedback = null },
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.select_shown", "Select shown")) }
                    TextButton(onClick = { selected.clear(); state.feedback = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.clear",
                        "Clear")) }
                    Button(enabled = count > 0 && !stale, onClick = {
                        state.prepare(list, validIdentity)
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("transfer_names_review.review_selected",
                        "Review {count} selected",
                        count)) }
                }
                if (stale) Text(tr("transfer_names_review.waiting_for_a_current_list_before_names",
                    "Waiting for a current list before names can be saved."),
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
                Checkbox("TransferNamesReview.1", checked = checked, onCheckedChange = onSelect,
                    modifier = Modifier.semantics { contentDescription = tr("transfer_names_review.select_proposed_name_for",
                        "Select proposed name for {originalName}",
                        item.originalName) })
                Column(Modifier.weight(1f)) {
                    Text(item.originalName, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text(tr("transfer_names_review.proposed", "Proposed: {edit}", (edit ?: item.suggestedName)), style = MaterialTheme.typography.bodyMedium)
                    Text(item.explanation, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (checked) {
                if (item.alternatives.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    item.alternatives.forEach { s ->
                        OutlinedButton(onClick = { onEdit(s.name) }, modifier = Modifier.heightIn(min = 48.dp)
                            .semantics { contentDescription = tr("transfer_names_review.use",
                                "Use {sName} · {explanation}",
                                s.name, s.explanation) }) { Text(s.name, maxLines = 2) }
                    }
                }
                OutlinedTextField(value = edit ?: item.suggestedName, onValueChange = onEdit,
                    label = { Text(tr("transfer_names_review.name_for", "Name for {originalName}", item.originalName), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    maxLines = 3, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ConfirmNames(writes: List<AliasReviewWrite>, busy: Boolean, onBack: () -> Unit, onApply: () -> Unit) {
    Card {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("transfer_names_review.confirm_names", "Confirm {writesCount} names", writes.size), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
            writes.forEach { w ->
                Text(w.originalName, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("→ " + w.alias, fontWeight = FontWeight.Bold)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back_to_editing",
                    "Back to editing")) }
                Button(onClick = onApply, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("transfer_names_review.save_names",
                    "Save names")) }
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
            ClientNamesReviewPanel(labels[source.environment] ?: tr("common.this_client", "this client"), source.environment, scope,
                rows = {
                    remember(source.transfers) {
                        source.transfers.mapNotNull { row -> row.aliasOwner?.let { TransferNameRow(it, row.originalName) } }
                    }
                }, stale = !source.canClaimCompleteLiveInventory, store,
                states.getOrPut(source.environment) { TransferNamesReviewState() }, coroutines, snapshotRevision, current)
        }
    }
}
