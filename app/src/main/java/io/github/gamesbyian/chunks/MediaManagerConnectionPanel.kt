package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.gamesbyian.chunks.media.MediaManagerCheckResult
import io.github.gamesbyian.chunks.media.MediaManagerConnectionCheck
import io.github.gamesbyian.chunks.media.MediaManagerImport
import io.github.gamesbyian.chunks.media.MediaManagerKind
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.produceState
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun MediaManagerConnectionPanel() {
    var manager by remember { mutableStateOf<MediaManagerKind?>(null) }
    var importer by remember { mutableStateOf<MediaManagerKind?>(null) }
    var changing by remember { mutableStateOf<MediaManagerKind?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    val setups = rememberMediaManagerSetups(revision)
    val confirm = rememberSensitiveActionGate()
    ToolGroup(tr("media_manager_connection_panel.sonarr_and_radarr", "Sonarr and Radarr")) {
        Text(tr("media_manager_connection_panel.they_import_finished_downloads_by_themselves_from",
            "They import finished downloads by themselves from the category they watch on your torrent client. Set one up here to " +
            "pick that category when you add, or to ask for an import by hand."), style = MaterialTheme.typography.bodySmall)
        setups.orEmpty().forEach { (kind, setup) -> Text(mediaManagerSetupLine(kind, setup)) }
        ResponsiveActionGroup(maxColumns = 2) { cell ->
            MediaManagerKind.entries.forEach { kind ->
                val known = setups?.containsKey(kind) == true
                OutlinedButton(onClick = { if (known) confirm(tr("media_manager_connection_panel.change_a_saved_media_manager",
                    "Change a saved media manager")) { changing = kind } else changing = kind },
                    enabled = setups != null, modifier = cell) { Text(if (known) tr("media_manager_connection_panel.change",
                        "Change {kindTitle}",
                        kind.title) else tr("media_manager_connection_panel.set_up",
                        "Set up {kindTitle}",
                        kind.title)) }
            }
            MediaManagerKind.entries.forEach { kind ->
                OutlinedButton(onClick = { manager = kind }, modifier = cell) { GlyphLabel(R.drawable.chunks_glyph_scan, tr("media_manager_connection_panel.check",
                    "Check {kindTitle}",
                    kind.title)) }
            }
            MediaManagerKind.entries.forEach { kind ->
                OutlinedButton(onClick = { importer = kind }, modifier = cell) { GlyphLabel(R.drawable.chunks_glyph_transfers, tr("media_manager_connection_panel.import_to",
                    "Import to {kindTitle}",
                    kind.title)) }
            }
        }
        Text(tr("media_manager_connection_panel.rules_that_do_this_by_themselves_are",
            "Rules that do this by themselves are in each client's settings."), style = MaterialTheme.typography.bodySmall)
        MediaCompletionHandoffSection()
    }
    changing?.let { kind -> MediaManagerSetupDialog(kind, setups?.get(kind)) { changing = null; revision++ } }
    manager?.let { MediaManagerCheckDialog(it) { manager = null } }
    importer?.let { MediaManagerImportDialog(it, initialPath = "", infoHash = null) { importer = null } }
}

internal fun mediaManagerSetupLine(kind: MediaManagerKind, setup: MediaManagerSetups.Setup) =
    listOfNotNull(kind.title, setup.category?.let { tr("media_manager_connection_panel.category", "category “{value}”", it) }, tr("media_manager_connection_panel.import_by_hand",
        "import by hand").takeIf { setup.address != null }).joinToString(" · ")

/**
 * F12.08 from Details: a complete remote transfer suggests its own payload path (the folder the
 * client reports plus the torrent name) and its hash. The suggestion is editable; nothing is sent
 * until the person reviews it and presses Send in the same dialog. Only the managers this person uses are offered.
 */
@Composable
internal fun MediaManagerDetailsHandoff(reportedFolder: String, torrentName: String, infoHash: String?, labels: List<String>? = null) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val kinds by produceState(emptySet<MediaManagerKind>()) {
        value = withContext(Dispatchers.IO) { MediaManagerSetups.configured(context) }
    }
    if (kinds.isNotEmpty()) MediaManagerImportActions(kinds, reportedFolder, torrentName, infoHash, labels)
}

@Composable
internal fun MediaManagerImportActions(kinds: Set<MediaManagerKind>, reportedFolder: String, torrentName: String, infoHash: String?,
                                       labels: List<String>? = null) {
    var importer by remember { mutableStateOf<MediaManagerKind?>(null) }
    val suggestion = remember(reportedFolder, torrentName) { mediaManagerPathSuggestion(reportedFolder, torrentName) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("media_manager_connection_panel.media_import", "Media import"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        ResponsiveActionGroup(maxColumns = 2) { cell ->
            MediaManagerKind.entries.filter { it in kinds }.forEach { kind ->
                OutlinedButton(onClick = { importer = kind }, modifier = cell,
                    contentPadding = CompactButtonPadding) { Text(tr("media_manager_connection_panel.import_to",
                        "Import to {kindTitle}",
                        kind.title)) }
            }
        }
    }
    importer?.let { MediaManagerImportDialog(it, initialPath = suggestion, infoHash = infoHash, labels = labels) { importer = null } }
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
 * (never moving) what it imports. A manager set up under Connections is used as saved. A key typed here is
 * used for this request only. [labels] are the transfer's own on its client.
 */
@Composable
internal fun MediaManagerImportDialog(kind: MediaManagerKind, initialPath: String, infoHash: String?, labels: List<String>? = null,
                                      close: () -> Unit) {
    val setups = rememberMediaManagerSetups()
    val setup = setups?.get(kind)
    var other by remember { mutableStateOf(false) }
    val saved = setup?.address?.takeIf { !other }
    val scope = rememberCoroutineScope()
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

    val ready = setups != null && job == null && path.isNotBlank() && (saved != null || address.isNotBlank() && key.isNotBlank())
    fun run(check: Boolean) {
        if (!ready) return
        val known = saved
        val requested = Triple(known ?: address, key, path)
        key = ""
        outcome = null
        val request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val secret = if (known == null) requested.second
                    else withContext(Dispatchers.IO) { MediaManagerSetups(appContext).key(kind, known) }
                outcome = if (secret == null) MediaManagerImport.Outcome.Refused(tr("media_manager_connection_panel.the_saved_key_cannot_be_opened_set",
                    "The saved key cannot be opened. Set up {name} again under Connections, Media managers.",
                    name))
                    else if (check) adapter.check(requested.first, secret, requested.third)
                    else adapter.request(requested.first, secret, requested.third, infoHash)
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

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { dismiss() }
    ReviewableAlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(tr("media_manager_connection_panel.ask_to_import", "Ask {name} to import", name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("media_manager_connection_panel.scans_one_completed_download_folder_and_copies",
                    "{name} scans one completed download folder and copies what it imports. Chunks sends one request and never moves " +
                    "or deletes the seeding files. Enter the folder exactly as {name} sees it.",
                    name))
                Text(tr("media_manager_connection_panel.if_the_reply_is_lost_you_can",
                    "If the reply is lost, you can check for a matching scan. Without a confirmed command ID, Chunks keeps another " +
                    "request for this folder blocked."))
                setup?.category?.takeIf { category -> labels.orEmpty().any { it.equals(category, ignoreCase = true) } }?.let {
                    Text(tr("media_manager_connection_panel.this_transfer_is_in_s_category_so",
                        "This transfer is in {name}’s category “{value}”, so {name} may import it by itself. Look there first.",
                        name, it),
                        style = MaterialTheme.typography.titleSmall) }
                if (saved != null) {
                    Text(tr("media_manager_connection_panel.uses_the_you_set_up", "Uses the {name} you set up.", name))
                    androidx.compose.material3.TextButton(onClick = { other = true; outcome = null }, enabled = job == null,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("media_manager_connection_panel.use_another",
                            "Use another {name}",
                            name)) }
                } else {
                OutlinedTextField(address, { if (it.length <= 2048) { address = it; outcome = null } },
                    label = { Text(tr("common.https_address", "{name} HTTPS address", name)) }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = job == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                HomeServiceAccess(address, HomeServices.Use.MEDIA, enabled = job == null)
                SecurePasswordInput(key, { if (it.length <= 128) { key = it; outcome = null } },
                    label = tr("common.api_key", "{name} API key", name), enabled = job == null)
                }
                OutlinedTextField(path, { if (it.length <= 4096) { path = it; outcome = null } },
                    label = { Text(tr("media_manager_connection_panel.completed_folder_as_sees_it",
                        "Completed folder as {name} sees it",
                        name)) }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = job == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                if (initialPath.isNotEmpty()) Text(tr("media_manager_connection_panel.suggested_from_the_folder_the_client_reports",
                    "Suggested from the folder the client reports and the torrent's name. Check that it is the path {name} sees.",
                    name), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { run(check = true) }, modifier = Modifier.heightIn(min = 48.dp),
                    enabled = ready) {
                    Text(tr("media_manager_connection_panel.check_the_earlier_request", "Check the earlier request"))
                }
                outcome?.let { observed ->
                    val report = mediaManagerImportReport(name, observed)
                    val clipboard = rememberInformationClipboard(observed, sensitive = true) { outcome === observed && job == null }
                    SelectableInformation(clipboard) {
                        Text(report, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    OutlinedButton(onClick = { clipboard.copy(report) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(tr("media_manager_connection_panel.copy_import_result", "Copy {name} import result", name))
                    }
                }
                if (job != null) Text(tr("media_manager_connection_panel.waiting_for", "Waiting for {name}…", name), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        },
        dismissButton = {
            OutlinedButton(onClick = ::dismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (job == null) tr("common.close", "Close") else tr("media_manager_connection_panel.stop_waiting", "Stop waiting"))
            }
        },
        confirmButton = {
            OutlinedButton(onClick = { run(check = false) },
                enabled = ready,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("media_manager_connection_panel.send_one_import_request",
                    "Send one import request")) }
        }
    )
}

internal fun mediaManagerImportReport(name: String, outcome: MediaManagerImport.Outcome): String = when (outcome) {
    is MediaManagerImport.Outcome.Refused -> tr("media_manager_connection_panel.nothing_was_queued",
        "{reason} Nothing was queued.",
        outcome.reason)
    MediaManagerImport.Outcome.Uncertain ->
        tr("media_manager_connection_panel.may_have_received_the_request_but_chunks",
            "{name} may have received the request, but Chunks could not confirm it. It will not be sent again. Use Check the earlier " +
            "request.",
            name)
    is MediaManagerImport.Outcome.Candidate ->
        tr("media_manager_connection_panel.command_is_a_copy_scan_for_this",
            "{name} command {commandId} is a Copy scan for this folder (status: {stateName}). It may be an earlier scan. Chunks " +
            "cannot confirm which request it belongs to and will not resend.",
            name, outcome.commandId, outcome.state.name.lowercase())
    is MediaManagerImport.Outcome.AlreadyRequested ->
        tr("media_manager_connection_panel.an_import_request_for_this_folder_was",
            "An import request for this folder was already recorded on this device{commandId}. Use Check the earlier request; nothing " +
            "was sent.",
            (outcome.commandId?.let { tr("media_manager_connection_panel.command", " ({name} command {value})", name, it) } ?: ""))
    is MediaManagerImport.Outcome.Observed -> buildString {
        append(tr("media_manager_connection_panel.command_2", "{name} command {commandId}: ", name, outcome.commandId))
        append(when (outcome.state) {
            MediaManagerImport.CommandState.QUEUED -> tr("media_manager_connection_panel.queued_still_waiting", "queued, still waiting.")
            MediaManagerImport.CommandState.STARTED -> tr("media_manager_connection_panel.scanning_still_running",
                "scanning, still running.")
            MediaManagerImport.CommandState.COMPLETED -> tr("media_manager_connection_panel.the_scan_finished", "the scan finished.")
            MediaManagerImport.CommandState.FAILED -> tr("media_manager_connection_panel.the_scan_failed_you_can_send_a",
                "the scan failed. You can send a new request.")
            MediaManagerImport.CommandState.ABORTED -> tr("media_manager_connection_panel.the_scan_was_aborted_you_can_send",
                "the scan was aborted. You can send a new request.")
            MediaManagerImport.CommandState.CANCELLED -> tr("media_manager_connection_panel.the_scan_was_cancelled_you_can_send",
                "the scan was cancelled. You can send a new request.")
            MediaManagerImport.CommandState.UNKNOWN -> tr("media_manager_connection_panel.state_not_recognised", "state not recognised.")
        })
        outcome.message?.let { append(tr("media_manager_connection_panel.reports", " {name} reports: {value}", name, it)) }
        append(tr("media_manager_connection_panel.chunks_did_not_check_which_files_imported",
            " Chunks did not check which files {name} imported.",
            name))
    }
}

@Composable
private fun MediaManagerCheckDialog(kind: MediaManagerKind, close: () -> Unit) {
    val scope = rememberCoroutineScope()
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

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { dismiss() }
    ReviewableAlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(tr("media_manager_connection_panel.check_connection", "Check {name} connection", name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("media_manager_connection_panel.read_v_over_https_using_a_temporary",
                    "Read {name} v{major} over HTTPS using a temporary API key.",
                    name, kind.major))
                OutlinedTextField(address, { if (it.length <= 2048) { address = it; result = null } },
                    label = { Text(tr("common.https_address", "{name} HTTPS address", name)) }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = job == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
                HomeServiceAccess(address, HomeServices.Use.MEDIA, enabled = job == null)
                SecurePasswordInput(key, { if (it.length <= 128) { key = it; result = null } },
                    label = tr("common.api_key", "{name} API key", name), enabled = job == null)
                OutlinedButton(onClick = { request(library = true) }, modifier = Modifier.heightIn(min = 48.dp),
                    enabled = job == null && address.isNotBlank() && key.isNotBlank()) { Text(tr("media_manager_connection_panel.read_configured_library_folders",
                        "Read configured library folders")) }
                val checked = result
                if (checked != null) {
                    val viewedPage = page
                    val first = viewedPage * 8
                    val report = when (checked) {
                        is MediaManagerCheckResult.Checked -> listOf(
                            "$name ${checked.version}", tr("media_manager_connection_panel.authenticated_version_and_health_check",
                                "Authenticated version and health check"),
                            "Notices · ${checked.notices}", "Warnings · ${checked.warnings}", "Errors · ${checked.errors}"
                        ).joinToString("\n")
                        is MediaManagerCheckResult.LibraryFolders -> buildList {
                            add(tr("media_manager_connection_panel.library_folders",
                                "{name} {version} library folders",
                                name, checked.version))
                            if (checked.rows.isEmpty()) add(tr("media_manager_connection_panel.the_service_reports_no_configured_library_folders",
                                "The service reports no configured library folders."))
                            else {
                                val shown = checked.rows.drop(first).take(8)
                                add(tr("media_manager_connection_panel.folders_of",
                                    "Folders {first}–{first2} of {rowsCount}",
                                    first + 1, first + shown.size, checked.rows.size))
                                shown.forEach { folder ->
                                    add(folder.path)
                                    add(when (folder.accessible) {
                                        true -> tr("media_manager_connection_panel.the_service_reports_access",
                                            "The service reports access.")
                                        false -> tr("media_manager_connection_panel.the_service_reports_this_folder_is_inaccessible",
                                            "The service reports this folder is inaccessible.")
                                        null -> tr("media_manager_connection_panel.the_service_did_not_report_access",
                                            "The service did not report access.")
                                    })
                                    add(folder.freeBytes?.let { tr("media_manager_connection_panel.free_space_reported_bytes",
                                        "Free space reported · {value} bytes",
                                        it) } ?: tr("media_manager_connection_panel.free_space_unavailable",
                                        "Free space unavailable"))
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
                        Text(if (checked is MediaManagerCheckResult.LibraryFolders) tr("media_manager_connection_panel.copy_displayed_library_folders",
                            "Copy displayed library folders") else tr("media_manager_connection_panel.copy_check",
                            "Copy {name} check",
                            name))
                    }
                    if (checked is MediaManagerCheckResult.LibraryFolders && checked.rows.size > 8) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { page = (page - 1).coerceAtLeast(0) }, enabled = page > 0, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text(tr("common.previous_folders", "Previous folders"))
                            }
                            OutlinedButton(onClick = { page = (page + 1).coerceAtMost(checked.rows.lastIndex / 8) }, enabled = first + 8 < checked.rows.size,
                                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("media_manager_connection_panel.next_folders",
                                    "Next folders")) }
                        }
                    }
                }
                if (job != null) Text(tr("media_manager_connection_panel.reading", "Reading {name}…", name), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        },
        dismissButton = {
            OutlinedButton(onClick = ::dismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (job == null) tr("common.close", "Close") else tr("common.cancel_check", "Cancel check"))
            }
        },
        confirmButton = {
            OutlinedButton(onClick = { request(library = false) }, enabled = job == null && address.isNotBlank() && key.isNotBlank(),
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("media_manager_connection_panel.read_version_and_health",
                    "Read version and health")) }
        }
    )
}
