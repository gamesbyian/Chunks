package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/**
 * Read-only names for the exact inventory and collection scope.
 * Transfer observations that only change progress do not restart preference reads.
 */
@Composable
internal fun rememberCollectionMemberships(
    store: TransferCollectionStore,
    scope: String,
    identities: Set<String>,
    editRevision: Int
): Map<String, List<String>>? {
    if (scope.isBlank() || identities.isEmpty()) return emptyMap()
    val result = remember(store, scope, identities) {
        mutableStateOf<Map<String, List<String>>?>(null)
    }
    LaunchedEffect(result, editRevision) {
        TransferCollectionStore.membershipRevision.collectLatest {
            result.value = withContext(Dispatchers.IO) {
                val worker = currentCoroutineContext()
                identities.associateWith { identity ->
                    worker.ensureActive()
                    store.forTransfer(scope, identity)
                }
            }
        }
    }
    return result.value
}

@Composable
internal fun rememberDeviceCollectionNames(
    transfers: List<LocalTransferStatus>,
    store: TransferCollectionStore,
    registeredNames: List<String>,
    editRevision: Int
): List<String> {
    val identities = remember(transfers) {
        transfers.mapNotNullTo(linkedSetOf()) { localTransferKey(it)?.storedIdentity() }
    }
    val memberships = rememberCollectionMemberships(
        store, TransferCollectionStore.LOCAL_ENGINE_SCOPE, identities, editRevision
    )
    return remember(registeredNames, memberships, identities) {
        CollectionNameRegistryRules.ordered(registeredNames + identities.flatMap { memberships?.get(it).orEmpty() })
    }
}
