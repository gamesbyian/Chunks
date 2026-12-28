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
            Text("Files on disk can't be checked here: this transfer's folder isn't a direct file path.",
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
        ) { Text(if (running) "Checking files on disk…" else "Check files on disk (read-only)") }
        if (unavailable) Text("Could not confirm the folder and file list. Refresh Transfers and check again.",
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
            Text("Listed files · ${usage.unique} distinct files · ${usage.logical} logical bytes · ${usage.allocated} allocated bytes")
            if (usage.otherLinks) Text("Some files have other hardlinks outside this list.")
            Text("Allocation excludes unlisted files and partfiles. Shared blocks can reduce the space a removal would free.")
        } ?: Text("Allocation for the listed files is unavailable.")
        if (candidates.isNotEmpty()) {
            OutlinedButton({ reviewing = !reviewing }, touch) {
                Text(if (reviewing) "Back to problems (${problems.size})" else "Show files ahead of progress (${candidates.size})")
            }
        }
        if (reviewing) {
            Text("These wanted files are longer than the engine reports downloaded. They may contain gaps or preallocated space. Recheck the transfer to verify the contents.")
        } else if (remember(result) { problems.any { it.status == LocalFileDiskCheck.Status.SHORT } }) {
            Text("A short file can reflect pending writes or data in a partfile. Check again after stopping the transfer.")
        }
        if (entries.size > MAX_LISTED) {
            val title = if (reviewing) "Files ahead of progress" else "Files needing attention"
            Text("$title · ${start + 1}–$end of ${entries.size}",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton({ start -= MAX_LISTED }, place, enabled = start > 0) { Text(if (reviewing) "Previous files" else "Previous problems") }
                OutlinedButton({ start += MAX_LISTED }, place, enabled = end < entries.size) { Text(if (reviewing) "Next files" else "Next problems") }
            }
        }
        val lines = entries.subList(start, end).map { entry ->
            val observed = entry.observedBytes?.let { "$it bytes on disk" } ?: "Size on disk unknown"
            "• ${entry.file.path} · ${entry.status.label} · $observed · ${entry.file.sizeBytes} expected · ${entry.file.doneBytes} engine progress"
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
                result.allocation?.let { add("${it.unique} distinct files · ${it.logical} logical bytes · ${it.allocated} allocated bytes") }
                    ?: add("Allocation unavailable")
                if (lines.isNotEmpty()) {
                    val label = if (mode) "Files ahead of progress" else "Files needing attention"
                    add("$label · ${page + 1}–$end of ${entries.size}")
                    addAll(lines)
                }
            }.joinToString("\n")
            CopyDetailValue(pageOwner, "Copy disk check and displayed files", text)
        }
    }
}

private const val MAX_LISTED = 20
