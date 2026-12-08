package io.github.gamesbyian.chunks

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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CombinedNamedViewControls(query: UnifiedTransferQuery, onUse: (UnifiedTransferQuery) -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { CombinedViewPreferences(context) }
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var label by remember { mutableStateOf("") }
    var views by remember { mutableStateOf<List<CombinedViewPreferences.Named>?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    LaunchedEffect(open) {
        if (!open) return@LaunchedEffect
        loading = true
        views = withContext(Dispatchers.IO) { store.namedViews() }
        loading = false
    }

    fun edit(message: String, operation: () -> Boolean) {
        if (loading) return
        loading = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { operation() }
                views = withContext(Dispatchers.IO) { store.namedViews() }
                status = if (saved) message else "The saved view could not be changed."
                if (saved) label = ""
            } finally {
                loading = false
            }
        }
    }

    OutlinedButton(onClick = { open = !open }, enabled = !loading, modifier = target) {
        Text(if (open) "Hide saved views" else "Saved views")
    }
    if (!open) return
    val saved = views
    if (saved == null) {
        Text(if (loading) "Reading saved views…" else "Saved views are unavailable.",
            style = MaterialTheme.typography.bodySmall)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Save the current client scope, filters, sorting and row display. Applying a view clears search.",
            style = MaterialTheme.typography.bodySmall)
        if (saved.size < CombinedViewPreferences.MAX_NAMED_VIEWS) {
            OutlinedTextField(
                value = label,
                onValueChange = { if (it.length <= CombinedViewPreferences.MAX_NAME_LENGTH) label = it },
                label = { Text("View name") },
                singleLine = true,
                enabled = !loading,
                modifier = Modifier.fillMaxWidth()
            )
            val duplicate = saved.any { it.name.equals(label.trim(), ignoreCase = true) }
            if (duplicate) Text("A saved view already uses this name.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { edit("View saved.") { store.saveNamed(label, query) } },
                enabled = !loading && !duplicate && CombinedViewPreferences.validName(label.trim()),
                modifier = target) { Text("Save current view") }
        } else {
            Text("Remove a saved view before adding another.", style = MaterialTheme.typography.bodySmall)
        }
        saved.forEach { view ->
            OutlinedButton(onClick = { onUse(view.query) }, enabled = !loading, modifier = target) {
                Text("Use ${view.name}")
            }
            TextButton(onClick = { edit("View removed.") { store.removeNamed(view) } },
                enabled = !loading, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove ${view.name}") }
        }
        status?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}
