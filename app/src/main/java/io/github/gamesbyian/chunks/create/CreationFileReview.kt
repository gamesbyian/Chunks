package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import io.github.gamesbyian.chunks.OutlinedTextField
import io.github.gamesbyian.chunks.Checkbox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rememberBackgroundInventorySearch
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun CreationFileReview(source: CreateTorrentSource, enabled: Boolean, change: (CreateTorrentSource) -> Unit) {
    val catalog = source.catalog
    if (catalog.size < 2) return
    key(catalog) { FileChoices(source, enabled, change) }
}

@Composable
private fun FileChoices(source: CreateTorrentSource, enabled: Boolean, change: (CreateTorrentSource) -> Unit) {
    val catalog = source.catalog
    var open by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ open = !open }, button, enabled = enabled) {
        Text(tr("create.creation_file_review.hide_file_choices_of",
            "{open, select, yes {Hide file choices} other {Review files to include}} · {selectedCount} of {catalogCount}",
            open, source.selectedCount, catalog.size))
    }
    if (source.selectedCount != catalog.size) Text(tr("create.creation_file_review.excluded_files_stay_on_your_device_and",
        "Excluded files stay on your device and are left out of this torrent. Picking the folder again starts with every file."))
    if (!open) return
    Text(tr("create.creation_file_review.only_checked_paths_will_be_hashed_and",
        "Only checked paths will be hashed and shared. Keep at least one file. Changing the selection resets web seeds, alignment, " +
        "DHT nodes and public torrent links."))
    OutlinedTextField(query, { query = it.take(256); page = 0 }, label = { Text(tr("create.creation_file_review.filter_paths_without_changing_selection",
        "Filter paths without changing selection")) },
        singleLine = true, enabled = enabled)
    val filter = query.trim()
    val matches = if (filter.isEmpty()) null else {
        rememberBackgroundInventorySearch(filter, catalog) { checkActive ->
            val matchesPath = '/' in filter
            catalog.indices.filter { index ->
                checkActive()
                val segments = catalog[index].path
                if (matchesPath) segments.joinToString("/").contains(filter, ignoreCase = true)
                else segments.any { it.contains(filter, ignoreCase = true) }
            }
        } ?: return
    }
    val count = matches?.size ?: catalog.size
    if (count == 0) Text(tr("create.creation_file_review.no_matching_paths_other_files_remain_selected",
        "No matching paths. Other files remain selected."))
    val start = page * 12
    for (position in start until minOf(start + 12, count)) {
        val index = matches?.get(position) ?: position
        val entry = catalog[index]
        val included = source.included(index)
        val editable = enabled && (!included || source.selectedCount > 1)
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            included, enabled = editable, role = Role.Checkbox, onValueChange = { change(source.withFile(index, it)) }
        ), verticalAlignment = Alignment.CenterVertically) {
            Checkbox("CreationFileReview.1", included, null, enabled = editable)
            Text("${index + 1}. ${entry.path.joinToString("/")} · ${Units.bytes(entry.sizeBytes)}")
        }
        if (source.selectedCount > 1 || !included) TextButton({ change(source.only(index)) }, button, enabled = enabled) {
            Text(tr("create.creation_file_review.include_only_file", "Include only file {index}", index + 1))
        }
    }
    if (count > 12) {
        Text(tr("create.creation_file_review.page_of", "Page {page} of {count}", page + 1, (count + 11) / 12))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({ if (page > 0) page-- }, place, enabled = enabled && page > 0) { Text(tr("create.creation_file_review.previous_paths",
                "Previous paths")) }
            OutlinedButton({ if ((page + 1) * 12 < count) page++ }, place, enabled = enabled && start + 12 < count) { Text(tr("create.creation_file_review.next_paths",
                "Next paths")) }
        }
    }
}

/** Selection uses the exact included list, even after hashing. It never reads a provider again. */
@Composable
internal fun CreatedPaths(source: CreateTorrentSource, enabled: Boolean, current: () -> Boolean) {
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val visibility = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.visibilityRevision
    val foreground = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision
    val policy = io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision
    var open by remember(source, enabled, visibility, foreground, policy) { mutableStateOf(false) }
    fun allowed() = enabled && current() &&
        lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED &&
        visibility == io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.visibilityRevision &&
        foreground == io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision &&
        policy == io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ if (allowed()) open = true }, button, enabled = enabled) { Text(tr("create.creation_file_review.select_included_file_text",
        "Select included file text")) }
    if (!open) return
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) open = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var page by remember(source) { mutableIntStateOf(0) }
    val shown = page
    val entries = remember(source, shown) { source.includedEntries(12, offset = shown * 12) }
    val clipboard = io.github.gamesbyian.chunks.rememberInformationClipboard(source to shown, sensitive = true) {
        open && page == shown && allowed()
    }
    ReviewableAlertDialog(onDismissRequest = { open = false }, title = { Text(tr("create.creation_file_review.included_paths_page",
        "Included paths · page {shown}",
        shown + 1)) },
        text = {
            key(shown) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(tr("create.creation_file_review.other_apps_or_synced_devices_may_read",
                        "Other apps or synced devices may read your clipboard. Paths are relative to this selection."))
                    io.github.gamesbyian.chunks.SelectableInformation(clipboard) { Text(source.name) }
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton({ clipboard.copy(source.name) }, place) { Text(tr("create.creation_file_review.copy_torrent_name",
                            "Copy torrent name")) }
                        OutlinedButton({ clipboard.copy(source.totalBytes.toString()) }, place) { Text(tr("create.creation_file_review.copy_total_bytes",
                            "Copy total bytes")) }
                    }
                    entries.forEachIndexed { index, entry ->
                        val i = shown * 12 + index
                        val path = entry.path.joinToString("/")
                        val size = Units.bytes(entry.sizeBytes)
                        io.github.gamesbyian.chunks.SelectableInformation(clipboard) {
                            Text(tr("create.creation_file_review.bytes",
                                "{i}. {path}\n{size} · {sizeBytes} bytes",
                                i + 1, path, size, entry.sizeBytes))
                        }
                        ResponsiveActionGroup(maxColumns = 2) { place ->
                            OutlinedButton({ clipboard.copy(path) }, place) { Text(tr("create.creation_file_review.copy_path",
                                "Copy path {i}",
                                i + 1)) }
                            OutlinedButton({ clipboard.copy(size) }, place) { Text(tr("create.creation_file_review.copy_displayed_size",
                                "Copy displayed size {i}",
                                i + 1)) }
                            OutlinedButton({ clipboard.copy(entry.sizeBytes.toString()) }, place) { Text(tr("create.creation_file_review.copy_exact_bytes",
                                "Copy exact bytes {i}",
                                i + 1)) }
                        }
                    }
                    if (shown > 0) OutlinedButton({ page = shown - 1 }, button) { Text(tr("create.creation_file_review.previous_included_paths",
                        "Previous included paths")) }
                    if ((shown + 1) * 12 < source.selectedCount)
                        OutlinedButton({ page = shown + 1 }, button) { Text(tr("create.creation_file_review.next_included_paths",
                            "Next included paths")) }
                }
            }
        }, confirmButton = { OutlinedButton({ open = false }, button) { Text(tr("common.done_selecting", "Done selecting")) } })
}
