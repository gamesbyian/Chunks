package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.AliasReviewProposal
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.l10n.tr

/** A modal keeps selection gestures separate from batch checkboxes, editing and confirmation. */
@Composable
internal fun NameProposalSelection(item: AliasReviewProposal, proposed: String, generation: Long, current: () -> Boolean) {
    val aliases = TransferAliasStore.revision
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val enabled = current()
    var open by remember(item, proposed, aliases, policy, visibility, enabled, generation) { mutableStateOf(false) }
    fun allowed() = aliases == TransferAliasStore.revision && policy == TransferPrivacyPolicyStore.revision &&
        foreground == TransferPrivacyRuntime.lifecycleRevision && visibility == TransferPrivacyRuntime.visibilityRevision &&
        current()
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ if (allowed()) open = true }, button, enabled = allowed()) { Text(tr("name_proposal_selection.select_name_text",
        "Select name text")) }
    if (!open || !allowed()) return
    val original = remember { current }
    if (!original()) return
    val clipboard = rememberInformationClipboard(item to proposed, sensitive = true) { open && original() && allowed() }
    ReviewableAlertDialog(onDismissRequest = { open = false }, title = { Text(tr("name_proposal_selection.display_name_review",
        "Display name review")) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(tr("name_proposal_selection.copying_puts_text_on_the_system_clipboard",
                "Copying puts text on the system clipboard. Other apps or synced devices may see it."))
            SelectableInformation(clipboard) { Text(item.originalName) }
            OutlinedButton({ clipboard.copy(item.originalName) }, button) { Text(tr("name_proposal_selection.copy_original_name",
                "Copy original name")) }
            SelectableInformation(clipboard) { Text(proposed) }
            OutlinedButton({ clipboard.copy(proposed) }, button, enabled = proposed.isNotEmpty()) {
                Text(tr("name_proposal_selection.copy_proposed_name", "Copy proposed name"))
            }
            SelectableInformation(clipboard) { Text(item.explanation) }
            item.alternatives.forEachIndexed { index, option ->
                SelectableInformation(clipboard) { Text(option.name + "\n" + option.explanation) }
                OutlinedButton({ clipboard.copy(option.name) }, button) { Text(tr("name_proposal_selection.copy_alternative",
                    "Copy alternative {index}",
                    index + 1)) }
            }
        }
    }, confirmButton = {
        OutlinedButton({ open = false }, button) { Text(tr("common.done_selecting", "Done selecting")) }
    })
}
