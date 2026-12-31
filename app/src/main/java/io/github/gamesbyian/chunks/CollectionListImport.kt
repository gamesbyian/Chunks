package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun CollectionListImport(scope: String, registry: CollectionNameRegistry, names: List<String>,
                                  changed: (List<String>) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val jobs = rememberCoroutineScope()
    val latestScope by rememberUpdatedState(scope)
    val latestNames by rememberUpdatedState(names)
    var expanded by remember(scope) { mutableStateOf(false) }
    var input by remember(scope) { mutableStateOf("") }
    var reviewed by remember(scope, names) { mutableStateOf<List<String>?>(null) }
    var busy by remember(scope) { mutableStateOf(false) }
    var message by remember(scope) { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    OutlinedButton(onClick = {
        expanded = !expanded
        input = ""
        reviewed = null
        message = null
    }, enabled = !busy, modifier = button) {
        GlyphLabel(R.drawable.chunks_glyph_restore, if (expanded) tr("collection_list_import.close_list_import", "Close list import") else tr("collection_list_import.import_collection_names",
            "Import collection names"))
    }
    if (!expanded) return
    Text(tr("collection_list_import.paste_one_name_per_line_for_this",
        "Paste one name per line for this client. Existing names and duplicates are skipped. No rules or memberships change."))
    OutlinedTextField(input, {
        input = it
        reviewed = null
        message = null
    }, enabled = !busy, minLines = 3, maxLines = 6, label = { Text(tr("common.collection_names", "Collection names")) },
        modifier = Modifier.fillMaxWidth())
    val additions = reviewed
    if (additions == null) {
        OutlinedButton(onClick = {
            val result = CollectionNameRegistryRules.additions(names, input)
            message = when {
                result == null -> tr("collection_list_import.check_each_name_and_the_limit_of",
                    "Check each name and the limit of 256 saved names. Nothing imported.")
                result.isEmpty() -> tr("collection_list_import.no_new_names_found", "No new names found.")
                else -> null
            }
            reviewed = result?.takeIf { it.isNotEmpty() }
        }, enabled = input.isNotBlank() && !busy, modifier = button) { Text(tr("collection_list_import.review_new_names",
            "Review new names")) }
    } else {
        Text(additions.joinToString("\n"))
        OutlinedButton(onClick = {
            if (busy) return@OutlinedButton
            busy = true
            jobs.launch {
                try {
                    val saved = withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        registry.importNames(scope, names, additions) {
                            job.isActive && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                latestScope == scope && latestNames == names && reviewed === additions
                        }
                    }
                    if (latestScope == scope && latestNames == names) {
                        if (saved) {
                            changed(CollectionMembershipRules.ordered(names + additions))
                            input = ""
                        }
                        message = if (saved) tr("collection_list_import.saved_new_names",
                            "Saved {additionsCount} new names.",
                            additions.size)
                            else tr("collection_list_import.could_not_confirm_the_import_reopen_the",
                                "Could not confirm the import. Reopen the list before trying again.")
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    message = tr("collection_list_import.could_not_confirm_the_import_reopen_the",
                        "Could not confirm the import. Reopen the list before trying again.")
                } finally {
                    reviewed = null
                    busy = false
                }
            }
        }, enabled = !busy, modifier = button) { Text(tr("collection_list_import.save_new_names",
            "Save {additionsCount} new names",
            additions.size)) }
    }
    message?.let { Text(it) }
}
