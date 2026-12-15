package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientDownloadsEditor
import io.github.gamesbyian.chunks.rpc.DownloadsField
import io.github.gamesbyian.chunks.rpc.NativeDownloads
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The client's download defaults: folders shown read-only, switches changed one reviewed field at a time. */
@Composable
internal fun NativeDownloadsSettings(label: String, kind: String, editor: ClientDownloadsEditor, load: suspend () -> NativeDownloads?) {
    var refresh by remember(editor) { mutableIntStateOf(0) }
    var loading by remember(editor) { mutableStateOf(true) }
    var downloads by remember(editor) { mutableStateOf<NativeDownloads?>(null) }
    var editing by remember(editor) { mutableStateOf<DownloadsField?>(null) }
    var applying by remember(editor) { mutableStateOf(false) }
    var result by remember(editor) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(editor, refresh) {
        loading = true
        downloads = null
        try {
            downloads = withTimeoutOrNull(45_000) { load() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            downloads = null // The reply may contain private account information.
        } finally {
            loading = false
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("$kind · Downloads", style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> "Changing this client's download setting…"
            loading -> "Reading this client's download settings…"
            downloads != null -> "Download settings confirmed by this client."
            else -> "Could not confirm download settings for this client."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = downloads
        current?.let {
            CopyableClientSettingValues(editor, downloadsLines(it), "Copy download settings") {
                downloads === current && !loading && !applying
            }
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val field = editing
        if (current != null && !loading && !applying) {
            if (field == null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DownloadsField.entries.filter { ClientDownloadsEditor.valueOf(current, it) != null }.forEach { candidate ->
                        OutlinedButton(onClick = { result = null; editing = candidate },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Change ${downloadsFieldName(candidate)}") }
                    }
                }
            } else {
                val on = requireNotNull(ClientDownloadsEditor.valueOf(current, field))
                if (field == DownloadsField.QUEUE_NEW_FIRST) {
                    Text(if (on) "Stop putting new transfers first on $label?"
                        else "Put new transfers ahead of existing jobs on $label? This can delay older jobs.")
                    Text("This changes the client default for future additions. No existing job will be moved now.")
                } else Text("Turn ${downloadsFieldName(field)} ${if (on) "off" else "on"} on $label? This changes the client " +
                    "itself and applies to every transfer added to it later.")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        applying = true
                        scope.launch {
                            val outcome = try {
                                editor.apply(current, field, !on)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                SettingEditOutcome.Uncertain("The client's reply was lost; refresh before trying again")
                            }
                            result = downloadsOutcomeText(downloadsFieldName(field), outcome)
                            editing = null
                            applying = false
                            refresh++ // Every outcome is followed by a fresh read; nothing is re-sent.
                        }
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply change") }
                    OutlinedButton(onClick = { editing = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                }
            }
        }
        OutlinedButton(onClick = { loading = true; refresh++ }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh download settings") }
    }
}

internal fun downloadsLines(downloads: NativeDownloads): List<String> = buildList {
    downloads.defaultDirectory?.let { add("Default folder · $it (read-only here)") }
    downloads.incompleteDirectory?.let {
        add("Second folder · ${it.path}, ${if (it.enabled) "in use" else "not in use"} (read-only here)")
    }
    downloads.addPaused?.let {
        add("New transfers from other apps start ${if (it) "paused" else "immediately"}. Chunks Adds use the Start choice you review.")
    }
    downloads.preallocate?.let { add("Reserve disk space for whole transfers · ${if (it) "on" else "off"}") }
    downloads.queueNewFirst?.let { add("Put new transfers first in the queue · ${if (it) "on" else "off"}") }
    downloads.partialSuffix?.let { add("Mark unfinished files with a suffix · ${if (it) "on" else "off"}") }
}

private fun downloadsFieldName(field: DownloadsField) = when (field) {
    DownloadsField.ADD_PAUSED -> "paused start for new transfers"
    DownloadsField.PREALLOCATE -> "disk space reservation"
    DownloadsField.PARTIAL_SUFFIX -> "unfinished-file suffix"
    DownloadsField.QUEUE_NEW_FIRST -> "queue priority for new transfers"
}

private fun downloadsOutcomeText(name: String, outcome: SettingEditOutcome<NativeDownloads>): String = when (outcome) {
    is SettingEditOutcome.Verified -> "Changed: the client now reports the new $name setting."
    is SettingEditOutcome.Unchanged -> "No change sent: the client already reports that $name setting."
    is SettingEditOutcome.ChangedSinceReview ->
        "No change sent: the client's download settings changed since you reviewed them. Check the current values."
    is SettingEditOutcome.Refused -> "No change sent: ${outcome.reason.removeSuffix(".")}."
    is SettingEditOutcome.Pending ->
        "The client accepted the request but does not yet report exactly the new $name setting. Check before trying again."
    is SettingEditOutcome.Uncertain ->
        "Not confirmed: the client may have changed the $name setting. Check the current values before trying again."
}
