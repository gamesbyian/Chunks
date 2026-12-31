package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.CollectionMembershipFilter
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private data class CombinedCollectionLoad(
    val requests: Set<CombinedAliasRequest>, val revision: Long,
    val memberships: Map<UnifiedTransferKey, List<String>>
)

/**
 * Device-local collection names for the exact rows shown, read off the UI thread from the same
 * authorized owner scopes as display names (a locked or unauthorized client contributes nothing).
 * Null until the current rows' memberships are read. View-only: nothing is written.
 */
@Composable
internal fun rememberCombinedCollections(
    context: Context,
    sources: List<EnvironmentTransferSnapshot>,
    scopes: Map<EnvironmentId, String>
): Map<UnifiedTransferKey, List<String>>? {
    val requests = remember(sources, scopes) { CombinedAliasProjection.requests(sources, scopes) }
    val revision by TransferCollectionStore.membershipRevision.collectAsState()
    var loaded by remember { mutableStateOf<CombinedCollectionLoad?>(null) }
    LaunchedEffect(context, requests, revision) {
        if (requests.isEmpty()) {
            loaded = CombinedCollectionLoad(requests, revision, emptyMap())
            return@LaunchedEffect
        }
        val found = try {
            withContext(Dispatchers.IO) {
                val worker = currentCoroutineContext()
                val inventory = TransferCollectionStore(context).inventory()
                buildMap<UnifiedTransferKey, List<String>> {
                    requests.forEach { request ->
                        worker.ensureActive()
                        val names = inventory.forTransfer(request.aliasScope, request.key.storedIdentity())
                        if (names.isNotEmpty()) put(request.key, names)
                    }
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            emptyMap()
        }
        loaded = CombinedCollectionLoad(requests, revision, found)
    }
    return loaded?.takeIf { it.requests == requests && it.revision == revision }?.memberships
}

/** Collection chips for the Transfers view options; hidden when no shown transfer is in a collection. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CombinedCollectionChips(
    memberships: Map<UnifiedTransferKey, List<String>>?,
    selected: String?,
    onSelect: (String?) -> Unit
) {
    val choices = remember(memberships) { CollectionMembershipFilter.choices(memberships.orEmpty().values) }
    if (choices.isEmpty() && selected == null) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Collections", style = MaterialTheme.typography.labelLarge)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            FilterChip(selected = selected == null, onClick = { onSelect(null) },
                label = { Text("Any collection") }, modifier = Modifier.heightIn(min = 48.dp))
            val shown = if (selected != null && choices.none { it.first.equals(selected, ignoreCase = true) })
                choices + (selected to 0) else choices
            shown.forEach { (name, count) ->
                val chosen = name.equals(selected, ignoreCase = true)
                FilterChip(selected = chosen, onClick = { onSelect(if (chosen) null else name) },
                    label = { Text("$name · $count") },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("transfers-collection-chip"))
            }
        }
    }
}
