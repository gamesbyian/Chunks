package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun CombinedNamedViewControls(
    query: UnifiedTransferQuery,
    scopeAvailable: (EnvironmentViewScope) -> Boolean,
    onUse: (UnifiedTransferQuery) -> Unit
) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { CombinedViewPreferences(context) }
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var label by remember { mutableStateOf("") }
    var catalog by remember { mutableStateOf<CombinedViewPreferences.NamedCatalog?>(null) }
    var reviewedView by remember { mutableStateOf<CombinedViewPreferences.Named?>(null) }
    val currentScopeAvailable by rememberUpdatedState(scopeAvailable)
    val currentOnUse by rememberUpdatedState(onUse)
    var status by remember { mutableStateOf<String?>(null) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    LaunchedEffect(Unit) {
        loading = true
        catalog = withContext(Dispatchers.IO) { store.namedCatalog() }
        loading = false
    }

    fun edit(message: String, clearName: Boolean = false, operation: () -> Boolean) {
        if (loading) return
        loading = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { operation() }
                catalog = withContext(Dispatchers.IO) { store.namedCatalog() }
                status = if (saved) message else tr("combined_named_view_controls.the_saved_view_could_not_be_changed",
                    "The saved view could not be changed.")
                if (saved && clearName) label = ""
            } finally {
                loading = false
            }
        }
    }

    fun use(view: CombinedViewPreferences.Named) {
        if (loading || !currentScopeAvailable(view.query.scope)) return
        loading = true
        scope.launch {
            try {
                val recorded = withContext(Dispatchers.IO) { store.recordNamedUse(view) }
                if (recorded && currentScopeAvailable(view.query.scope)) {
                    currentOnUse(view.query)
                    status = tr("combined_named_view_controls.this_view_is_ready_to_apply", "This view is ready to apply.")
                } else {
                    status = tr("combined_named_view_controls.the_saved_view_is_unavailable", "The saved view is unavailable.")
                }
                catalog = withContext(Dispatchers.IO) { store.namedCatalog() }
            } finally {
                loading = false
            }
        }
    }

    val saved = catalog
    if (saved == null) {
        Text(if (loading) tr("combined_named_view_controls.reading_saved_views", "Reading saved views…") else tr("combined_named_view_controls.saved_views_are_unavailable",
            "Saved views are unavailable."),
            style = MaterialTheme.typography.bodySmall)
        return
    }
    val reviewed = reviewedView
    if (reviewed != null && reviewed in saved.views && scopeAvailable(reviewed.query.scope)) {
        val report = describeSavedTransferView(reviewed)
        val clipboard = rememberInformationClipboard(reviewed, sensitive = true) {
            !loading && reviewedView == reviewed && currentScopeAvailable(reviewed.query.scope) &&
                store.namedViews()?.contains(reviewed) == true
        }
        BackHandler { reviewedView = null }
        SelectableInformation(clipboard) { Text(report) }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { clipboard.copy(report) }, modifier = place) { Text(tr("combined_named_view_controls.copy_saved_view_settings",
                "Copy saved view settings")) }
            OutlinedButton(onClick = { reviewedView = null }, modifier = place) { Text(tr("combined_named_view_controls.done_reviewing_view",
                "Done reviewing view")) }
        }
        return
    }
    LaunchedEffect(reviewed) {
        if (reviewed != null && reviewedView == reviewed) reviewedView = null
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val recent = saved.recent.filter { scopeAvailable(it.query.scope) }
        Text(tr("combined_named_view_controls.saved_views", "Saved views"), style = MaterialTheme.typography.labelLarge)
        // Pinned views come first; every other action on a view waits in its menu.
        saved.views.sortedByDescending { it.pinned }.forEach { view ->
            SavedViewRow(view, scopeAvailable(view.query.scope), enabled = !loading, onUse = { use(view) },
                onReview = { if (!loading && currentScopeAvailable(view.query.scope)) reviewedView = view },
                onPin = {
                    if (currentScopeAvailable(view.query.scope))
                        edit(if (view.pinned) tr("combined_named_view_controls.view_unpinned", "View unpinned.") else tr("combined_named_view_controls.view_pinned", "View pinned.")) { store.setNamedPinned(view, !view.pinned) }
                },
                onRemove = { edit(tr("combined_named_view_controls.view_removed", "View removed.")) { store.removeNamed(view) } })
        }
        if (saved.views.size < CombinedViewPreferences.MAX_NAMED_VIEWS && scopeAvailable(query.scope)) {
            val duplicate = saved.views.any {
                scopeAvailable(it.query.scope) && it.name.equals(label.trim(), ignoreCase = true)
            }
            OutlinedTextField(
                value = label,
                onValueChange = { if (it.length <= CombinedViewPreferences.MAX_NAME_LENGTH) label = it },
                label = { Text(tr("combined_named_view_controls.view_name", "View name")) },
                singleLine = true,
                enabled = !loading,
                isError = duplicate,
                supportingText = if (duplicate) ({ Text(tr("combined_named_view_controls.a_saved_view_already_uses_this_name",
                    "A saved view already uses this name.")) }) else null,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(onClick = {
                val proposedName = label
                if (currentScopeAvailable(query.scope)) {
                    edit(tr("combined_named_view_controls.view_saved", "View saved."), clearName = true) { store.saveNamed(proposedName, query) }
                }
            },
                enabled = !loading && !duplicate && CombinedViewPreferences.validName(label.trim()),
                modifier = target) { Text(tr("combined_named_view_controls.save_current_view", "Save current view")) }
        } else if (saved.views.size >= CombinedViewPreferences.MAX_NAMED_VIEWS) {
            Text(tr("combined_named_view_controls.remove_a_saved_view_before_adding_another", "Remove a saved view before adding another."), style = MaterialTheme.typography.bodySmall)
        }
        if (saved.recent.isNotEmpty()) {
            Text(tr("combined_named_view_controls.recent_views", "Recent views"), style = MaterialTheme.typography.labelLarge)
            if (recent.isEmpty()) Text(tr("combined_named_view_controls.recent_views_are_unavailable", "Recent views are unavailable."), style = MaterialTheme.typography.bodySmall)
            ResponsiveActionGroup(maxColumns = 2) { place ->
                recent.forEach { view ->
                    OutlinedButton(onClick = { use(view) }, enabled = !loading, modifier = place) { Text(tr("combined_named_view_controls.reopen",
                        "Reopen {viewName}",
                        view.name)) }
                }
                TextButton(onClick = { edit(tr("combined_named_view_controls.recent_views_cleared", "Recent views cleared.")) { store.clearNamedRecents() } },
                    enabled = !loading, modifier = place) { Text(tr("combined_named_view_controls.clear_recent_views", "Clear recent views")) }
            }
        }
        status?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

@Composable
private fun SavedViewRow(view: CombinedViewPreferences.Named, available: Boolean, enabled: Boolean, onUse: () -> Unit,
                         onReview: () -> Unit, onPin: () -> Unit, onRemove: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    // An unavailable view belongs to a client that is locked or gone, so its name stays private.
    val name = if (available) view.name else tr("combined_named_view_controls.unavailable_view", "unavailable view")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (available) OutlinedButton(onClick = onUse, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
            Text(if (view.pinned) tr("combined_named_view_controls.use_pinned", "Use pinned {name}", name) else tr("combined_named_view_controls.use", "Use {name}", name))
        } else Text(tr("combined_named_view_controls.saved_view_unavailable", "Saved view unavailable"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.size(48.dp)
                .semantics { contentDescription = tr("combined_named_view_controls.more_for", "More for {name}", name) }) { Text("⋮", style = MaterialTheme.typography.titleLarge) }
            DropdownMenu(open, onDismissRequest = { open = false }) {
                val item = Modifier.heightIn(min = 48.dp)
                if (available) {
                    DropdownMenuItem({ Text(tr("combined_named_view_controls.review", "Review {name}", name)) }, onClick = { open = false; onReview() }, modifier = item)
                    DropdownMenuItem({ Text((if (view.pinned) tr("combined_named_view_controls.unpin", "Unpin ") else tr("combined_named_view_controls.pin", "Pin ")) + name) }, onClick = { open = false; onPin() }, modifier = item)
                }
                DropdownMenuItem({ Text(tr("combined_named_view_controls.remove", "Remove {name}", name)) }, onClick = { open = false; onRemove() }, modifier = item)
            }
        }
    }
}

internal fun describeSavedTransferView(view: CombinedViewPreferences.Named): String {
    val scope = when (val selection = view.query.scope) {
        EnvironmentViewScope.All -> tr("combined_named_view_controls.all_clients_including_newly_added_clients",
            "All clients, including newly added clients")
        is EnvironmentViewScope.Only -> when (selection.ids.size) {
            0 -> tr("combined_named_view_controls.no_clients", "No clients")
            1 -> tr("combined_named_view_controls.1_selected_client", "1 selected client")
            else -> tr("combined_named_view_controls.selected_clients", "{idsCount} selected clients", selection.ids.size)
        }
    }
    val filter = view.query.filter.label()
    return listOf(view.name, scope, filter, describeDisplay(view.query), if (view.pinned) tr("combined_named_view_controls.pinned",
        "Pinned") else tr("combined_named_view_controls.unpinned",
        "Unpinned"))
        .joinToString("\n")
}
