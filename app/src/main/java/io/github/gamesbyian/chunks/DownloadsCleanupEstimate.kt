package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.CleanupPhysicalObject
import io.github.gamesbyian.chunks.model.CleanupDisposition
import io.github.gamesbyian.chunks.model.StorageCleanupPreview
import io.github.gamesbyian.chunks.model.checkedByteTotal
import io.github.gamesbyian.chunks.storage.OwnedDownloadsReplace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal object DownloadsCleanup {
    data class Candidate(val operation: String, val name: String, val file: CleanupPhysicalObject)
    data class Report(val summary: String, val choices: List<Candidate>)

    fun plan(total: Int, copies: List<Candidate>): Report {
        val operations = HashSet<String>()
        val physicalFiles = HashSet<Pair<String, String>>()
        val choices = mutableListOf<Candidate>()
        for (copy in copies) {
            val file = copy.file
            if (!operations.add(copy.operation) || !physicalFiles.add(file.volumeId to file.physicalId))
                return Report("Duplicate receipts detected. No total available.", emptyList())
            if (StorageCleanupPreview.inspect(file).disposition == CleanupDisposition.SAFE_CANDIDATE)
                choices.add(copy)
        }
        if (choices.isEmpty()) return Report("No independent copies confirmed in these receipts.", emptyList())
        choices.sortByDescending { it.file.allocatedBytes }
        val totalBytes = choices.checkedByteTotal { it.file.allocatedBytes }
        val summary = buildList {
            add("Independent copies checked · ${choices.size} of $total")
            add(totalBytes?.let { "Estimated allocated space · $it bytes" } ?: "Total allocation unavailable")
            for (choice in choices) {
                val amount = choice.file.allocatedBytes?.let { "$it bytes" } ?: "allocation unknown"
                add("${choice.name} · $amount")
            }
            if (total > choices.size) add("${total - choices.size} receipts excluded by size or verification checks.")
            add("Space freed can differ. Check each export again to review removal.")
        }.joinToString("\n")
        return Report(summary, choices)
    }

    fun read(context: Context, inventory: DownloadsPublicationHistory.Inventory, current: () -> Boolean): Report? {
        val engine = LocalEngineHolder.current() ?: return null
        val fence = LocalMutationFence.revision
        val revision = fence.snapshot()
        fun valid() = current() && engine === LocalEngineHolder.current() &&
            fence.isCurrent(revision) && !fence.blocksMutations()
        if (!valid() || inventory.rows.size !in 1..12) return null
        val paths = DownloadsPublicationHistory.localSavePaths() ?: return null
        val copies = inventory.rows.mapNotNull { row ->
            if (!valid()) return null
            val evidence = row.recorded ?: return@mapNotNull null
            if (evidence.operationId != row.operationId) return null
            try {
                OwnedDownloadsReplace.allocation(context, evidence, paths) { !valid() }
                    ?.let { Candidate(row.operationId, evidence.requestedName, it) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        if (!valid() || paths != DownloadsPublicationHistory.localSavePaths() ||
            copies.isNotEmpty() && !OwnedDownloadsReplace.unclaimed(engine, copies.map { it.name }) ||
            !valid()) return null
        return plan(inventory.rows.size, copies)
    }
}

@Composable
internal fun DownloadsCleanupEstimate(inventory: DownloadsPublicationHistory.Inventory, select: (String) -> Unit, current: () -> Boolean) {
    val context = LocalContext.current.applicationContext
    val allowed by rememberUpdatedState(current)
    var reading by remember(inventory) { mutableStateOf(false) }
    var result by remember(inventory) { mutableStateOf<DownloadsCleanup.Report?>(null) }
    Text("Check the displayed Downloads copies up to 8 MiB each for a cleanup estimate. Reads file contents with the Local engine running. Nothing is deleted.")
    OutlinedButton({ result = null; reading = !reading }, Modifier.heightIn(min = 48.dp)) {
        Text(if (reading) "Cancel estimate" else "Estimate space in independent copies")
    }
    if (reading) LaunchedEffect(inventory) {
        val report = withContext(Dispatchers.IO) {
            val task = currentCoroutineContext()
            try { DownloadsCleanup.read(context, inventory) { task.isActive && allowed() } }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        if (allowed()) result = report ?: DownloadsCleanup.Report("Could not confirm Local file ownership. Check the engine and refresh.", emptyList())
        reading = false
    }
    val snapshot = result ?: return
    Text(snapshot.summary)
    if (snapshot.choices.isNotEmpty()) {
        Text("Safe for sharing at last check · Downloads/Chunks Exports. Choose one receipt to check again. Torrent files stay in place.")
        snapshot.choices.forEachIndexed { index, copy ->
            OutlinedButton(onClick = {
                if (allowed() && result === snapshot) select(copy.operation)
            }, modifier = Modifier.heightIn(min = 48.dp)) {
                val size = copy.file.allocatedBytes?.let { "$it bytes" } ?: "unknown allocation"
                Text("Review ${index + 1} · ${copy.name} · $size · ${copy.operation}")
            }
        }
    }
}
