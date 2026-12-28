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
                status = if (saved) message else "The saved view could not be changed."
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
                    status = "${view.name} is ready to apply."
                } else {
                    status = "The saved view is unavailable."
                }
                catalog = withContext(Dispatchers.IO) { store.namedCatalog() }
            } finally {
                loading = false
            }
        }
    }

    val saved = catalog
    if (saved == null) {
        Text(if (loading) "Reading saved views…" else "Saved views are unavailable.",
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
            OutlinedButton(onClick = { clipboard.copy(report) }, modifier = place) { Text("Copy saved view settings") }
            OutlinedButton(onClick = { reviewedView = null }, modifier = place) { Text("Done reviewing view") }
        }
        return
    }
    LaunchedEffect(reviewed) {
        if (reviewed != null && reviewedView == reviewed) reviewedView = null
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val recent = saved.recent.filter { scopeAvailable(it.query.scope) }
        Text("Saved views", style = MaterialTheme.typography.labelLarge)
        // Pinned views come first; every other action on a view waits in its menu.
        saved.views.sortedByDescending { it.pinned }.forEach { view ->
            SavedViewRow(view, scopeAvailable(view.query.scope), enabled = !loading, onUse = { use(view) },
                onReview = { if (!loading && currentScopeAvailable(view.query.scope)) reviewedView = view },
                onPin = {
                    if (currentScopeAvailable(view.query.scope))
                        edit(if (view.pinned) "View unpinned." else "View pinned.") { store.setNamedPinned(view, !view.pinned) }
                },
                onRemove = { edit("View removed.") { store.removeNamed(view) } })
        }
        if (saved.views.size < CombinedViewPreferences.MAX_NAMED_VIEWS && scopeAvailable(query.scope)) {
            val duplicate = saved.views.any {
                scopeAvailable(it.query.scope) && it.name.equals(label.trim(), ignoreCase = true)
            }
            OutlinedTextField(
                value = label,
                onValueChange = { if (it.length <= CombinedViewPreferences.MAX_NAME_LENGTH) label = it },
                label = { Text("View name") },
                singleLine = true,
                enabled = !loading,
                isError = duplicate,
                supportingText = if (duplicate) ({ Text("A saved view already uses this name.") }) else null,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(onClick = {
                val proposedName = label
                if (currentScopeAvailable(query.scope)) {
                    edit("View saved.", clearName = true) { store.saveNamed(proposedName, query) }
                }
            },
                enabled = !loading && !duplicate && CombinedViewPreferences.validName(label.trim()),
                modifier = target) { Text("Save current view") }
        } else if (saved.views.size >= CombinedViewPreferences.MAX_NAMED_VIEWS) {
            Text("Remove a saved view before adding another.", style = MaterialTheme.typography.bodySmall)
        }
        if (saved.recent.isNotEmpty()) {
            Text("Recent views", style = MaterialTheme.typography.labelLarge)
            if (recent.isEmpty()) Text("Recent views are unavailable.", style = MaterialTheme.typography.bodySmall)
            ResponsiveActionGroup(maxColumns = 2) { place ->
                recent.forEach { view ->
                    OutlinedButton(onClick = { use(view) }, enabled = !loading, modifier = place) { Text("Reopen ${view.name}") }
                }
                TextButton(onClick = { edit("Recent views cleared.") { store.clearNamedRecents() } },
                    enabled = !loading, modifier = place) { Text("Clear recent views") }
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
    val name = if (available) view.name else "unavailable view"
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (available) OutlinedButton(onClick = onUse, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
            Text(if (view.pinned) "Use pinned $name" else "Use $name")
        } else Text("Saved view unavailable", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.size(48.dp)
                .semantics { contentDescription = "More for $name" }) { Text("⋮", style = MaterialTheme.typography.titleLarge) }
            DropdownMenu(open, onDismissRequest = { open = false }) {
                val item = Modifier.heightIn(min = 48.dp)
                if (available) {
                    DropdownMenuItem({ Text("Review $name") }, onClick = { open = false; onReview() }, modifier = item)
                    DropdownMenuItem({ Text((if (view.pinned) "Unpin " else "Pin ") + name) }, onClick = { open = false; onPin() }, modifier = item)
                }
                DropdownMenuItem({ Text("Remove $name") }, onClick = { open = false; onRemove() }, modifier = item)
            }
        }
    }
}

internal fun describeSavedTransferView(view: CombinedViewPreferences.Named): String {
    val scope = when (val selection = view.query.scope) {
        EnvironmentViewScope.All -> "All clients, including newly added clients"
        is EnvironmentViewScope.Only -> when (selection.ids.size) {
            0 -> "No clients"
            1 -> "1 selected client"
            else -> "${selection.ids.size} selected clients"
        }
    }
    val filter = view.query.filter.label()
    return listOf(view.name, scope, filter, describeDisplay(view.query), if (view.pinned) "Pinned" else "Unpinned")
        .joinToString("\n")
}
