package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

internal data class CollectionMembershipOwner(val scope: String, val identity: String)

/** One cancellable, read-only projection for the exact roster and membership revision. */
@Composable
internal fun <K> rememberCollectionMemberships(
    store: TransferCollectionStore,
    requests: Map<K, CollectionMembershipOwner>
): Map<K, List<String>>? {
    if (requests.isEmpty()) return emptyMap()
    val revision by TransferCollectionStore.membershipRevision.collectAsState()
    val result = remember(store, requests, revision) { mutableStateOf<Map<K, List<String>>?>(null) }
    LaunchedEffect(store, requests, revision) {
        result.value = try {
            withContext(Dispatchers.IO) {
                val worker = currentCoroutineContext()
                val inventory = store.inventory()
                buildMap<K, List<String>> {
                    for ((key, owner) in requests) {
                        worker.ensureActive()
                        val names = inventory.forTransfer(owner.scope, owner.identity)
                        if (names.isNotEmpty()) put(key, names)
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            emptyMap()
        }
    }
    return result.value
}

@Composable
internal fun rememberCollectionMemberships(
    store: TransferCollectionStore, scope: String, identities: Set<String>
): Map<String, List<String>>? {
    val requests = remember(scope, identities) {
        if (scope.isBlank()) emptyMap()
        else identities.associateWith { CollectionMembershipOwner(scope, it) }
    }
    return rememberCollectionMemberships(store, requests)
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
