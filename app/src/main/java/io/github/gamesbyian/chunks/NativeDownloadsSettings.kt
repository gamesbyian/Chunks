package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import io.github.gamesbyian.chunks.l10n.tr

/** The client's download defaults: folders shown read-only, switches changed one reviewed field at a time. */
@Composable
internal fun NativeDownloadsSettings(label: String, kind: String, editor: ClientDownloadsEditor,
    ownerCurrent: () -> Boolean = { true }, folderEditor: ClientDefaultFolderEditor? = null,
    folderBrowser: ClientFolderBrowser? = null, restartNote: String? = null,
    load: suspend () -> NativeDownloads?) {
    val guard = rememberGuardedSettingApply(editor, ownerCurrent)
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
    val read = rememberReviewedSettingRead(guard, resetReview = {
        editing = null
        editingFolder = false
        folderReview = null
        secondDraft = null
    }, load = load)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("native_downloads_settings.downloads", "{kind} · Downloads", kind), style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> tr("native_downloads_settings.changing_this_clients_download_setting", "Changing this client's download setting…")
            read.loading -> tr("native_downloads_settings.reading_this_clients_download_settings",
                "Reading this client's download settings…")
            read.current != null -> tr("native_downloads_settings.download_settings_confirmed_by_this_client",
                "Download settings confirmed by this client.")
            else -> tr("native_downloads_settings.could_not_confirm_download_settings_for_this",
                "Could not confirm download settings for this client.")
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = read.current
        current?.let {
            CopyableClientSettingValues(editor, downloadsLines(it), tr("native_downloads_settings.copy_download_settings",
                "Copy download settings")) {
                read.current === current && !read.loading && !applying
            }
        }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val review = editing
        if (current != null && !read.loading && !applying) {
            if (editingFolder && folderEditor != null) {
                val chosen = folderReview
                if (chosen == null) {
                    OutlinedTextField(value = folderDraft, onValueChange = { folderDraft = it.take(4096) },
                        label = { Text(tr("common.default_folder_on", "Default folder on {label}", label)) }, singleLine = true,
                        isError = !ClientDefaultFolderEditor.validDefaultFolder(folderDraft))
                    if (browses && folderBrowser != null) BrowseSettingFolders(editor, ownerCurrent, folderDraft,
                        folderBrowser) { folderDraft = it }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { folderReview = folderDraft },
                            enabled = ClientDefaultFolderEditor.validDefaultFolder(folderDraft) &&
                                folderDraft != current.defaultDirectory,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.review_folder", "Review folder")) }
                        OutlinedButton(onClick = { editingFolder = false },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
                    }
                } else {
                    Text(tr("native_downloads_settings.save_new_transfers_on_to_instead_of",
                        "Save new transfers on {label} to {chosen} instead of {defaultDirectory}?",
                        label, chosen, current.defaultDirectory))
                    Text(tr("native_downloads_settings.this_changes_the_client_itself_existing_transfers",
                        "This changes the client itself. Existing transfers are not moved. Chunks does not check that the folder " +
                        "exists or can be written."))
                    restartNote?.let { Text(it) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            guard.start(scope, read.witness,
                                stillReviewed = { folderReview == chosen && read.current === current && !read.loading && !applying },
                                begin = { applying = true }, edit = { folderEditor.apply(current, chosen) },
                                settle = { outcome ->
                                    result = downloadsOutcomeText(tr("native_downloads_settings.default_folder", "default folder"), outcome)
                                    editingFolder = false
                                    folderReview = null
                                    read.refresh()
                                }, release = { applying = false })
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.apply_folder", "Apply folder")) }
                        OutlinedButton(onClick = { folderReview = null },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back", "Back")) }
                    }
                }
            } else if (secondDraft != null && folderEditor != null) {
                secondDraft?.let { draft ->
                    if (!secondReview && browses && folderBrowser != null) BrowseSettingFolders(editor, ownerCurrent,
                        draft.path, folderBrowser) { secondDraft = draft.copy(path = it) }
                    SecondFolderForm(label, kind, draft, current.incompleteDirectory, secondReview,
                        change = { secondDraft = it }, review = { secondReview = it }, cancel = { secondDraft = null }) {
                        guard.start(scope, read.witness,
                            stillReviewed = { secondDraft === draft && read.current === current && !read.loading && !applying },
                            begin = { applying = true }, edit = { folderEditor.applySecond(current, draft) },
                            settle = { outcome ->
                                result = downloadsOutcomeText(tr("native_downloads_settings.folder",
                                    "{secondFolderName} folder",
                                    secondFolderName(kind)), outcome)
                                secondDraft = null
                                read.refresh()
                            }, release = { applying = false })
                    }
                }
            } else if (review == null) {
                fun available() = read.current === current && editing == null && !read.loading && !applying
                fun choose(field: DownloadsField) {
                    if (!available()) return
                    result = null
                    editing = DownloadReview(field)
                }
                NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.DOWNLOADS)?.let { client ->
                    PortableNativeSettingsControls(client, editor, PortableDownloadSettings.capture(client, current),
                        transferLabel = tr("native_downloads_settings.transfer_download_defaults", "Transfer download defaults"),
                        comparison = comparisonReport,
                        reviewable = { key, value -> PortableDownloadSettings.review(client, current, key, value) != null },
                        onReview = { saved -> PortableDownloadSettings.review(client, current, saved.key, saved.value)?.let(::choose) },
                        current = ::available)
                }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    if (folderEditor != null && current.defaultDirectory != null) OutlinedButton(onClick = {
                        if (available()) {
                            result = null
                            folderDraft = current.defaultDirectory
                            folderReview = null
                            editingFolder = true
                        }
                    }, modifier = place) { Text(tr("common.change_default_folder", "Change default folder")) }
                    if (folderEditor != null && current.incompleteDirectory != null) OutlinedButton(onClick = {
                        if (available()) {
                            result = null
                            secondDraft = current.incompleteDirectory
                            secondReview = false
                        }
                    }, modifier = place) { Text(tr("native_downloads_settings.change_folder",
                        "Change {secondFolderName} folder",
                        secondFolderName(kind))) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DownloadsField.entries.filter { ClientDownloadsEditor.valueOf(current, it) != null }.forEach { candidate ->
                        OutlinedButton(onClick = { choose(candidate) },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("native_downloads_settings.change",
                                "Change {downloadsFieldName}",
                                downloadsFieldName(candidate))) }
                    }
                }
            } else {
                val field = review.field
                val on = requireNotNull(ClientDownloadsEditor.valueOf(current, field))
                if (field == DownloadsField.QUEUE_NEW_FIRST) {
                    Text(if (on) tr("native_downloads_settings.stop_putting_new_transfers_first_on",
                        "Stop putting new transfers first on {label}?",
                        label)
                        else tr("native_downloads_settings.put_new_transfers_ahead_of_existing_jobs",
                            "Put new transfers ahead of existing jobs on {label}? This can delay older jobs.",
                            label))
                    Text(tr("native_downloads_settings.this_changes_the_client_default_for_future",
                        "This changes the client default for future additions. No existing job will be moved now."))
                } else if (field == DownloadsField.PARTIAL_SUFFIX && kind == "qBittorrent") {
                    Text(tr("native_downloads_settings.turn_the_unfinished_file_suffix_off_on",
                        "Turn the unfinished-file suffix {on, select, yes {off} other {on}} on {label}?",
                        on, label))
                    Text(tr("native_downloads_settings.qbittorrent_can_immediately_rename_existing_incomplete_f",
                        "qBittorrent can immediately rename existing incomplete files across this client by {on, select, yes " +
                        "{removing} other {adding}} .!qB. This also affects future downloads.",
                        on))
                } else Text(tr("native_downloads_settings.turn_off_on_this_changes_the_client",
                    "Turn {downloadsFieldName} {on, select, yes {off} other {on}} on {label}? This changes the client itself and " +
                    "applies to every transfer added to it later.",
                    downloadsFieldName(field), on, label))
                restartNote?.let { Text(it) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        guard.start(scope, read.witness,
                            stillReviewed = { editing === review && read.current === current && !read.loading && !applying },
                            begin = { applying = true }, edit = { editor.apply(current, field, !on) },
                            settle = { outcome ->
                                result = downloadsOutcomeText(downloadsFieldName(field), outcome)
                                editing = null
                                read.refresh()
                            }, release = { applying = false })
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.apply_change", "Apply change")) }
                    OutlinedButton(onClick = { if (editing === review) editing = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel",
                        "Cancel")) }
                }
            }
        }
        OutlinedButton(onClick = { read.refresh() }, enabled = !read.loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("native_downloads_settings.refresh_download_settings",
                "Refresh download settings")) }
    }
}

internal fun downloadsLines(downloads: NativeDownloads): List<String> = buildList {
    downloads.defaultDirectory?.let { add(tr("common.default_folder", "Default folder · {value}", it)) }
    downloads.incompleteDirectory?.let {
        add(tr("native_downloads_settings.second_folder_in_use",
            "Second folder · {path}, {enabled, select, yes {in use} other {not in use}}",
            it.path, it.enabled))
    }
    downloads.addPaused?.let {
        add(tr("native_downloads_settings.new_transfers_from_other_apps_start_paused",
            "New transfers from other apps start {value, select, yes {paused} other {immediately}}. Chunks Adds use the Start choice " +
            "you review.",
            it))
    }
    downloads.preallocate?.let { add(tr("native_downloads_settings.reserve_disk_space_for_whole_transfers_on",
        "Reserve disk space for whole transfers · {value, select, yes {on} other {off}}",
        it)) }
    downloads.queueNewFirst?.let { add(tr("native_downloads_settings.put_new_transfers_first_in_the_queue",
        "Put new transfers first in the queue · {value, select, yes {on} other {off}}",
        it)) }
    downloads.partialSuffix?.let { add(tr("native_downloads_settings.mark_unfinished_files_with_a_suffix_on",
        "Mark unfinished files with a suffix · {value, select, yes {on} other {off}}",
        it)) }
}

private class DownloadReview(val field: DownloadsField)

internal fun downloadsFieldName(field: DownloadsField) = when (field) {
    DownloadsField.ADD_PAUSED -> tr("native_downloads_settings.paused_start_for_new_transfers", "paused start for new transfers")
    DownloadsField.PREALLOCATE -> tr("native_downloads_settings.disk_space_reservation", "disk space reservation")
    DownloadsField.PARTIAL_SUFFIX -> tr("native_downloads_settings.unfinished_file_suffix", "unfinished-file suffix")
    DownloadsField.QUEUE_NEW_FIRST -> tr("native_downloads_settings.queue_priority_for_new_transfers", "queue priority for new transfers")
}

private fun downloadsOutcomeText(name: String, outcome: SettingEditOutcome<NativeDownloads>): String = when (outcome) {
    is SettingEditOutcome.Verified -> tr("common.changed_the_client_now_reports_the_new_2",
        "Changed: the client now reports the new {name} setting.",
        name)
    is SettingEditOutcome.Unchanged -> tr("common.no_change_sent_the_client_already_reports_2",
        "No change sent: the client already reports that {name} setting.",
        name)
    is SettingEditOutcome.ChangedSinceReview ->
        tr("native_downloads_settings.no_change_sent_the_clients_download_settings",
            "No change sent: the client's download settings changed since you reviewed them. Check the current values.")
    is SettingEditOutcome.Refused -> tr("common.no_change_sent", "No change sent: {removeSuffix}.", outcome.reason.removeSuffix("."))
    is SettingEditOutcome.Pending ->
        tr("common.the_client_accepted_the_request_but_does_2",
            "The client accepted the request but does not yet report exactly the new {name} setting. Check before trying again.",
            name)
    is SettingEditOutcome.Uncertain ->
        tr("common.not_confirmed_the_client_may_have_changed_2",
            "Not confirmed: the client may have changed the {name} setting. Check the current values before trying again.",
            name)
}

private fun secondFolderName(kind: String) = if (kind == "Deluge") tr("native_downloads_settings.completed_files", "completed-files") else tr("native_downloads_settings.unfinished_files",
    "unfinished-files")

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
            label = { Text(tr("native_downloads_settings.the_folder_on", "The {name} folder on {label}", name, label)) }, singleLine = true, isError = !valid)
        OutlinedButton(onClick = { change(draft.copy(enabled = !draft.enabled)) }, modifier = touch) {
            Text(if (draft.enabled) tr("native_downloads_settings.use_this_folder_on", "Use this folder: on") else tr("native_downloads_settings.use_this_folder_off", "Use this folder: off"))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { review(true) }, enabled = valid && draft != saved, modifier = touch) {
                Text(tr("native_downloads_settings.review_second_folder", "Review second folder"))
            }
            OutlinedButton(onClick = cancel, modifier = touch) { Text(tr("common.cancel", "Cancel")) }
        }
    } else {
        Text(tr("native_downloads_settings.set_the_folder_on_to_in_use",
            "Set the {name} folder on {label} to {path}, {enabled, select, yes {in use} other {not in use}}?",
            name, label, draft.path, draft.enabled))
        Text(if (kind == "Deluge") tr("native_downloads_settings.only_transfers_added_afterwards_use_it_chunks",
            "Only transfers added afterwards use it. Chunks does not check that it exists.")
            else tr("native_downloads_settings.allowed_only_while_every_transfer_on_the",
                "Allowed only while every transfer on the client is finished. Chunks does not check that the folder exists."))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = apply, modifier = touch) { Text(tr("native_downloads_settings.apply_second_folder", "Apply second folder")) }
            OutlinedButton(onClick = { review(false) }, modifier = touch) { Text(tr("common.back", "Back")) }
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
