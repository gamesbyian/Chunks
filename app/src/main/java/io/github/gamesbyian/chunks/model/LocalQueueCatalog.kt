package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/** Local queue is observed data: searching/sorting must never call libtorrent. */
internal enum class LocalQueueFilter(private val labelMessage: Message) {
    ALL(message("common.all", "All")), RUNNING(message("common.running", "Running")), STOPPED(message("common.stopped_2", "Stopped")),
    COMPLETE(message("common.complete", "Complete")), NEEDS_ATTENTION(message("model.local_queue_catalog.attention", "Attention"));
    val label: String get() = labelMessage.text
}

internal enum class LocalQueueOrder(private val labelMessage: Message, val kind: TransferSortOrdering.Kind) {
    NAME(message("common.name", "Name"), TransferSortOrdering.Kind.NAME),
    PROGRESS(message("common.progress", "Progress"), TransferSortOrdering.Kind.PROGRESS),
    SIZE(message("common.size", "Size"), TransferSortOrdering.Kind.SIZE),
    PEERS(message("common.peers_2", "Peers"), TransferSortOrdering.Kind.PEERS),
    ADDED(message("common.added", "Added"), TransferSortOrdering.Kind.ADDED);
    val label: String get() = labelMessage.text

    val naturalDirection: UnifiedSortDirection get() = TransferSortOrdering.naturalDirection(kind)
    fun directionLabel(direction: UnifiedSortDirection): String = TransferSortOrdering.label(kind, direction)
}

internal object LocalQueueCatalog {
    fun visible(
        items: List<LocalTransferStatus>,
        search: String,
        filter: LocalQueueFilter,
        order: LocalQueueOrder,
        direction: UnifiedSortDirection = order.naturalDirection,
        checkActive: () -> Unit = {},
        /** Confirmed media match title (local presentation data), searchable like a name. */
        mediaTitle: (LocalTransferStatus) -> String? = { null },
        // Keep last: callers pass the display-name lambda as a trailing lambda.
        displayName: (LocalTransferStatus) -> String = { it.name }
    ): List<LocalTransferStatus> {
        val matcher = LocalSearchQuery(search, LocalSearchQuery.Domain.TRANSFERS)
        // Metadata-less jobs have unknown size and progress. Project the sort value once per match.
        fun known(item: LocalTransferStatus): Long? = when (order) {
            LocalQueueOrder.NAME -> null
            LocalQueueOrder.PROGRESS -> item.progressPpm.toLong().takeIf { item.metadataKnown }
            LocalQueueOrder.SIZE -> item.wantedBytes.takeIf { item.metadataKnown && it >= 0 }
            LocalQueueOrder.PEERS -> item.peers.toLong().takeIf { it >= 0 }
            LocalQueueOrder.ADDED -> item.addedAtEpochMillis
        }
        val matching = items.asSequence().filter { item ->
            checkActive()
            when (filter) {
                LocalQueueFilter.ALL -> true
                LocalQueueFilter.RUNNING -> !item.stopped && when (item.state) {
                    LocalTransferState.DOWNLOADING,
                    LocalTransferState.DOWNLOADING_METADATA,
                    LocalTransferState.CHECKING,
                    LocalTransferState.FINISHED,
                    LocalTransferState.SEEDING -> true
                    LocalTransferState.UNKNOWN -> false
                }
                LocalQueueFilter.STOPPED -> item.stopped
                LocalQueueFilter.COMPLETE -> item.metadataKnown &&
                    item.wantedBytes > 0 && item.progressPpm >= 1_000_000
                LocalQueueFilter.NEEDS_ATTENTION -> !item.error.isNullOrBlank() ||
                    (!item.metadataKnown && item.stopped)
            }
        }.mapNotNull { item ->
            val label = displayName(item)
            val matches = matcher.matchesTransfer(
                item.verifiedV2Identity?.let { it.v1 ?: requireNotNull(it.v2) } ?: item.infoHash,
                label, item.name, item.savePath, item.verifiedV2Identity?.v2
            ) { mediaTitle(item) }
            if (matches) TransferSortOrdering.QueueRow(item, label, known(item), item.infoHash) else null
        }
        return TransferSortOrdering.singleQueue(matching, order.kind, direction, checkActive)
    }
}
