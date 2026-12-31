package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Proposed qBittorrent topics cannot display or replace a prior document's name. */
internal val UnifiedTransferObservation.aliasOwner: UnifiedTransferKey?
    get() = privateRecordKey?.takeUnless { qbittorrentRegistration != null && metadataPending != false }

/**
 * Presentation-only lookup identity. A torrent hash without its environment and
 * authenticated alias scope can never select the right user's label.
 */
internal data class CombinedAliasRequest(
    val key: UnifiedTransferKey,
    val aliasScope: String
) {
    init { require(aliasScope.isNotBlank()) { tr("transfer_alias_projection.alias_lookups_need_an_explicit_environment_scope",
        "Alias lookups need an explicit environment scope") } }
}

/**
 * Pure read-only alias projection. Disk access belongs to the asynchronous
 * alias loader, never composition, LazyColumn or a transfer-row callback.
 */
internal object CombinedAliasProjection {
    fun requests(
        sources: List<EnvironmentTransferSnapshot>,
        scopes: Map<EnvironmentId, String>
    ): Set<CombinedAliasRequest> = buildSet {
        sources.forEach { source ->
            if (source.availability == EnvironmentAvailability.LOCKED) return@forEach
            val scope = scopes[source.environment]?.takeIf { it.isNotBlank() } ?: return@forEach
            source.transfers.forEach { row ->
                row.aliasOwner?.let { add(CombinedAliasRequest(it, scope)) }
            }
        }
    }

    fun apply(
        sources: List<EnvironmentTransferSnapshot>,
        scopes: Map<EnvironmentId, String>,
        aliases: Map<CombinedAliasRequest, String>
    ): List<EnvironmentTransferSnapshot> {
        if (aliases.isEmpty()) return sources
        return sources.map { source ->
            if (source.availability == EnvironmentAvailability.LOCKED) return@map source
            val scope = scopes[source.environment]?.takeIf { it.isNotBlank() } ?: return@map source
            source.copy(transfers = source.transfers.map { row ->
                val alias = row.aliasOwner?.let { aliases[CombinedAliasRequest(it, scope)] }
                if (alias == null) row else row.copy(displayName = alias)
            })
        }
    }
}

/** A result belongs to the exact inventory, account witness and alias revision that requested it. */
@Composable
private fun <K> rememberInventoryAliasRead(
    source: Any,
    requests: Set<K>,
    witness: Any?,
    read: (() -> Unit) -> Map<K, String>
): Map<K, String>? {
    if (requests.isEmpty()) return emptyMap()
    val result = remember(source, requests, witness, TransferAliasStore.revision) {
        mutableStateOf<Map<K, String>?>(null)
    }
    LaunchedEffect(result) {
        result.value = try {
            withContext(Dispatchers.IO) {
                val worker = currentCoroutineContext()
                read { worker.ensureActive() }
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
internal fun rememberCombinedInventoryAliases(
    context: Context,
    requests: Set<CombinedAliasRequest>,
    witness: Any
): Map<CombinedAliasRequest, String> =
    rememberInventoryAliasRead(context, requests, witness) { TransferAliasStore(context).getBatch(requests, it) }.orEmpty()

@Composable
internal fun rememberLocalTransferAliases(
    transfers: List<LocalTransferStatus>,
    store: TransferAliasStore,
    editRevision: Int
): Map<String, String> {
    val requests = remember(transfers) {
        transfers.mapNotNullTo(linkedSetOf()) { localTransferKey(it)?.storedIdentity() }
    }
    return rememberInventoryAliasRead(store, requests, editRevision) {
        store.getBatch(TransferCollectionStore.LOCAL_ENGINE_SCOPE, requests, it)
    }.orEmpty()
}

@Composable
internal fun rememberRemoteTransferAliases(
    store: TransferAliasStore,
    scope: String,
    identities: Set<String>,
    editRevision: Int
): Map<String, String>? {
    if (scope.isBlank()) return emptyMap()
    return rememberInventoryAliasRead(store, identities, scope to editRevision) { store.getBatch(scope, identities, it) }
}
