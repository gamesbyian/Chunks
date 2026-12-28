package io.github.gamesbyian.chunks

import android.app.Activity
import android.content.ContextWrapper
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

/** Transfers only names from the current filtered view. No membership, IDs or rule text. */
@Composable
internal fun CollectionListExport(scope: String, registry: CollectionNameRegistry, names: List<String>,
                                  matches: List<String>) {
    if (scope.isBlank() || matches.isEmpty()) return
    val context = LocalContext.current
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext?.takeIf { base -> base !== it } }
            .filterIsInstance<Activity>().firstOrNull()
    }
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
            } else status = "Could not confirm these names. Reopen the collection list."
        }, modifier = button) { Text("Review copying ${matches.size} displayed names") }
    } else {
        Text("Only the names below will be copied. Paste them into Import collection names on the other client.")
        Text(text)
        val clipboard = rememberInformationClipboard(generation, sensitive = true) {
            preview == text && current()
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = {
                status = if (clipboard.copy(text)) "Collection names copied." else "Could not copy this list."
                preview = null
            }, modifier = place) { Text("Copy reviewed names") }
            OutlinedButton(onClick = { preview = null }, modifier = place) { Text("Cancel list copy") }
        }
    }
    status?.let { Text(it) }
}
