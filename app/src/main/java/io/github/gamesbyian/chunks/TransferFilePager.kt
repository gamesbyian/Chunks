package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.RemoteFile
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.l10n.tr

/** Bounded display slice; the file index remains the original server index. */
internal data class FilePage(
    val number: Int,
    val count: Int,
    val firstIndex: Int,
    val endExclusive: Int
)

internal object FilePages {
    const val SIZE = 40
    /**
     * Keep expanded details attached to the exact reported file, not merely
     * an index that might refer to another path after a server refresh.
     * Priority changes are observations, so they must not close the panel.
     */
    fun selectedIndex(files: List<RemoteFile>, index: Int, path: String?): Int =
        index.takeIf { it in files.indices && files[it].path == path } ?: -1

    fun select(totalFiles: Int, requestedPage: Int): FilePage {
        require(totalFiles in 0..12000) { tr("transfer_file_pager.unexpected_file_inventory_size", "Unexpected file inventory size") }
        return selectLoaded(totalFiles, requestedPage)
    }

    /** An already decoded list from another adapter uses that adapter's own read limit. */
    fun selectLoaded(totalFiles: Int, requestedPage: Int): FilePage {
        require(totalFiles >= 0)
        val count = if (totalFiles == 0) 1 else 1 + (totalFiles - 1) / SIZE
        val page = requestedPage.coerceIn(0, count - 1)
        val first = page * SIZE
        return FilePage(page, count, first, first + minOf(SIZE, totalFiles - first))
    }
}

/**
 * All reported torrent files can be inspected with bounded native pages.
 * File identities, sizes and priority labels are server observations, not
 * filesystem validation or a claimed local file operation.
 */
@Composable
internal fun TransferFilePager(
    remote: RTorrentRemote,
    hash: String,
    files: List<RemoteFile>,
    snapshotStale: Boolean,
    mainView: Boolean,
    onMutationStarted: () -> Boolean,
    onSettled: () -> Unit,
    copyGeneration: Long? = null,
    copyAuthorized: () -> Boolean = { false }
) {
    // Server readings change as progress and priorities change. A refresh is
    // not a new torrent, so it must not jump back to page one or close details.
    // Changing the authenticated remote instance does reset the UI scope.
    var requestedPage by rememberSaveable(remote, hash) { mutableStateOf(0) }
    var fileSearch by rememberSaveable(remote, hash) { mutableStateOf("") }
    var selectedIndex by rememberSaveable(remote, hash) { mutableStateOf(-1) }
    var selectedPath by rememberSaveable(remote, hash) { mutableStateOf<String?>(null) }
    val activeSelectedIndex = FilePages.selectedIndex(files, selectedIndex, selectedPath)
    val searchResult = rememberMatchingFileIndices(files, fileSearch) { it.path }
    val matchedIndices = searchResult.orEmpty()
    val current = FilePages.select(matchedIndices.size, requestedPage)
    var selectText by remember(remote, hash, copyGeneration, snapshotStale, current.number, fileSearch) {
        mutableStateOf(false)
    }
    val canSelect = copyGeneration != null && mainView && !snapshotStale && matchedIndices.isNotEmpty()
    val selecting = canSelect && selectText
    PartBackHandler(enabled = selecting) { selectText = false }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("transfer_file_pager.client_reported_files", "{filesCount} client-reported files", files.size), fontWeight = FontWeight.Bold)
        if (files.isNotEmpty()) {
            ClearableTransferSearchField(
                value = fileSearch,
                onValueChange = { fileSearch = it; requestedPage = 0 },
                label = tr("common.search_this_transfers_files", "Search this transfer's files")
            )
            Text(if (searchResult == null) tr("common.searching_file_paths", "Searching file paths…") else
                tr("common.showing_of_file_paths_filtered",
                    "Showing {matchedIndicesCount} of {filesCount} file paths{isNotBlank, select, yes { · filtered} other {}}",
                    matchedIndices.size, files.size, fileSearch.isNotBlank()),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (files.isEmpty()) {
            Text(tr("transfer_file_pager.no_files_were_reported_for_this_transfer", "No files were reported for this transfer."),
                style = MaterialTheme.typography.bodySmall)
        } else if (searchResult != null) {
            RemoteFilePagerControls(
                page = current,
                totalFiles = matchedIndices.size,
                onPrevious = { requestedPage = current.number - 1 },
                onNext = { requestedPage = current.number + 1 }
            )
            if (!mainView || snapshotStale) {
                Text(tr("transfer_file_pager.refresh_the_main_client_view_before_changing",
                    "Refresh the main client view before changing file priorities."),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (searchResult?.isEmpty() == true) Text(
                tr("common.no_files_match_this_search_clear_it", "No files match this search. Clear it to see the full list."),
                style = MaterialTheme.typography.bodySmall)
            if (canSelect) OutlinedButton(
                onClick = { selectText = !selectText },
                modifier = Modifier.heightIn(min = 48.dp).semantics {
                    stateDescription = if (selecting) tr("common.selecting_file_text", "Selecting file text") else tr("common.file_list", "File list")
                }
            ) { Text(if (selecting) tr("common.done_selecting_text", "Done selecting text") else tr("common.select_text", "Select text")) }
            for (pageIndex in current.firstIndex until current.endExclusive) {
                // 'i' remains the original server file index for all read-only
                // details and guarded priority actions, even after searching.
                val i = matchedIndices[pageIndex]
                val file = files[i]
                val priority = when (file.priority) {
                    0 -> tr("common.skipped", "Skipped")
                    1 -> tr("common.normal", "Normal")
                    2 -> tr("common.high", "High")
                    else -> tr("transfer_file_pager.priority_unknown", "Priority unknown")
                }
                if (selecting) {
                    val clipboard = rememberInformationClipboard(
                        generation = Triple(copyGeneration, i, file),
                        sensitive = true,
                        authorized = { selectText && copyAuthorized() }
                    )
                    SelectableInformation(clipboard) {
                        Column {
                            Text(file.path, style = MaterialTheme.typography.bodySmall)
                            Text(tr("transfer_file_pager.file_bytes",
                                "File {i} · {sizeBytes} bytes · {priority}",
                                i + 1, file.sizeBytes, priority),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    OutlinedButton(onClick = { clipboard.copy(file.path) },
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.copy_full_file_path", "Copy full file path")) }
                    continue
                }
                RemoteFilePageRow(
                    index = i, file = file, priorityLabel = priority,
                    expanded = activeSelectedIndex == i,
                    actionEnabled = mainView && !snapshotStale && file.priority in 0..2,
                    onToggle = {
                        if (activeSelectedIndex == i) {
                            selectedIndex = -1
                            selectedPath = null
                        } else {
                            selectedIndex = i
                            selectedPath = file.path
                        }
                    }
                )
                if (activeSelectedIndex == i) {
                    TransferFilePriorityControl(
                        remote = remote,
                        hash = hash,
                        index = i,
                        file = file,
                        snapshotStale = snapshotStale,
                        mainView = mainView,
                        onMutationStarted = onMutationStarted,
                        onSettled = onSettled
                    )
                }
            }
        }
    }
}
