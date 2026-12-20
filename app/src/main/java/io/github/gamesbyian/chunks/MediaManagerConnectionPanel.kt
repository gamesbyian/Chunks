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
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.media.MediaManagerImport
import io.github.gamesbyian.chunks.media.MediaManagerKind
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun MediaManagerConnectionPanel() {
    var manager by remember { mutableStateOf<MediaManagerKind?>(null) }
    var importer by remember { mutableStateOf<MediaManagerKind?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MediaManagerKind.entries.forEach { kind ->
            OutlinedButton(onClick = { manager = kind }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Check a ${kind.title} connection")
            }
        }
        MediaManagerKind.entries.forEach { kind ->
            OutlinedButton(onClick = { importer = kind }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Ask ${kind.title} to import a completed download")
            }
        }
        MediaCompletionHandoffSection()
    }
    manager?.let { MediaManagerCheckDialog(it) { manager = null } }
    importer?.let { MediaManagerImportDialog(it, initialPath = "", infoHash = null) { importer = null } }
}

/**
 * F12.08 from Details: a complete remote transfer suggests its own payload path (the folder the
 * client reports plus the torrent name) and its hash. The suggestion is editable; nothing is sent
 * until the person reviews it and presses Send in the same dialog.
 */
@Composable
internal fun MediaManagerDetailsHandoff(reportedFolder: String, torrentName: String, infoHash: String?) {
    var importer by remember { mutableStateOf<MediaManagerKind?>(null) }
    val suggestion = remember(reportedFolder, torrentName) { mediaManagerPathSuggestion(reportedFolder, torrentName) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MediaManagerKind.entries.forEach { kind ->
            OutlinedButton(onClick = { importer = kind }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Ask ${kind.title} to import this download")
            }
        }
        Text("The suggested folder joins the folder this client reports with the torrent name. " +
            "Check it matches the path the media manager sees before sending.",
            style = MaterialTheme.typography.bodySmall)
    }
    importer?.let { MediaManagerImportDialog(it, initialPath = suggestion, infoHash = infoHash) { importer = null } }
}

/** Reported folder plus one plain torrent-name segment, unless the folder already ends with it. */
internal fun mediaManagerPathSuggestion(reportedFolder: String, torrentName: String): String {
    val folder = reportedFolder.trim()
    val windows = Regex("^[A-Za-z]:\\\\").containsMatchIn(folder) || folder.startsWith("\\\\")
    val separator = if (windows) '\\' else '/'
    val trimmed = folder.trimEnd('/', '\\')
    val name = torrentName.takeIf {
        it.isNotBlank() && it != "." && it != ".." && it.none { c -> c == '/' || c == '\\' || c.isISOControl() }
    } ?: return folder
    return if (trimmed.substringAfterLast(separator) == name) trimmed else trimmed + separator + name
}

/**
 * F12.08: the person asks one media manager to scan one completed folder, copying
 * (never moving) what it imports. The API key is used for this request only.
 */
@Composable
internal fun MediaManagerImportDialog(kind: MediaManagerKind, initialPath: String, infoHash: String?, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val adapter = remember(kind) {
        MediaManagerImport(kind, receipts = MediaManagerImport.Receipts.forApp(appContext))
    }
    val name = kind.title
    var address by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var path by remember { mutableStateOf(initialPath) }
    var job by remember { mutableStateOf<Job?>(null) }
    var outcome by remember { mutableStateOf<MediaManagerImport.Outcome?>(null) }

    fun run(check: Boolean) {
        if (job != null || address.isBlank() || key.isBlank() || path.isBlank()) return
        val requested = Triple(address, key, path)
        key = ""
        outcome = null
        val request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                outcome = if (check) adapter.check(requested.first, requested.second, requested.third)
                    else adapter.request(requested.first, requested.second, requested.third, infoHash)
            } finally { job = null }
        }
        job = request
        request.start()
    }

    fun dismiss() {
        // Cancelling after the request left the device is reported as uncertain by the
        // adapter's receipt; it is never sent again from this dialog.
        job?.cancel()
        key = ""
        close()
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) dismiss() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text("Ask $name to import") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("$name scans one completed download folder and copies what it imports. " +
                    "Chunks sends one request and never moves or deletes the seeding files. " +
                    "Enter the folder exactly as $name sees it.")
                Text("If the reply is lost, you can check for a matching scan. Without a confirmed command ID, Chunks keeps another request for this folder blocked.")
                OutlinedTextField(address, { if (it.length <= 2048) { address = it; outcome = null } },
                    label = { Text("$name HTTPS address") }, singleLine = true, enabled = job == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                OutlinedTextField(key, { if (it.length <= 128) { key = it; outcome = null } },
                    label = { Text("$name API key") }, singleLine = true, enabled = job == null,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
                OutlinedTextField(path, { if (it.length <= 4096) { path = it; outcome = null } },
                    label = { Text("Completed folder as $name sees it") }, singleLine = true, enabled = job == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                OutlinedButton(onClick = { run(check = true) }, modifier = Modifier.heightIn(min = 48.dp),
                    enabled = job == null && address.isNotBlank() && key.isNotBlank() && path.isNotBlank()) {
                    Text("Check the earlier request")
                }
                outcome?.let { observed ->
                    val report = mediaManagerImportReport(name, observed)
                    val clipboard = rememberInformationClipboard(observed, sensitive = true) { outcome === observed && job == null }
                    SelectableInformation(clipboard) {
                        Text(report, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    OutlinedButton(onClick = { clipboard.copy(report) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Copy $name import result")
                    }
                }
                if (job != null) Text("Waiting for $name…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        },
        dismissButton = {
            OutlinedButton(onClick = ::dismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (job == null) "Close" else "Stop waiting")
            }
        },
        confirmButton = {
            OutlinedButton(onClick = { run(check = false) },
                enabled = job == null && address.isNotBlank() && key.isNotBlank() && path.isNotBlank(),
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Send one import request") }
        }
    )
}

internal fun mediaManagerImportReport(name: String, outcome: MediaManagerImport.Outcome): String = when (outcome) {
    is MediaManagerImport.Outcome.Refused -> outcome.reason + " Nothing was queued."
    MediaManagerImport.Outcome.Uncertain ->
        "$name may have received the request, but Chunks could not confirm it. It will not be sent again. " +
            "Use Check the earlier request."
    is MediaManagerImport.Outcome.Candidate ->
        "$name command ${outcome.commandId} is a Copy scan for this folder (status: ${outcome.state.name.lowercase()}). " +
            "It may be an earlier scan. Chunks cannot confirm which request it belongs to and will not resend."
    is MediaManagerImport.Outcome.AlreadyRequested ->
        "An import request for this folder was already recorded on this device" +
            (outcome.commandId?.let { " ($name command $it)" } ?: "") + ". Use Check the earlier request; nothing was sent."
    is MediaManagerImport.Outcome.Observed -> buildString {
        append("$name command ${outcome.commandId}: ")
        append(when (outcome.state) {
            MediaManagerImport.CommandState.QUEUED -> "queued, still waiting."
            MediaManagerImport.CommandState.STARTED -> "scanning, still running."
            MediaManagerImport.CommandState.COMPLETED -> "the scan finished."
            MediaManagerImport.CommandState.FAILED -> "the scan failed. You can send a new request."
            MediaManagerImport.CommandState.ABORTED -> "the scan was aborted. You can send a new request."
            MediaManagerImport.CommandState.CANCELLED -> "the scan was cancelled. You can send a new request."
            MediaManagerImport.CommandState.UNKNOWN -> "state not recognised."
        })
        outcome.message?.let { append(" $name reports: $it") }
        append(" Chunks did not check which files $name imported.")
    }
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
