package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.AliasReviewPlanner
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Explicit, bounded queue-wide name review. Only local preferences are changed.
 * User selections/drafts live above the LazyColumn so scrolling cannot apply
 * unexpected names or lose the review state.
 */
@Composable
internal fun AliasBatchReviewScreen(
    transfers: List<RemoteTransfer>,
    aliasStore: TransferAliasStore,
    aliasScope: String,
    aliasRevision: Int,
    onAliasesChanged: () -> Unit,
    generation: Long = 0L,
    canCopy: () -> Boolean,
    onBack: () -> Unit
) {
    val current = canCopy
    val state = remember(aliasScope) { TransferNamesReviewState() }
    val coroutines = rememberCoroutineScope()
    val serverEnvironment = remember(aliasScope) {
        EnvironmentSnapshots.serverIdOfAliasScope(aliasScope)?.value
    }
    val pages = state.pages
    val (total, shown) = remember(transfers, pages.query, pages.page) {
        AliasReviewPlanner.page(transfers, pages.query, pages.page) { it.name }
    }
    val rows = remember(shown, serverEnvironment) {
        shown.map { TransferNameRow(it.hash, it.name, remoteTransferKey(serverEnvironment, it.hash)) }
    }
    val proposals = rememberNameProposals(rows, aliasStore, aliasScope, aliasRevision, AliasReviewPlanner::isV1Hash)
    val selected = state.selected
    val edits = state.edits
    val awaitingApproval = state.awaiting
    val undoAvailable = state.undoable
    val feedback = state.feedback
    val selectedCount = proposals?.count { selected[it.hash] == true } ?: 0
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(tr("alias_batch_review_screen.clean_up_queue_names", "Clean up queue names"), style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold)
            Text(tr("alias_batch_review_screen.review_identified_titles_and_filename_suggestions_in",
                "Review identified titles and filename suggestions in this client view. Chunks saves display names locally. No " +
                "torrent metadata, remote filename or seeding data changes."))
            OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("common.back_to_transfers", "Back to transfers"))
            }
        }
        if (undoAvailable.isNotEmpty()) {
            item {
                Card {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(tr("alias_batch_review_screen.saved_local_display_names",
                            "Saved {undoAvailableCount} local display names.",
                            undoAvailable.size),
                            fontWeight = FontWeight.Bold)
                        Text(tr("alias_batch_review_screen.undo_is_available_while_none_of_those",
                            "Undo is available while none of those names has since been edited."))
                        OutlinedButton(
                            onClick = {
                                state.undo(coroutines, aliasStore, aliasScope, current) { undone ->
                                    if (undone) onAliasesChanged()
                                    state.feedback = if (undone) tr("alias_batch_review_screen.restored_original_queue_labels_for_that_batch",
                                        "Restored original queue labels for that batch.")
                                        else tr("alias_batch_review_screen.some_names_have_changed_nothing_was_undone",
                                            "Some names have changed; nothing was undone. Review them individually.")
                                }
                            },
                            enabled = !state.working && current(),
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text(tr("alias_batch_review_screen.undo_last_batch", "Undo last batch")) }
                    }
                }
            }
        }
        if (feedback != null) item {
            Text(feedback.orEmpty(), style = MaterialTheme.typography.bodyMedium)
        }
        if (awaitingApproval.isNotEmpty()) {
            item {
                Card {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(tr("alias_batch_review_screen.confirm_display_names",
                            "Confirm {awaitingApprovalCount} display names",
                            awaitingApproval.size),
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.titleLarge)
                        Text(tr("alias_batch_review_screen.only_local_chunks_labels_will_change_no",
                            "Only local Chunks labels will change. No RPC requests or filesystem changes."))
                        ResponsiveActionGroup(maxColumns = 2) { place ->
                            OutlinedButton(onClick = { state.awaiting = emptyList() },
                                enabled = !state.working, modifier = place) {
                                Text(tr("common.back_to_editing", "Back to editing"))
                            }
                            Button(onClick = {
                                state.apply(coroutines, aliasStore, aliasScope, current, AliasReviewPlanner::isV1Hash) { saved, _ ->
                                    if (saved) onAliasesChanged()
                                    state.feedback = if (saved) tr("alias_batch_review_screen.names_saved_on_this_device",
                                        "Names saved on this device.")
                                        else tr("alias_batch_review_screen.no_names_were_changed_one_or_more",
                                            "No names were changed. One or more already have aliases or local saving failed. Refresh " +
                                            "the review.")
                                }
                            }, enabled = !state.working && current(), modifier = place) {
                                Text(tr("alias_batch_review_screen.apply_these_local_display_names", "Apply these local display names"))
                            }
                        }
                    }
                }
            }
            items(awaitingApproval, key = { "confirm-" + it.hash }) { write ->
                Card {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(tr("common.original", "Original: {originalName}", write.originalName),
                            style = MaterialTheme.typography.bodyMedium)
                        Text(tr("alias_batch_review_screen.display_as", "Display as: {alias}", write.alias), fontWeight = FontWeight.Bold)
                    }
                }
            }
        } else {
            item {
                pages.Controls(total, !state.working, state::clearDraft)
                Text(if (proposals == null) tr("common.preparing_suggestions", "Preparing suggestions…") else tr("alias_batch_review_screen.suggestions_ready_for_review",
                    "{proposalsCount} suggestions ready for review",
                    proposals.size))
                Text(tr("alias_batch_review_screen.existing_custom_names_and_filenames_without_a",
                    "Existing custom names and filenames without a safe suggestion are skipped. Nothing is selected or saved " +
                    "automatically."),
                    style = MaterialTheme.typography.bodySmall)
                if (!proposals.isNullOrEmpty()) {
                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        ResponsiveActionGroup(maxColumns = 2) { place ->
                            OutlinedButton(onClick = {
                                proposals.forEach { selected[it.hash] = true }
                                state.feedback = null
                            }, modifier = place) {
                                Text(tr("common.select_shown", "Select shown"))
                            }
                            OutlinedButton(onClick = {
                                selected.clear()
                                state.feedback = null
                            }, modifier = place) {
                                Text(tr("common.clear", "Clear"))
                            }
                        }
                    }
                    Button(
                        enabled = selectedCount > 0 && !state.working && current(),
                        onClick = {
                            state.prepare(proposals, AliasReviewPlanner::isV1Hash)
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                    ) { Text(tr("alias_batch_review_screen.review_selected_names", "Review {selectedCount} selected names", selectedCount)) }
                }
            }
            if (proposals?.isEmpty() == true) item {
                Text(tr("alias_batch_review_screen.no_eligible_names_on_this_page_existing",
                    "No eligible names on this page. Existing custom labels will never be overwritten."))
            }
            items(proposals.orEmpty(), key = { it.hash }) { item ->
                Card {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Checkbox("AliasBatchReviewScreen.1",
                                checked = selected[item.hash] == true,
                                onCheckedChange = { selected[item.hash] = it; state.feedback = null },
                                modifier = Modifier.semantics {
                                    contentDescription = tr("alias_batch_review_screen.select_proposed_display_name_for",
                                        "Select proposed display name for {originalName}",
                                        item.originalName)
                                }
                            )
                            Column(Modifier.weight(1f)) {
                                Text(item.originalName, fontWeight = FontWeight.Bold,
                                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                                Text(tr("alias_batch_review_screen.proposed", "Proposed: {edits}", (edits[item.hash] ?: item.suggestedName)),
                                    style = MaterialTheme.typography.bodyMedium)
                                Text(item.explanation,
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        val proposal = edits[item.hash] ?: item.suggestedName
                        NameProposalSelection(item, proposal, generation) {
                            current() && !state.working && state.awaiting.isEmpty() && (edits[item.hash] ?: item.suggestedName) == proposal
                        }
                        if (selected[item.hash] == true) {
                            for (suggestion in item.alternatives) {
                                OutlinedButton(
                                    onClick = { edits[item.hash] = suggestion.name },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                ) { Text(suggestion.name, maxLines = 2) }
                                Text(suggestion.explanation,
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            OutlinedTextField(
                                value = edits[item.hash] ?: item.suggestedName,
                                onValueChange = { edits[item.hash] = it },
                                label = { Text(tr("alias_batch_review_screen.display_name_for",
                                    "Display name for {originalName}",
                                    item.originalName)) },
                                maxLines = 3,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }
    }
}
