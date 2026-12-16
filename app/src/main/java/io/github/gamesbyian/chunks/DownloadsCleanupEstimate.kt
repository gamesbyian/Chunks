package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.CleanupPhysicalObject
import io.github.gamesbyian.chunks.model.StorageCleanupPreview
import io.github.gamesbyian.chunks.storage.OwnedDownloadsReplace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal object DownloadsCleanup {
    fun describe(total: Int, copies: List<Pair<String, CleanupPhysicalObject>>): String {
        val distinct = copies.map { it.second.volumeId to it.second.physicalId }.toSet()
        if (distinct.size != copies.size) return "Multiple receipts refer to the same file. No total available."
        if (copies.isEmpty()) return "No independent copies confirmed in these receipts."
        val estimate = StorageCleanupPreview.inspectBatch(copies.map { it.second })
        return buildList {
            add("Independent copies checked · ${copies.size} of $total")
            add(estimate.potentialReleasedBytes?.let { "Estimated allocated space · $it bytes" }
                ?: "Total allocation unavailable")
            for ((index, item) in estimate.items.withIndex()) {
                val amount = item.potentialReleasedBytes?.let { "$it bytes" } ?: "allocation unknown"
                add("${copies[index].first} · $amount")
            }
            if (total > copies.size) add("${total - copies.size} receipts excluded by size or verification checks.")
            add("Space freed can differ. Check each export again to review removal.")
        }.joinToString("\n")
    }

    fun read(context: Context, inventory: DownloadsPublicationHistory.Inventory, current: () -> Boolean): String? {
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
                OwnedDownloadsReplace.allocation(context, evidence, paths)?.let { evidence.requestedName to it }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        if (!valid() || paths != DownloadsPublicationHistory.localSavePaths() ||
            copies.isNotEmpty() && !OwnedDownloadsReplace.unclaimed(engine, copies.map { it.first }) ||
            !valid()) return null
        return describe(inventory.rows.size, copies)
    }
}

@Composable
internal fun DownloadsCleanupEstimate(inventory: DownloadsPublicationHistory.Inventory, current: () -> Boolean) {
    val context = LocalContext.current.applicationContext
    val allowed by rememberUpdatedState(current)
    var reading by remember(inventory) { mutableStateOf(false) }
    var result by remember(inventory) { mutableStateOf<String?>(null) }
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
        if (allowed()) result = report ?: "Could not confirm Local file ownership. Check the engine and refresh."
        reading = false
    }
    result?.let { Text(it) }
}
