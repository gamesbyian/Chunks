package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.model.LocalQueueCatalog
import io.github.gamesbyian.chunks.model.LocalQueueFilter
import io.github.gamesbyian.chunks.model.LocalQueueOrder
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** No result is displayed after changing the query or its exact authorized inputs. */
@Composable
internal fun <T : Any> rememberTransferInventorySearch(
    rawQuery: String,
    candidateCount: Int,
    vararg inputs: Any?,
    search: (() -> Unit) -> T
): T? {
    // Bound synchronous work for small interactive inventories. Larger lists
    // relinquish the UI thread and cancel at the next observed transfer.
    if (rawQuery.isBlank() || candidateCount <= 128) {
        return remember(rawQuery, *inputs) { search {} }
    }
    val result = remember(rawQuery, *inputs) { mutableStateOf<T?>(null) }
    LaunchedEffect(result) {
        result.value = withContext(Dispatchers.Default) {
            val worker = currentCoroutineContext()
            search { worker.ensureActive() }
        }
    }
    return result.value
}

@Composable
internal fun TransferSearchPending() {
    Text("Searching transfers…", style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
internal fun rememberLocalTransferSearch(
    transfers: List<LocalTransferStatus>,
    search: String,
    filter: LocalQueueFilter,
    order: LocalQueueOrder,
    direction: UnifiedSortDirection,
    aliasRevision: Int,
    mediaTitles: Map<MediaTransferKey, String>,
    displayName: (LocalTransferStatus) -> String
): List<LocalTransferStatus>? =
    rememberTransferInventorySearch(search, transfers.size, transfers, filter, order, direction, aliasRevision, mediaTitles) { checkActive ->
        LocalQueueCatalog.visible(transfers, search, filter, order, direction, checkActive,
            displayName = displayName,
            mediaTitle = { transfer -> localTransferKey(transfer.infoHash)?.let { mediaTitles[MediaTransferKey.of(it)] } })
    }
