package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.media.MediaManagerCheckResult
import io.github.gamesbyian.chunks.media.MediaManagerConnectionCheck
import io.github.gamesbyian.chunks.media.MediaManagerKind
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun MediaManagerConnectionPanel() {
    var manager by remember { mutableStateOf<MediaManagerKind?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MediaManagerKind.entries.forEach { kind ->
            OutlinedButton(onClick = { manager = kind }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Check a ${kind.title} connection")
            }
        }
    }
    manager?.let { MediaManagerCheckDialog(it) { manager = null } }
}

@Composable
private fun MediaManagerCheckDialog(kind: MediaManagerKind, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val adapter = remember(kind) { MediaManagerConnectionCheck(kind) }
    val name = kind.title
    var address by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf<MediaManagerCheckResult?>(null) }
    var page by remember(result) { mutableIntStateOf(0) }

    fun request(library: Boolean) {
        if (job != null || address.isBlank() || key.isBlank()) return
        val requestedAddress = address
        val requestedKey = key
        key = ""
        result = null
        val request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                result = if (library) adapter.readLibraryFolders(requestedAddress, requestedKey)
                    else adapter.read(requestedAddress, requestedKey)
            } finally { job = null }
        }
        job = request
        request.start()
    }

    fun dismiss() {
        job?.cancel()
        key = ""
        result = null
        close()
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) dismiss() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text("Check $name connection") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Read $name v${kind.major} over public HTTPS using a temporary API key.")
                OutlinedTextField(address, { if (it.length <= 2048) { address = it; result = null } },
                    label = { Text("$name HTTPS address") }, singleLine = true, enabled = job == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                OutlinedTextField(key, { if (it.length <= 128) { key = it; result = null } },
                    label = { Text("$name API key") }, singleLine = true, enabled = job == null,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
                OutlinedButton(onClick = { request(library = true) }, modifier = Modifier.heightIn(min = 48.dp),
                    enabled = job == null && address.isNotBlank() && key.isNotBlank()) { Text("Read configured library folders") }
                val checked = result
                if (checked != null) {
                    val viewedPage = page
                    val first = viewedPage * 8
                    val report = when (checked) {
                        is MediaManagerCheckResult.Checked -> listOf(
                            "$name ${checked.version}", "Authenticated version and health check",
                            "Notices · ${checked.notices}", "Warnings · ${checked.warnings}", "Errors · ${checked.errors}"
                        ).joinToString("\n")
                        is MediaManagerCheckResult.LibraryFolders -> buildList {
                            add("$name ${checked.version} library folders")
                            if (checked.rows.isEmpty()) add("The service reports no configured library folders.")
                            else {
                                val shown = checked.rows.drop(first).take(8)
                                add("Folders ${first + 1}–${first + shown.size} of ${checked.rows.size}")
                                shown.forEach { folder ->
                                    add(folder.path)
                                    add(when (folder.accessible) {
                                        true -> "The service reports access."
                                        false -> "The service reports this folder is inaccessible."
                                        null -> "The service did not report access."
                                    })
                                    add(folder.freeBytes?.let { "Free space reported · $it bytes" } ?: "Free space unavailable")
                                }
                            }
                        }.joinToString("\n")
                        is MediaManagerCheckResult.Refused -> checked.message(kind)
                    }
                    val clipboard = rememberInformationClipboard(checked to viewedPage, sensitive = true) {
                        result === checked && job == null && page == viewedPage
                    }
                    SelectableInformation(clipboard) {
                        Text(report, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    OutlinedButton(onClick = { clipboard.copy(report) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (checked is MediaManagerCheckResult.LibraryFolders) "Copy displayed library folders" else "Copy $name check")
                    }
                    if (checked is MediaManagerCheckResult.LibraryFolders && checked.rows.size > 8) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { page-- }, enabled = page > 0, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text("Previous folders")
                            }
                            OutlinedButton(onClick = { page++ }, enabled = first + 8 < checked.rows.size,
                                modifier = Modifier.heightIn(min = 48.dp)) { Text("Next folders") }
                        }
                    }
                }
                if (job != null) Text("Reading $name…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        },
        dismissButton = {
            OutlinedButton(onClick = ::dismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (job == null) "Close" else "Cancel check")
            }
        },
        confirmButton = {
            OutlinedButton(onClick = { request(library = false) }, enabled = job == null && address.isNotBlank() && key.isNotBlank(),
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Read version and health") }
        }
    )
}
