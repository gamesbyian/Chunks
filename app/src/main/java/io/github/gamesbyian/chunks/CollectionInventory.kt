package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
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
    identities: Set<String>
): Map<String, List<String>>? {
    if (scope.isBlank() || identities.isEmpty()) return emptyMap()
    val result = remember(store, scope, identities) {
        mutableStateOf<Map<String, List<String>>?>(null)
    }
    LaunchedEffect(result) {
        TransferCollectionStore.membershipRevision.collectLatest {
            result.value = withContext(Dispatchers.IO) {
                val worker = currentCoroutineContext()
                val inventory = store.inventory()
                identities.associateWith { identity ->
                    worker.ensureActive()
                    inventory.forTransfer(scope, identity)
                }
            }
        }
    }
    return result.value
}

@Composable
internal fun rememberDeviceCollectionNames(
    identities: List<String>,
    store: TransferCollectionStore,
    registeredNames: List<String>
): List<String> {
    val distinctIdentities = remember(identities) { identities.toSet() }
    val memberships = rememberCollectionMemberships(
        store, TransferCollectionStore.LOCAL_ENGINE_SCOPE, distinctIdentities
    )
    val names = remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(registeredNames, memberships, identities) {
        if (memberships != null) {
            names.value = withContext(Dispatchers.Default) {
                CollectionMembershipRules.ordered(registeredNames + identities.flatMap { memberships[it].orEmpty() })
            }
        }
    }
    return names.value
}
