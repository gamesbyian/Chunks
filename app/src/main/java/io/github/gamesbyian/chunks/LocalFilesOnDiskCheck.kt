package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
    check: (File, List<LocalTransferFile>) -> LocalFileDiskCheck.Report? = ::checkLocalAllocation
) {
    // A result describes one folder and one file mapping; progress refreshes keep it,
    // but a different save folder or file layout clears it rather than showing a stale check.
    val layout = remember(files) { files.map { Triple(it.index, it.path, it.sizeBytes) } }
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
        report?.let { result -> DiskCheckResults(result) }
    }
}

@Composable
private fun DiskCheckResults(result: LocalFileDiskCheck.Report) {
    val problems = remember(result) { result.problems }
    var start by remember(result) { mutableStateOf(0) }
    val end = minOf(start + MAX_LISTED, problems.size)
    val touch = Modifier.heightIn(min = 48.dp)
    Column {
        Text(remember(result) { result.summary() }, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        result.allocation?.let { usage ->
            Text("Listed files · ${usage.unique} distinct files · ${usage.logical} logical bytes · ${usage.allocated} allocated bytes")
            if (usage.otherLinks) Text("Some files have other hardlinks outside this list.")
            Text("Allocation excludes unlisted files and partfiles. Shared blocks can reduce the space a removal would free.")
        } ?: Text("Allocation for the listed files is unavailable.")
        if (problems.size > MAX_LISTED) {
            Text("Files needing attention · ${start + 1}–$end of ${problems.size}",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            OutlinedButton({ start -= MAX_LISTED }, touch, enabled = start > 0) { Text("Previous problems") }
            OutlinedButton({ start += MAX_LISTED }, touch, enabled = end < problems.size) { Text("Next problems") }
        }
        for (index in start until end) {
            val entry = problems[index]
            val sizes = entry.observedBytes?.let { " · $it bytes on disk · ${entry.file.sizeBytes} expected" }.orEmpty()
            Text("• ${entry.file.path} · ${entry.status.label}$sizes", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private const val MAX_LISTED = 20
