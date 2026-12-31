package io.github.gamesbyian.chunks

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferPrivacyVisibility
import io.github.gamesbyian.chunks.l10n.tr

/** Transfers only names from the current filtered view. No membership, IDs or rule text. */
@Composable
internal fun CollectionListExport(scope: String, registry: CollectionNameRegistry, names: List<String>,
                                  matches: List<String>) {
    if (scope.isBlank() || matches.isEmpty()) return
    val context = LocalContext.current
    val activity = LocalActivity.current
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val generation = remember(scope, names, matches, policy, TransferPrivacyRuntime.visibilityRevision) { Any() }
    var preview by remember(generation) { mutableStateOf<String?>(null) }
    var status by remember(generation) { mutableStateOf<String?>(null) }
    fun current() = policy == TransferPrivacyPolicyStore.revision &&
        foreground == TransferPrivacyRuntime.lifecycleRevision &&
        TransferPrivacyVisibility.current(context, activity, scope).mayShow && registry.names(scope) == names
    val button = Modifier.heightIn(min = 48.dp)
    val text = preview
    if (text == null) {
        OutlinedButton(onClick = {
            val list = matches.joinToString("\n")
            if (current() && CollectionNameRegistryRules.additions(emptyList(), list) == matches) {
                preview = list
                status = null
            } else status = tr("collection_list_export.could_not_confirm_these_names_reopen_the",
                "Could not confirm these names. Reopen the collection list.")
        }, modifier = button) { Text(tr("collection_list_export.review_copying_displayed_names",
            "Review copying {matchesCount} displayed names",
            matches.size)) }
    } else {
        Text(tr("collection_list_export.only_the_names_below_will_be_copied",
            "Only the names below will be copied. Paste them into Import collection names on the other client."))
        Text(text)
        val clipboard = rememberInformationClipboard(generation, sensitive = true) {
            preview == text && current()
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = {
                status = if (clipboard.copy(text)) tr("collection_list_export.collection_names_copied", "Collection names copied.") else tr("collection_list_export.could_not_copy_this_list",
                    "Could not copy this list.")
                preview = null
            }, modifier = place) { Text(tr("collection_list_export.copy_reviewed_names", "Copy reviewed names")) }
            OutlinedButton(onClick = { preview = null }, modifier = place) { Text(tr("collection_list_export.cancel_list_copy",
                "Cancel list copy")) }
        }
    }
    status?.let { Text(it) }
}
