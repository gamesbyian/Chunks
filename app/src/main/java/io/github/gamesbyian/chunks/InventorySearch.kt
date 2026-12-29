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
import io.github.gamesbyian.chunks.model.CollectionMembershipFilter
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.LocalQueueCatalog
import io.github.gamesbyian.chunks.model.LocalSearchQuery
import io.github.gamesbyian.chunks.model.UnifiedTransferCatalog
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.model.UnifiedTransferQueryResult
import io.github.gamesbyian.chunks.model.LocalQueueFilter
import io.github.gamesbyian.chunks.model.LocalQueueOrder
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val IMMEDIATE_TRANSFER_COUNT = 128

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
    if (rawQuery.isBlank() || candidateCount <= IMMEDIATE_TRANSFER_COUNT) {
        return remember(rawQuery, *inputs) { search {} }
    }
    return rememberBackgroundInventorySearch(rawQuery, *inputs, search = search)
}

/** Drop the previous result slot and cancel its work when the query or observed inputs change. */
@Composable
private fun <T : Any> rememberBackgroundInventorySearch(
    rawQuery: String,
    vararg inputs: Any?,
    search: (() -> Unit) -> T
): T? {
    val result = remember(rawQuery, *inputs) { mutableStateOf<T?>(null) }
    LaunchedEffect(result) {
        result.value = withContext(Dispatchers.Default) {
            val worker = currentCoroutineContext()
            search { worker.ensureActive() }
        }
    }
    return result.value
}

/**
 * Stable read-only search into an already observed per-transfer file inventory.
 * Returned indices always refer to ORIGINAL provider positions, so file
 * mutation adapters never receive a filtered-list position as authority.
 */
internal fun matchingFileIndices(
    paths: List<String>, rawQuery: String, checkActive: () -> Unit = {}
): List<Int> {
    val query = LocalSearchQuery(rawQuery, LocalSearchQuery.Domain.FILES)
    if (query.isBlank) return paths.indices.toList()
    return paths.indices.filter { index ->
        checkActive()
        query.cost(paths[index]) != null
    }
}

/** Null is a pending search. A changed inventory or query gets a new result slot. */
@Composable
internal fun rememberMatchingFileIndices(paths: List<String>, rawQuery: String): List<Int>? {
    if (rawQuery.isBlank()) return remember(paths.size) { paths.indices.toList() }
    return rememberBackgroundInventorySearch(rawQuery, paths) { checkActive ->
        matchingFileIndices(paths, rawQuery, checkActive)
    }
}

@Composable
internal fun TransferSearchPending() {
    Text("Searching transfers…", style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

/** Drop previous names immediately when confirmed owners or stored aliases change. */
@Composable
internal fun rememberLocalTransferAliases(
    transfers: List<LocalTransferStatus>,
    aliasStore: TransferAliasStore,
    aliasRevision: Int
): Map<String, String> {
    val aliasRequests = remember(transfers) {
        transfers.mapNotNullTo(linkedSetOf()) { transfer ->
            localTransferKey(transfer)?.let { CombinedAliasRequest(it, TransferCollectionStore.LOCAL_ENGINE_SCOPE) }
        }
    }
    val localAliases = remember(aliasRequests, aliasRevision, TransferAliasStore.revision) {
        mutableStateOf(emptyMap<String, String>())
    }
    LaunchedEffect(aliasRequests, aliasRevision, TransferAliasStore.revision) {
        localAliases.value = withContext(Dispatchers.IO) {
            try {
                aliasStore.getBatch(aliasRequests).mapKeys { it.key.key.storedIdentity() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) { emptyMap() }
        }
    }
    return localAliases.value
}

/** Read each exact alias once for this account and set of inventory identities. */
@Composable
internal fun rememberRemoteTransferAliases(
    aliasStore: TransferAliasStore,
    scope: String,
    identities: Set<String>,
    editRevision: Int
): Map<String, String>? {
    if (scope.isBlank() || identities.isEmpty()) return emptyMap()
    val revision = TransferAliasStore.revision
    val aliases = remember(aliasStore, scope, identities, editRevision, revision) {
        mutableStateOf<Map<String, String>?>(null)
    }
    LaunchedEffect(aliases) {
        aliases.value = withContext(Dispatchers.IO) {
            val worker = currentCoroutineContext()
            aliasStore.getBatch(scope, identities) { worker.ensureActive() }
        }
    }
    return aliases.value
}

@Composable
internal fun rememberLocalTransferSearch(
    transfers: List<LocalTransferStatus>,
    search: String,
    filter: LocalQueueFilter,
    order: LocalQueueOrder,
    direction: UnifiedSortDirection,
    aliases: Map<String, String>,
    mediaTitles: Map<MediaTransferKey, String>
): List<LocalTransferStatus>? =
    rememberTransferInventorySearch(search, transfers.size, transfers, filter, order, direction, aliases, mediaTitles) { checkActive ->
        LocalQueueCatalog.visible(transfers, search, filter, order, direction, checkActive,
            displayName = { transfer -> localTransferKey(transfer)?.let { aliases[it.storedIdentity()] } ?: transfer.name },
            mediaTitle = { transfer -> localTransferKey(transfer)?.let { mediaTitles[MediaTransferKey.of(it)] } })
    }


private data class CombinedSearchCandidate(
    val key: UnifiedTransferKey, val name: String, val originalName: String, val mediaTitle: String?
)

/**
 * Search membership is based on names and exact keys. Changes to traffic,
 * progress and other observations only update the current sort and filters.
 */
@Composable
internal fun rememberCombinedTransferSearch(
    sources: List<EnvironmentTransferSnapshot>,
    query: UnifiedTransferQuery,
    mediaTitles: Map<MediaTransferKey, String>,
    /** Device-local collection names per exact row; null while still loading. Searchable like a name. */
    collections: Map<UnifiedTransferKey, List<String>>? = emptyMap(),
    /** A chosen collection narrows the view (nested collections included); null shows every row. */
    collection: String? = null,
    /** Browsing type per exact row; null while still being worked out. */
    types: Map<UnifiedTransferKey, io.github.gamesbyian.chunks.media.MediaTypeGroup>? = emptyMap(),
    /** A chosen type narrows the view; null shows every row. */
    type: io.github.gamesbyian.chunks.media.MediaTypeGroup? = null,
    /** One of the clients' own labels narrows the view to the transfers that have it. */
    label: String? = null
): UnifiedTransferQueryResult? {
    // A choice cannot be applied before the rows' memberships or types are known: show the pending state.
    if (collection != null && collections == null) return null
    if (type != null && types == null) return null
    val names = collections.orEmpty()
    fun searchable(key: UnifiedTransferKey, title: String?): String? =
        (listOfNotNull(title) + names[key].orEmpty()).takeIf { it.isNotEmpty() }?.joinToString(" · ")
    val typed = types.orEmpty()
    val labelled = remember(sources, label) {
        if (label == null) null else sources.flatMap { it.transfers }.filter { label in it.clientLabels.orEmpty() }.mapTo(mutableSetOf()) { it.key }
    }
    val include: ((UnifiedTransferKey) -> Boolean)? = if (collection == null && type == null && labelled == null) null else { key ->
        CollectionMembershipFilter.matches(collection, names[key].orEmpty()) && (type == null || typed[key] == type) &&
            (labelled == null || key in labelled)
    }
    if (query.search.isBlank() || sources.sumOf { it.transfers.size } <= IMMEDIATE_TRANSFER_COUNT) {
        return remember(sources, query, mediaTitles, names, collection, typed, type, labelled) {
            UnifiedTransferCatalog.query(sources, query, mediaTitle = { searchable(it, mediaTitles[MediaTransferKey.of(it)]) }, include = include)
        }
    }
    val candidates = remember(sources, query.scope, mediaTitles, names) {
        UnifiedTransferCatalog.pending(sources, query.scope).sources.flatMap { source ->
            source.transfers.map { row ->
                CombinedSearchCandidate(row.key, row.displayName, row.originalName,
                    row.searchableWith(row.privateRecordKey?.let { searchable(it, mediaTitles[MediaTransferKey.of(it)]) }))
            }
        }
    }
    val matches = rememberTransferInventorySearch<Set<UnifiedTransferKey>>(query.search, candidates.size, candidates) { checkActive ->
        val matcher = LocalSearchQuery(query.search, LocalSearchQuery.Domain.TRANSFERS)
        buildSet<UnifiedTransferKey> {
            candidates.forEach { row ->
                checkActive()
                if (matcher.matchesTransfer(row.key.identity.v1 ?: row.key.infoHash, row.name, row.originalName, v2 = row.key.identity.v2) { row.mediaTitle }) add(row.key)
            }
        }
    } ?: return null
    return remember(sources, query, matches, names, collection, typed, type, labelled) {
        UnifiedTransferCatalog.query(sources, query, searchMatches = matches, include = include)
    }
}
