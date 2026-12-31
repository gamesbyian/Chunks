package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.mapNativePayload
import io.github.gamesbyian.chunks.engine.readNativePayload
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.model.LocalAddStoragePreflight
import io.github.gamesbyian.chunks.l10n.tr

/** One declared (non-pad) payload file, by libtorrent's own native index. */
internal data class DeclaredAddFile(val index: Int, val path: String, val sizeBytes: Long,
                                    val offset: Long? = null, val pieceLength: Long? = null)

internal object AddFileChoices {
    /** Only boundary pieces can contain both selected and skipped payload.
     * Use native offsets so virtual padding never counts as skipped file data. */
    fun sharedBytes(files: List<DeclaredAddFile>, skipped: Set<Int>): Map<Int, Long> {
        return selection(files, skipped)?.shared.orEmpty()
    }

    data class Selection(val bytes: Long, val shared: Map<Int, Long>) {
        fun volumeShortfall(space: LocalAddStoragePreflight): Long? =
            space.availableVolumeBytes?.let { (bytes - it).coerceAtLeast(0L) }

        fun aboveCap(space: LocalAddStoragePreflight): Boolean? {
            val cap = space.folderCapBytes ?: return null
            val used = space.existingLogicalBytes ?: return null
            return bytes > cap - used
        }
    }

    fun selection(files: List<DeclaredAddFile>, skipped: Set<Int>): Selection? {
        if (skipped.isEmpty() || files.size !in 2..MAX_LISTED || skipped.size >= files.size) return null
        val indices = files.mapTo(mutableSetOf()) { it.index }
        if (indices.size != files.size || !indices.containsAll(skipped)) return null
        var selected = 0L
        val width = files.firstOrNull()?.pieceLength?.takeIf { it > 0 } ?: return null
        var end = 0L
        val edges = mutableSetOf<Long>()
        for (file in files) {
            val start = file.offset ?: return null
            if (file.pieceLength != width || start < end || file.sizeBytes !in 0..Long.MAX_VALUE - start)
                return null
            end = start + file.sizeBytes
            if (file.index !in skipped && file.sizeBytes > 0) {
                selected += file.sizeBytes
                edges += start / width
                edges += (end - 1) / width
            }
        }
        val shared = mutableMapOf<Int, Long>()
        for (file in files) {
            if (file.index !in skipped || file.sizeBytes == 0L) continue
            val start = requireNotNull(file.offset)
            val last = start + file.sizeBytes - 1
            var count = if (start / width in edges) minOf(file.sizeBytes, width - start % width) else 0L
            if (last / width != start / width && last / width in edges) count += last % width + 1
            if (count > 0) shared[file.index] = count
        }
        return Selection(selected + shared.values.sum(), shared)
    }

    /** One visible word per reviewed level; Normal is the default. */
    fun priorityLabel(level: io.github.gamesbyian.chunks.rpc.ClientFilePriority?): String = when (level) {
        io.github.gamesbyian.chunks.rpc.ClientFilePriority.HIGH -> tr("common.high", "High")
        io.github.gamesbyian.chunks.rpc.ClientFilePriority.LOW -> tr("common.low", "Low")
        else -> tr("common.normal", "Normal")
    }

    /** Above this the per-file list is not shown at Add; Details offers the paged selector after Add. */
    const val MAX_LISTED = 300

    /** libtorrent's own view of the reviewed bytes (same as the engine's Add survey); null if unreadable. */
    fun declared(torrentBytes: ByteArray): List<DeclaredAddFile>? = readNativePayload(torrentBytes) { files ->
        val pieceLength = files.pieceLength().toLong()
        files.mapNativePayload { index ->
            DeclaredAddFile(index, files.filePath(index), files.fileSize(index), files.fileOffset(index), pieceLength)
        }
    }

    /**
     * Pure-Kotlin layout for a remote (rTorrent) Add: no native engine is needed
     * to review files sent to a server. Index = metainfo order, as rTorrent uses.
     */
    fun declared(
        preview: io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview,
        maxPayloadFiles: Int = Int.MAX_VALUE
    ): List<DeclaredAddFile>? = buildList {
        preview.files.forEachIndexed { index, file ->
            if (!file.padding) {
                if (size == maxPayloadFiles) return null
                add(DeclaredAddFile(index, file.path, file.sizeBytes))
            }
        }
    }.takeIf { it.size >= 2 }

    /**
     * The registered job's own files that the person chose to skip, matched by native
     * index AND path to what they reviewed. Null when the job no longer matches the
     * reviewed layout (then nothing is written).
     */
    fun reviewedSkips(jobFiles: List<LocalTransferFile>, skipped: Map<Int, String>): List<LocalTransferFile>? {
        if (skipped.isEmpty()) return emptyList()
        val byIndex = jobFiles.associateBy { it.index }
        return skipped.map { (index, path) ->
            byIndex[index]?.takeIf { it.path == path } ?: return null
        }
    }

    fun confirmed(outcome: LocalFileBatchOutcome?) =
        outcome == LocalFileBatchOutcome.VERIFIED || outcome == LocalFileBatchOutcome.UNCHANGED

    /** Reviewed Low/High at a Local Add; null when none were chosen. */
    fun priorityNote(outcome: LocalFileBatchOutcome?, count: Int, startRequested: Boolean): String? = when {
        count == 0 -> null
        confirmed(outcome) -> tr("add_file_choice.set_the_priority_of_file_as_chosen",
            "Set the priority of {count}{count, plural, one { file} other { files}} as chosen.",
            count)
        startRequested -> tr("add_file_choice.the_file_priorities_you_chose_could_not",
            "The file priorities you chose could not be confirmed, so the transfer was not started. Review its files in Details " +
            "before starting.")
        else -> tr("add_file_choice.the_file_priorities_you_chose_could_not_2",
            "The file priorities you chose could not be confirmed. Review its files in Details before starting.")
    }

    fun outcomeNote(outcome: LocalFileBatchOutcome?, skippedCount: Int, startRequested: Boolean): String? = when {
        skippedCount == 0 -> null
        confirmed(outcome) ->
            tr("add_file_choice.skipping_file_as_chosen_shared_pieces_may",
                "Skipping {skippedCount}{skippedCount, plural, one { file} other { files}} as chosen. Shared pieces may still store " +
                "parts of skipped files.",
                skippedCount)
        startRequested -> tr("add_file_choice.the_files_you_chose_to_skip_could",
            "The files you chose to skip could not be confirmed as skipped, so the transfer was not started. Review its files in " +
            "Details before starting.")
        else -> tr("add_file_choice.the_files_you_chose_to_skip_could_2",
            "The files you chose to skip could not be confirmed as skipped. Review its files in Details before starting.")
    }
}

/**
 * "Files to download" in the one Universal Add (local .torrent with 2+ files): every
 * file is selected by default; unticking only marks it to be skipped at Add. Nothing is
 * written until the explicit Add, and skipping never deletes bytes.
 */
@Composable
internal fun AddFileChoice(
    files: List<DeclaredAddFile>,
    skipped: Set<Int>,
    expanded: Boolean,
    enabled: Boolean,
    onExpanded: (Boolean) -> Unit,
    /** True when the same reviewed torrent could instead be sent to a server Add. */
    localOnlyNote: Boolean = false,
    /**
     * Non-default levels the exact target client can store (e.g. High, or Low
     * and High). Empty: no priority control, only skips (the default).
     */
    priorityLevels: List<io.github.gamesbyian.chunks.rpc.ClientFilePriority> = emptyList(),
    /** Reviewed non-default level per wanted file index; absent = Normal. */
    priorities: Map<Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority> = emptyMap(),
    onPriorityChange: (Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority?) -> Unit = { _, _ -> },
    localStorage: LocalAddStoragePreflight? = null,
    filterLocalFiles: Boolean = false,
    snapshotSource: PendingLocalAdd? = null,
    onSkippedChange: (Set<Int>) -> Unit
) {
    val selection = androidx.compose.runtime.remember(files, skipped) { AddFileChoices.selection(files, skipped) }
    val shared = selection?.shared.orEmpty()
    val (chosen, chosenBytes) = androidx.compose.runtime.remember(files, skipped) {
        files.count { it.index !in skipped } to files.filter { it.index !in skipped }.sumOf { it.sizeBytes }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { onExpanded(!expanded) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.ADD_FILE_CHOICE)
                .semantics { stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
            Text(tr("add_file_choice.files_to_download_of",
                "Files to download ({chosen} of {filesCount} · {chosenBytes})",
                chosen, files.size, Units.bytes(chosenBytes)))
        }
        if (shared.isNotEmpty()) Text(
            tr("add_file_choice.selected_pieces_also_contain_bytes_from_skipped",
                "Selected pieces also contain {valuesSum} bytes from skipped files. These bytes may still be stored to verify the " +
                "download.",
                shared.values.sum()),
            style = MaterialTheme.typography.bodySmall)
        if (selection != null && localStorage != null) {
            Text(tr("add_file_choice.selected_payload_including_shared_pieces_existing_data",
                "Selected payload including shared pieces · {selectionBytes}. Existing data, allocation and temporary files can " +
                "change the space needed.",
                Units.bytes(selection.bytes)),
                style = MaterialTheme.typography.bodySmall)
            if (selection.bytes != localStorage.torrentBytes) {
                for (warning in localStorage.customWarnings(selection.bytes, tr("add_file_choice.the_selected_payload",
                    "the selected payload")))
                    Text(warning, style = MaterialTheme.typography.bodySmall)
            }
            val shortfall = selection.volumeShortfall(localStorage)
            if (shortfall != null && shortfall > 0)
                Text(tr("add_file_choice.if_all_selected_pieces_are_new_the",
                    "If all selected pieces are new, the download volume is short by {shortfall}.",
                    Units.bytes(shortfall)),
                    color = MaterialTheme.colorScheme.error)
            if (localStorage.volumeLimit?.wouldExceed(selection.bytes) == true)
                Text(tr("add_file_choice.if_all_selected_pieces_need_new_space",
                    "If all selected pieces need new space, the combined volume limit would be exceeded."),
                    color = MaterialTheme.colorScheme.error)
            if (selection.aboveCap(localStorage) == true)
                Text(tr("add_file_choice.adding_all_selected_pieces_to_the_current",
                    "Adding all selected pieces to the current folder total would exceed its advisory limit."),
                    color = MaterialTheme.colorScheme.error)
        }
        if (chosen == 0) Text(tr("add_file_choice.choose_at_least_one_file_to_download", "Choose at least one file to download."),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        if (localOnlyNote) Text(tr("add_file_choice.file_choices_apply_when_adding_on_this",
            "File choices apply when adding on this device."),
            style = MaterialTheme.typography.bodySmall)
        if (!expanded) return@Column
        if (files.size > AddFileChoices.MAX_LISTED) {
            Text(tr("add_file_choice.this_torrent_has_files_add_it_stopped",
                "This torrent has {filesCount} files. Add it stopped, then choose files in its Details before starting.",
                files.size),
                style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        var query by remember(files) { mutableStateOf("") }
        val snapshotChoices = snapshotSource?.let {
            it.snapshotChoices ?: io.github.gamesbyian.chunks.snapshots.SnapshotChoiceImport(it, enabled)
        }
        if (snapshotChoices != null) {
            val suggestion = remember(snapshotChoices, files) { snapshotChoices.matchingLayout(files) }
            if (suggestion == null) Text(tr("add_file_choice.the_saved_file_choices_dont_match_this",
                "The saved file choices don’t match this layout. Choose files here."))
            else {
                val supported = suggestion.priorities.filterValues { it in priorityLevels }
                val partial = supported.size != suggestion.priorities.size
                if (partial) {
                    val changed = skipped != suggestion.skipped
                    Text(tr("add_file_choice.this_client_cant_use_all_saved_priorities",
                        "This client can’t use all saved priorities. Restore only which files to download across the whole torrent " +
                        "({skippedCount} skipped). Kept files retain their draft priorities. Newly selected files use Normal.",
                        suggestion.skipped.size))
                    OutlinedButton(enabled = enabled && changed, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                        query = ""
                        onSkippedChange(suggestion.skipped)
                    }) { Text(if (changed) tr("add_file_choice.use_saved_selection_only", "Use saved selection only") else tr("add_file_choice.file_selection_matches_snapshot",
                        "File selection matches snapshot")) }
                }
                if (!partial || supported.isNotEmpty()) {
                    val changed = skipped != suggestion.skipped || priorities != supported
                    if (partial) {
                        val levels = suggestion.priorities.values.groupingBy { it }.eachCount()
                        Text(tr("add_file_choice.or_replace_the_entire_draft_selection_and",
                            "Or replace the entire draft selection and priorities. {entries}. All other wanted files use Normal.",
                            levels.entries.joinToString(". ") { (level, count) ->
                                val label = AddFileChoices.priorityLabel(level)
                                if (level in priorityLevels) tr("add_file_choice.keep_on", "Keep {label} on {count}", label, count)
                                else tr("add_file_choice.change_to_normal_on", "Change {label} to Normal on {count}", label, count)
                            }))
                    } else {
                        Text(tr("add_file_choice.snapshot_skipped_with_low_or_high_priority",
                            "Snapshot · {skippedCount} skipped · {supportedCount} with Low or High priority. Using these choices " +
                            "replaces the file selection and priorities for the whole draft.",
                            suggestion.skipped.size, supported.size))
                    }
                    OutlinedButton(enabled = enabled && changed, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                        query = ""
                        onSkippedChange(suggestion.skipped)
                        for (index in priorities.keys + supported.keys) {
                            if (index !in suggestion.skipped && priorities[index] != supported[index])
                                onPriorityChange(index, supported[index])
                        }
                    }) {
                        Text(when {
                            partial && changed -> tr("add_file_choice.use_saved_selection_and_supported_priorities",
                                "Use saved selection and supported priorities")
                            partial -> tr("add_file_choice.supported_choices_match", "Supported choices match")
                            changed -> tr("add_file_choice.use_saved_file_choices", "Use saved file choices")
                            else -> tr("add_file_choice.file_choices_match_snapshot", "File choices match snapshot")
                        })
                    }
                }
            }
        }
        Text(tr("add_file_choice.untick_files_you_do_not_want_shared",
            "Untick files you do not want. Shared pieces can still save parts of a skipped file. Review your choices later in " +
            "Details."),
            style = MaterialTheme.typography.bodySmall)
        if (priorityLevels.isNotEmpty()) Text(
            tr("add_file_choice.tap_a_files_priority_normal_to_download",
                "Tap a file's priority (Normal{priorityLevels}) to download it {low, select, yes {sooner or later than the others.} " +
                "other {before the others.}}",
                priorityLevels.joinToString("") { ", " + AddFileChoices.priorityLabel(it) }, io.github.gamesbyian.chunks.rpc.ClientFilePriority.LOW in priorityLevels),
            style = MaterialTheme.typography.bodySmall)
        val filter = filterLocalFiles || files.size >= 6
        val visible = remember(files, query, filter) {
            if (!filter || query.isEmpty()) files
            else if (query.isBlank()) emptyList()
            else files.filter { it.path.contains(query.trim(), ignoreCase = true) }
        }
        if (filter) AddFileFilter(query, { query = it }, visible, skipped, enabled, onSkippedChange)
        for (file in visible) {
            val selected = file.index !in skipped
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min = 48.dp)
                    .toggleable(value = selected, enabled = enabled, role = Role.Checkbox,
                        onValueChange = { want -> onSkippedChange(if (want) skipped - file.index else skipped + file.index) }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("AddFileChoice.1", checked = selected, onCheckedChange = null, enabled = enabled)
                    Column(Modifier.padding(start = 8.dp)) {
                        shared[file.index]?.let { bytes ->
                            Text(tr("add_file_choice.skipped_bytes_in_selected_pieces", "Skipped · {bytes} bytes in selected pieces", bytes), style = MaterialTheme.typography.bodySmall)
                        }
                        Text(file.path.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium)
                        Text(Units.bytes(file.sizeBytes) + (if (file.path.contains('/'))
                            " · " + file.path.substringBeforeLast('/') else ""),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                // A skipped file has no priority; Normal is the default.
                if (selected && priorityLevels.isNotEmpty()) {
                    val level = priorities[file.index]
                    val cycle = listOf<io.github.gamesbyian.chunks.rpc.ClientFilePriority?>(null) + priorityLevels
                    val label = AddFileChoices.priorityLabel(level)
                    androidx.compose.material3.TextButton(
                        onClick = { onPriorityChange(file.index, cycle[(cycle.indexOf(level) + 1) % cycle.size]) },
                        enabled = enabled,
                        modifier = Modifier.heightIn(min = 48.dp)
                            .testTag(ChunksSemantics.ADD_FILE_PRIORITY + "." + file.index)
                            .semantics {
                                contentDescription = tr("add_file_choice.priority_for",
                                    "Priority for {substringAfterLast}: {label}",
                                    file.path.substringAfterLast('/'), label)
                            }) { Text(label) }
                }
            }
        }
    }
}

@Composable
private fun AddFileFilter(
    query: String, change: (String) -> Unit, visible: List<DeclaredAddFile>,
    skipped: Set<Int>, enabled: Boolean, onSkippedChange: (Set<Int>) -> Unit
) {
    OutlinedTextField(
        value = query, onValueChange = { if (it.length <= 512) change(it) },
        label = { Text(tr("add_file_choice.filter_by_file_or_folder", "Filter by file or folder")) }, singleLine = true, modifier = Modifier.fillMaxWidth()
    )
    val indices = remember(visible) { visible.mapTo(mutableSetOf()) { it.index } }
    val excluded = indices.count { it in skipped }
    val touch = Modifier.heightIn(min = 48.dp)
    if (query.isNotEmpty()) OutlinedButton({ change("") }, touch) { Text(tr("add_file_choice.clear_file_filter", "Clear file filter")) }
    if (indices.isEmpty()) {
        Text(tr("add_file_choice.no_matching_files_your_choices_are_unchanged", "No matching files. Your choices are unchanged."))
        return
    }
    Text(tr("add_file_choice.showing_selected_here",
        "Showing {indicesCount} · {indicesCount2} selected here",
        indices.size, indices.size - excluded))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ onSkippedChange(skipped - indices) }, touch.weight(1f),
            enabled = enabled && excluded > 0) { Text(tr("common.select_shown", "Select shown")) }
        OutlinedButton({ onSkippedChange(skipped + indices) }, touch.weight(1f),
            enabled = enabled && excluded < indices.size) { Text(tr("add_file_choice.skip_shown", "Skip shown")) }
    }
}
