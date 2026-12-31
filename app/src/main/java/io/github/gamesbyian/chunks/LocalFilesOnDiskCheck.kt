package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import io.github.gamesbyian.chunks.l10n.tr

/**
 * On-demand, read-only check of a local transfer's files against disk. The
 * result is a snapshot of when it ran; it offers no repair or deletion.
 */
@Composable
internal fun LocalFilesOnDiskCheck(
    transferKey: String,
    savePath: String,
    files: List<LocalTransferFile>,
    copyOwner: DetailCopyOwner? = null,
    check: (File, List<LocalTransferFile>) -> LocalFileDiskCheck.Report? = ::checkLocalAllocation
) {
    // A result describes one folder and one file mapping; progress refreshes keep it,
    // but a different save folder or file layout clears it rather than showing a stale check.
    val layout = remember(files) { files.map { it.copy(doneBytes = 0) } }
    var report by remember(transferKey, savePath, layout) { mutableStateOf<LocalFileDiskCheck.Report?>(null) }
    var running by remember(transferKey, savePath, layout) { mutableStateOf(false) }
    var unavailable by remember(transferKey, savePath, layout) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val folder = File(savePath)
    Column {
        if (!folder.isAbsolute) {
            Text(tr("local_files_on_disk_check.files_on_disk_cant_be_checked_here",
                "Files on disk can't be checked here: this transfer's folder isn't a direct file path."),
                style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        OutlinedButton(
            onClick = {
                running = true
                unavailable = false
                report = null
                val snapshot = files
                scope.launch {
                    report = try {
                        withContext(Dispatchers.IO) { check(folder, snapshot) }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        null
                    } finally {
                        running = false
                    }
                    unavailable = report == null
                }
            },
            enabled = !running && files.isNotEmpty(),
            modifier = Modifier.heightIn(min = 48.dp)
        ) { Text(if (running) tr("local_files_on_disk_check.checking_files_on_disk", "Checking files on disk…") else tr("local_files_on_disk_check.check_files_on_disk_read_only",
            "Check files on disk (read-only)")) }
        if (unavailable) Text(tr("local_files_on_disk_check.could_not_confirm_the_folder_and_file",
            "Could not confirm the folder and file list. Refresh Transfers and check again."),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        report?.let { result ->
            val owner = copyOwner?.let { access ->
                DetailCopyOwner(access.generation to result) { report === result && !running && access.current() }
            }
            DiskCheckResults(result, owner)
        }
    }
}

@Composable
private fun DiskCheckResults(result: LocalFileDiskCheck.Report, owner: DetailCopyOwner?) {
    val problems = remember(result) { result.problems }
    val candidates = remember(result) { result.recheckCandidates }
    var reviewing by remember(result) { mutableStateOf(false) }
    val entries = if (reviewing) candidates else problems
    var start by remember(result, reviewing) { mutableStateOf(0) }
    val end = minOf(start + MAX_LISTED, entries.size)
    val touch = Modifier.heightIn(min = 48.dp)
    Column {
        Text(remember(result) { result.summary() }, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        result.allocation?.let { usage ->
            Text(tr("local_files_on_disk_check.listed_files_distinct_files_logical_bytes_allocated",
                "Listed files · {unique} distinct files · {logical} logical bytes · {allocated} allocated bytes",
                usage.unique, usage.logical, usage.allocated))
            if (usage.otherLinks) Text(tr("local_files_on_disk_check.some_files_have_other_hardlinks_outside_this",
                "Some files have other hardlinks outside this list."))
            Text(tr("local_files_on_disk_check.allocation_excludes_unlisted_files_and_partfiles_shared",
                "Allocation excludes unlisted files and partfiles. Shared blocks can reduce the space a removal would free."))
        } ?: Text(tr("local_files_on_disk_check.allocation_for_the_listed_files_is_unavailable",
            "Allocation for the listed files is unavailable."))
        if (candidates.isNotEmpty()) {
            OutlinedButton({ reviewing = !reviewing }, touch) {
                Text(if (reviewing) tr("local_files_on_disk_check.back_to_problems", "Back to problems ({problemsCount})", problems.size) else tr("local_files_on_disk_check.show_files_ahead_of_progress",
                    "Show files ahead of progress ({candidatesCount})",
                    candidates.size))
            }
        }
        if (reviewing) {
            Text(tr("local_files_on_disk_check.these_wanted_files_are_longer_than_the",
                "These wanted files are longer than the engine reports downloaded. They may contain gaps or preallocated space. " +
                "Recheck the transfer to verify the contents."))
        } else if (remember(result) { problems.any { it.status == LocalFileDiskCheck.Status.SHORT } }) {
            Text(tr("local_files_on_disk_check.a_short_file_can_reflect_pending_writes",
                "A short file can reflect pending writes or data in a partfile. Check again after stopping the transfer."))
        }
        if (entries.size > MAX_LISTED) {
            val title = if (reviewing) tr("local_files_on_disk_check.files_ahead_of_progress", "Files ahead of progress") else tr("local_files_on_disk_check.files_needing_attention",
                "Files needing attention")
            Text(tr("local_files_on_disk_check.of", "{title} · {start}–{end} of {entriesCount}", title, start + 1, end, entries.size),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton({ start -= MAX_LISTED }, place, enabled = start > 0) { Text(if (reviewing) tr("common.previous_files",
                    "Previous files") else tr("local_files_on_disk_check.previous_problems",
                    "Previous problems")) }
                OutlinedButton({ start += MAX_LISTED }, place, enabled = end < entries.size) { Text(if (reviewing) tr("common.next_files",
                    "Next files") else tr("local_files_on_disk_check.next_problems",
                    "Next problems")) }
            }
        }
        val lines = entries.subList(start, end).map { entry ->
            val observed = entry.observedBytes?.let { tr("local_files_on_disk_check.bytes_on_disk", "{value} bytes on disk", it) } ?: tr("local_files_on_disk_check.size_on_disk_unknown",
                "Size on disk unknown")
            tr("local_files_on_disk_check.expected_engine_progress",
                "• {path} · {statusLabel} · {observed} · {sizeBytes} expected · {doneBytes} engine progress",
                entry.file.path, entry.status.label, observed, entry.file.sizeBytes, entry.file.doneBytes)
        }
        val page = start
        val mode = reviewing
        val pageOwner = owner?.let { access ->
            DetailCopyOwner(Triple(access.generation, page, mode)) {
                start == page && reviewing == mode && access.current()
            }
        }
        SelectableDetailText(pageOwner, lines) {
            Column { lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) } }
        }
        if (pageOwner != null) {
            val text = buildList {
                add(result.summary())
                result.allocation?.let { add(tr("local_files_on_disk_check.distinct_files_logical_bytes_allocated_bytes",
                    "{unique} distinct files · {logical} logical bytes · {allocated} allocated bytes",
                    it.unique, it.logical, it.allocated)) }
                    ?: add(tr("local_files_on_disk_check.allocation_unavailable", "Allocation unavailable"))
                if (lines.isNotEmpty()) {
                    val label = if (mode) tr("local_files_on_disk_check.files_ahead_of_progress", "Files ahead of progress") else tr("local_files_on_disk_check.files_needing_attention",
                        "Files needing attention")
                    add("$label · ${page + 1}–$end of ${entries.size}")
                    addAll(lines)
                }
            }.joinToString("\n")
            CopyDetailValue(pageOwner, tr("local_files_on_disk_check.copy_disk_check_and_displayed_files",
                "Copy disk check and displayed files"), text)
        }
    }
}

private const val MAX_LISTED = 20
