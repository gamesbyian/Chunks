package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Collection names exist even with no loaded member transfers. Creating or
 * forgetting a name changes only local metadata, never torrent membership or
 * a physical Place. No classification suggestion is ever auto-accepted.
 */
@Composable
internal fun CollectionNameManager(
    scope: String,
    registry: CollectionNameRegistry,
    registeredNames: List<String>,
    createActionModifier: Modifier = Modifier,
    onNamesChanged: (List<String>) -> Unit
) {
    var draft by remember(scope) { mutableStateOf("") }
    var note by remember(scope) { mutableStateOf<String?>(null) }
    var managing by remember(scope) { mutableStateOf(false) }
    var filter by remember(scope) { mutableStateOf("") }
    var pendingForget by remember(scope) { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("collection_name_manager.create_a_collection_even_before_it_has",
            "Create a Collection even before it has any transfers. Saved names stay on this device and are scoped to this " +
            "engine/account."),
            style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it; note = null },
            label = { Text(tr("collection_name_manager.new_collection_name", "New collection name")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("new-collection-name")
        )
        OutlinedButton(
            onClick = {
                if (registry.create(scope, draft)) {
                    onNamesChanged(registry.names(scope))
                    draft = ""
                    note = tr("collection_name_manager.collection_saved_no_transfers_were_assigned_or",
                        "Collection saved. No transfers were assigned or moved.")
                } else note = tr("collection_name_manager.collection_name_could_not_be_saved_nothing",
                    "Collection name could not be saved. Nothing changed.")
            },
            enabled = scope.isNotBlank() &&
                CollectionNameRegistryRules.add(registeredNames, draft) != null &&
                draft.isNotBlank(),
            modifier = createActionModifier.fillMaxWidth().heightIn(min = 48.dp)
        ) { GlyphLabel(R.drawable.chunks_glyph_collection, tr("collection_name_manager.create_empty_collection", "Create empty collection")) }
        if (note != null) Text(requireNotNull(note), style = MaterialTheme.typography.bodySmall)
        CollectionListImport(scope, registry, registeredNames, onNamesChanged)
        if (registeredNames.isNotEmpty()) {
            OutlinedButton(onClick = {
                managing = !managing
                pendingForget = null
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (managing) tr("collection_name_manager.close_name_management", "Close name management") else tr("collection_name_manager.manage_saved_names", "Manage saved names"))
            }
            if (managing) {
                Text(tr("collection_name_manager.forgetting_a_saved_name_never_removes_existing",
                    "Forgetting a saved name never removes existing transfer memberships or their files."),
                    style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(filter, { filter = it; pendingForget = null },
                    label = { Text(tr("collection_name_manager.find_saved_names", "Find saved names")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                val matches = registeredNames.filter { it.contains(filter.trim(), ignoreCase = true) }
                Text(tr("collection_name_manager.showing_of_saved_names",
                    "Showing {matchesCount} of {registeredNamesCount} saved names",
                    matches.size, registeredNames.size))
                CollectionListExport(scope, registry, registeredNames, matches)
                matches.forEach { name ->
                    if (pendingForget == name) {
                        Text(tr("collection_name_manager.forget_the_reusable_name_transfers_already_assigned",
                            "Forget the reusable name \"{name}\"? Transfers already assigned remain unchanged.",
                            name))
                        OutlinedButton(onClick = {
                            if (registry.forget(scope, name)) {
                                onNamesChanged(registry.names(scope))
                                note = tr("collection_name_manager.saved_name_forgotten_existing_transfer_memberships_are",
                                    "Saved name forgotten. Existing transfer memberships are unchanged.")
                                pendingForget = null
                            } else note = tr("collection_name_manager.could_not_forget_that_name", "Could not forget that name.")
                        }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(tr("collection_name_manager.confirm_forget", "Confirm forget {name}", name))
                        }
                        OutlinedButton(onClick = { pendingForget = null },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(tr("collection_name_manager.cancel_forget", "Cancel forget"))
                        }
                    } else {
                        OutlinedButton(onClick = { pendingForget = name },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(tr("collection_name_manager.forget_saved_name", "Forget saved name {name}", name))
                        }
                    }
                }
            }
        }
    }
}
