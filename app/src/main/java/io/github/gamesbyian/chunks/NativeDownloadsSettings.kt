package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import io.github.gamesbyian.chunks.rpc.ClientDefaultFolderEditor
import io.github.gamesbyian.chunks.rpc.ClientDownloadsEditor
import io.github.gamesbyian.chunks.rpc.DownloadsField
import io.github.gamesbyian.chunks.rpc.NativeDownloads
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** The client's download defaults: folders shown read-only, switches changed one reviewed field at a time. */
@Composable
internal fun NativeDownloadsSettings(label: String, kind: String, editor: ClientDownloadsEditor,
    ownerCurrent: () -> Boolean = { true }, folderEditor: ClientDefaultFolderEditor? = null,
    folderBrowser: ClientFolderBrowser? = null, restartNote: String? = null,
    load: suspend () -> NativeDownloads?) {
    var refresh by remember(editor) { mutableIntStateOf(0) }
    var loading by remember(editor) { mutableStateOf(true) }
    var downloads by remember(editor) { mutableStateOf<NativeDownloads?>(null) }
    val guard = rememberGuardedSettingApply(editor, ownerCurrent)
    var authority by remember(editor) { mutableStateOf<GuardedSettingApply.Witness?>(null) }
    var editing by remember(editor) { mutableStateOf<DownloadReview?>(null) }
    var editingFolder by remember(editor) { mutableStateOf(false) }
    var folderDraft by remember(editor) { mutableStateOf("") }
    var folderReview by remember(editor) { mutableStateOf<String?>(null) }
    var secondDraft by remember(editor) { mutableStateOf<NativeDownloads.Directory?>(null) }
    var secondReview by remember(editor) { mutableStateOf(false) }
    var browses by remember(editor) { mutableStateOf(false) }
    val editingAny = editingFolder || secondDraft != null
    LaunchedEffect(editor, editingAny) {
        // Asked only once an editor is open; a client that cannot list folders keeps typed paths.
        if (editingAny && !browses) browses = try {
            folderBrowser?.available() == true
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
    }
    var applying by remember(editor) { mutableStateOf(false) }
    var result by remember(editor) { mutableStateOf<String?>(null) }
    val comparisonReport = rememberSettingsComparison(editor, kind)
    val scope = rememberCoroutineScope()
    LaunchedEffect(editor, refresh) {
        loading = true
        downloads = null
        editing = null
        editingFolder = false
        folderReview = null
        secondDraft = null
        authority = null
        try {
            val witness = guard.capture()
            downloads = withTimeoutOrNull(45_000) { load() }
            authority = witness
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
            downloads != null && authority?.current() == true -> "Download settings confirmed by this client."
            else -> "Could not confirm download settings for this client."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = downloads?.takeIf { authority?.current() == true }
        current?.let {
            CopyableClientSettingValues(editor, downloadsLines(it), "Copy download settings") {
                authority?.current() == true && downloads === current && !loading && !applying
            }
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val review = editing
        if (current != null && !loading && !applying) {
            if (editingFolder && folderEditor != null) {
                val chosen = folderReview
                if (chosen == null) {
                    OutlinedTextField(value = folderDraft, onValueChange = { folderDraft = it.take(4096) },
                        label = { Text("Default folder on $label") }, singleLine = true,
                        isError = !ClientDefaultFolderEditor.validDefaultFolder(folderDraft))
                    if (browses && folderBrowser != null) BrowseSettingFolders(editor, ownerCurrent, folderDraft,
                        folderBrowser) { folderDraft = it }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { folderReview = folderDraft },
                            enabled = ClientDefaultFolderEditor.validDefaultFolder(folderDraft) &&
                                folderDraft != current.defaultDirectory,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Review folder") }
                        OutlinedButton(onClick = { editingFolder = false },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                    }
                } else {
                    Text("Save new transfers on $label to $chosen instead of ${current.defaultDirectory}?")
                    Text("This changes the client itself. Existing transfers are not moved. Chunks does not " +
                        "check that the folder exists or can be written.")
                    restartNote?.let { Text(it) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            guard.start(scope, authority,
                                stillReviewed = { folderReview == chosen && downloads === current && !loading && !applying },
                                begin = { applying = true }, edit = { folderEditor.apply(current, chosen) },
                                settle = { outcome ->
                                    result = downloadsOutcomeText("default folder", outcome)
                                    editingFolder = false
                                    folderReview = null
                                    loading = true
                                    refresh++
                                }, release = { applying = false })
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply folder") }
                        OutlinedButton(onClick = { folderReview = null },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
                    }
                }
            } else if (secondDraft != null && folderEditor != null) {
                secondDraft?.let { draft ->
                    if (!secondReview && browses && folderBrowser != null) BrowseSettingFolders(editor, ownerCurrent,
                        draft.path, folderBrowser) { secondDraft = draft.copy(path = it) }
                    SecondFolderForm(label, kind, draft, current.incompleteDirectory, secondReview,
                        change = { secondDraft = it }, review = { secondReview = it }, cancel = { secondDraft = null }) {
                        guard.start(scope, authority,
                            stillReviewed = { secondDraft === draft && downloads === current && !loading && !applying },
                            begin = { applying = true }, edit = { folderEditor.applySecond(current, draft) },
                            settle = { outcome ->
                                result = downloadsOutcomeText("${secondFolderName(kind)} folder", outcome)
                                secondDraft = null
                                loading = true
                                refresh++
                            }, release = { applying = false })
                    }
                }
            } else if (review == null) {
                fun available() = authority?.current() == true && downloads === current && editing == null && !loading && !applying
                fun choose(field: DownloadsField) {
                    if (!available()) return
                    result = null
                    editing = DownloadReview(field)
                }
                PortableDownloadSettings.client(kind)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableDownloadSettings.capture(client, current),
                        transferLabel = "Transfer download defaults",
                        comparison = comparisonReport,
                        reviewable = { key, value -> PortableDownloadSettings.review(client, current, key, value) != null },
                        onReview = { saved -> PortableDownloadSettings.review(client, current, saved.key, saved.value)?.let(::choose) },
                        current = ::available)
                }
                if (folderEditor != null && current.defaultDirectory != null) OutlinedButton(onClick = {
                    if (available()) {
                        result = null
                        folderDraft = current.defaultDirectory
                        folderReview = null
                        editingFolder = true
                    }
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Change default folder") }
                if (folderEditor != null && current.incompleteDirectory != null) OutlinedButton(onClick = {
                    if (available()) {
                        result = null
                        secondDraft = current.incompleteDirectory
                        secondReview = false
                    }
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Change ${secondFolderName(kind)} folder") }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DownloadsField.entries.filter { ClientDownloadsEditor.valueOf(current, it) != null }.forEach { candidate ->
                        OutlinedButton(onClick = { choose(candidate) },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Change ${downloadsFieldName(candidate)}") }
                    }
                }
            } else {
                val field = review.field
                val on = requireNotNull(ClientDownloadsEditor.valueOf(current, field))
                if (field == DownloadsField.QUEUE_NEW_FIRST) {
                    Text(if (on) "Stop putting new transfers first on $label?"
                        else "Put new transfers ahead of existing jobs on $label? This can delay older jobs.")
                    Text("This changes the client default for future additions. No existing job will be moved now.")
                } else if (field == DownloadsField.PARTIAL_SUFFIX && kind == "qBittorrent") {
                    Text("Turn the unfinished-file suffix ${if (on) "off" else "on"} on $label?")
                    Text("qBittorrent can immediately rename existing incomplete files across this client " +
                        "by ${if (on) "removing" else "adding"} .!qB. This also affects future downloads.")
                } else Text("Turn ${downloadsFieldName(field)} ${if (on) "off" else "on"} on $label? This changes the client " +
                    "itself and applies to every transfer added to it later.")
                restartNote?.let { Text(it) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        guard.start(scope, authority,
                            stillReviewed = { editing === review && downloads === current && !loading && !applying },
                            begin = { applying = true }, edit = { editor.apply(current, field, !on) },
                            settle = { outcome ->
                                result = downloadsOutcomeText(downloadsFieldName(field), outcome)
                                editing = null
                                loading = true
                                refresh++
                            }, release = { applying = false })
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply change") }
                    OutlinedButton(onClick = { if (editing === review) editing = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                }
            }
        }
        OutlinedButton(onClick = { loading = true; refresh++ }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh download settings") }
    }
}

internal fun downloadsLines(downloads: NativeDownloads): List<String> = buildList {
    downloads.defaultDirectory?.let { add("Default folder · $it") }
    downloads.incompleteDirectory?.let {
        add("Second folder · ${it.path}, ${if (it.enabled) "in use" else "not in use"}")
    }
    downloads.addPaused?.let {
        add("New transfers from other apps start ${if (it) "paused" else "immediately"}. Chunks Adds use the Start choice you review.")
    }
    downloads.preallocate?.let { add("Reserve disk space for whole transfers · ${if (it) "on" else "off"}") }
    downloads.queueNewFirst?.let { add("Put new transfers first in the queue · ${if (it) "on" else "off"}") }
    downloads.partialSuffix?.let { add("Mark unfinished files with a suffix · ${if (it) "on" else "off"}") }
}

private class DownloadReview(val field: DownloadsField)

internal fun downloadsFieldName(field: DownloadsField) = when (field) {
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

private fun secondFolderName(kind: String) = if (kind == "Deluge") "completed-files" else "unfinished-files"

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SecondFolderForm(label: String, kind: String, draft: NativeDownloads.Directory,
    saved: NativeDownloads.Directory?, reviewing: Boolean, change: (NativeDownloads.Directory) -> Unit,
    review: (Boolean) -> Unit, cancel: () -> Unit, apply: () -> Unit) {
    val name = secondFolderName(kind)
    val touch = Modifier.heightIn(min = 48.dp)
    val valid = ClientDefaultFolderEditor.validDefaultFolder(draft.path)
    if (!reviewing) {
        OutlinedTextField(value = draft.path, onValueChange = { change(draft.copy(path = it.take(4096))) },
            label = { Text("The $name folder on $label") }, singleLine = true, isError = !valid)
        OutlinedButton(onClick = { change(draft.copy(enabled = !draft.enabled)) }, modifier = touch) {
            Text(if (draft.enabled) "Use this folder: on" else "Use this folder: off")
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { review(true) }, enabled = valid && draft != saved, modifier = touch) {
                Text("Review second folder")
            }
            OutlinedButton(onClick = cancel, modifier = touch) { Text("Cancel") }
        }
    } else {
        Text("Set the $name folder on $label to ${draft.path}, ${if (draft.enabled) "in use" else "not in use"}?")
        Text(if (kind == "Deluge") "Only transfers added afterwards use it. Chunks does not check that it exists."
            else "Allowed only while every transfer on the client is finished. Chunks does not check that the folder exists.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = apply, modifier = touch) { Text("Apply second folder") }
            OutlinedButton(onClick = { review(false) }, modifier = touch) { Text("Back") }
        }
    }
}

/** A client's own read-only folder listing, where its version offers one. */
internal class ClientFolderBrowser(val available: suspend () -> Boolean, val list: suspend (String) -> List<String>)

@Composable
private fun BrowseSettingFolders(generation: Any, ownerCurrent: () -> Boolean, typed: String,
    browser: ClientFolderBrowser, choose: (String) -> Unit) {
    BrowseAddFolders(DetailCopyOwner(generation, current = ownerCurrent),
        start = typed.takeIf(ClientDefaultFolderEditor::validDefaultFolder) ?: "/", read = browser.list, choose = choose)
}
