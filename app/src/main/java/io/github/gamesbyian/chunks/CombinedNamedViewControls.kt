package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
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
    var open by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var label by remember { mutableStateOf("") }
    var catalog by remember { mutableStateOf<CombinedViewPreferences.NamedCatalog?>(null) }
    var reviewedView by remember { mutableStateOf<CombinedViewPreferences.Named?>(null) }
    val currentScopeAvailable by rememberUpdatedState(scopeAvailable)
    val currentOnUse by rememberUpdatedState(onUse)
    var status by remember { mutableStateOf<String?>(null) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    LaunchedEffect(open) {
        if (!open) return@LaunchedEffect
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
                    status = null
                } else {
                    status = "The saved view is unavailable."
                }
                catalog = withContext(Dispatchers.IO) { store.namedCatalog() }
            } finally {
                loading = false
            }
        }
    }

    OutlinedButton(onClick = { open = !open; reviewedView = null }, enabled = !loading, modifier = target) {
        Text(if (open) "Hide saved views" else "Saved views")
    }
    if (!open) return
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
            open && !loading && reviewedView == reviewed && currentScopeAvailable(reviewed.query.scope) &&
                store.namedViews()?.contains(reviewed) == true
        }
        BackHandler { reviewedView = null }
        SelectableInformation(clipboard) { Text(report) }
        OutlinedButton(onClick = { clipboard.copy(report) }, modifier = target) { Text("Copy saved view settings") }
        OutlinedButton(onClick = { reviewedView = null }, modifier = target) { Text("Done reviewing view") }
        return
    }
    LaunchedEffect(reviewed) {
        if (reviewed != null && reviewedView == reviewed) reviewedView = null
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Save the current client scope, filters, sorting and row display. Applying a view clears search.",
            style = MaterialTheme.typography.bodySmall)
        val pins = saved.views.filter { it.pinned && scopeAvailable(it.query.scope) }
        val recent = saved.recent.filter { scopeAvailable(it.query.scope) }
        if (pins.isNotEmpty()) {
            Text("Pinned views", style = MaterialTheme.typography.labelLarge)
            pins.forEach { view ->
                OutlinedButton(onClick = { use(view) }, enabled = !loading, modifier = target) {
                    Text("Use pinned ${view.name}")
                }
            }
        }
        if (saved.recent.isNotEmpty()) {
            Text("Recent views", style = MaterialTheme.typography.labelLarge)
            recent.forEach { view ->
                OutlinedButton(onClick = { use(view) }, enabled = !loading, modifier = target) {
                    Text("Reopen ${view.name}")
                }
            }
            if (recent.isEmpty()) Text("Recent views are unavailable.", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { edit("Recent views cleared.") { store.clearNamedRecents() } },
                enabled = !loading, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear recent views") }
        }
        if (saved.views.size < CombinedViewPreferences.MAX_NAMED_VIEWS && scopeAvailable(query.scope)) {
            OutlinedTextField(
                value = label,
                onValueChange = { if (it.length <= CombinedViewPreferences.MAX_NAME_LENGTH) label = it },
                label = { Text("View name") },
                singleLine = true,
                enabled = !loading,
                modifier = Modifier.fillMaxWidth()
            )
            val duplicate = saved.views.any {
                scopeAvailable(it.query.scope) && it.name.equals(label.trim(), ignoreCase = true)
            }
            if (duplicate) Text("A saved view already uses this name.", style = MaterialTheme.typography.bodySmall)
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
        saved.views.forEach { view ->
            if (scopeAvailable(view.query.scope)) {
                OutlinedButton(onClick = { use(view) }, enabled = !loading, modifier = target) {
                    Text("Use ${view.name}")
                }
                TextButton(onClick = {
                    if (!loading && currentScopeAvailable(view.query.scope)) reviewedView = view
                }, enabled = !loading, modifier = Modifier.heightIn(min = 48.dp)) { Text("Review ${view.name}") }
                val pinAction = if (view.pinned) "Unpin" else "Pin"
                TextButton(onClick = {
                    if (currentScopeAvailable(view.query.scope)) {
                        edit(if (view.pinned) "View unpinned." else "View pinned.") {
                            store.setNamedPinned(view, !view.pinned)
                        }
                    }
                }, enabled = !loading, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("$pinAction ${view.name}")
                }
                TextButton(onClick = { edit("View removed.") { store.removeNamed(view) } },
                    enabled = !loading, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove ${view.name}") }
            } else {
                Text("Saved view unavailable", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { edit("View removed.") { store.removeNamed(view) } },
                    enabled = !loading, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove unavailable view") }
            }
        }
        status?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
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
    val filter = when (view.query.filter) {
        UnifiedTransferFilter.ALL -> "All transfers"
        UnifiedTransferFilter.STARTED -> "Started"
        UnifiedTransferFilter.STOPPED -> "Stopped"
        UnifiedTransferFilter.COMPLETE -> "Complete"
        UnifiedTransferFilter.TRANSFERRING -> "Transferring"
        UnifiedTransferFilter.ATTENTION -> "Needs attention"
    }
    return listOf(view.name, scope, filter, describeDisplay(view.query), if (view.pinned) "Pinned" else "Unpinned")
        .joinToString("\n")
}
