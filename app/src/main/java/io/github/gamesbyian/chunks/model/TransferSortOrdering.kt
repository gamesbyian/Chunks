package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.l10n.tr

/**
 * Shared ordering rules for every Transfers list (local, server and the
 * combined catalog): each sort key reverses, unknown facts stay last in BOTH
 * directions, and ties fall back to a fixed identity order that does not
 * flip with the direction toggle.
 */
internal object TransferSortOrdering {
    fun reversed(direction: UnifiedSortDirection): UnifiedSortDirection =
        if (direction == UnifiedSortDirection.ASCENDING) UnifiedSortDirection.DESCENDING
        else UnifiedSortDirection.ASCENDING

    /** Null means UNKNOWN and sorts after every known value regardless of [direction]. */
    fun <T : Comparable<T>> compareKnown(a: T?, b: T?, direction: UnifiedSortDirection): Int {
        if (a == null) return if (b == null) 0 else 1
        if (b == null) return -1
        val result = a.compareTo(b)
        return if (direction == UnifiedSortDirection.ASCENDING) result else -result
    }

    fun compareNames(a: String, b: String, direction: UnifiedSortDirection): Int {
        val result = String.CASE_INSENSITIVE_ORDER.compare(a, b)
        return if (direction == UnifiedSortDirection.ASCENDING) result else -result
    }

    /** Single-client ordering uses its displayed names for ties, then its stable client identifier. */
    class QueueRow<T>(val item: T, val displayName: String, val value: Long?, val clientId: String)

    fun <T> singleQueue(
        rows: Sequence<QueueRow<T>>,
        kind: Kind,
        direction: UnifiedSortDirection,
        checkActive: () -> Unit
    ): List<T> {
        val comparator = Comparator<QueueRow<T>> { left, right ->
            checkActive()
            val primary = if (kind == Kind.NAME) compareNames(left.displayName, right.displayName, direction)
            else compareKnown(left.value, right.value, direction)
            if (primary != 0) primary
            else compareNames(left.displayName, right.displayName, UnifiedSortDirection.ASCENDING).takeIf { it != 0 }
                ?: left.clientId.compareTo(right.clientId)
        }
        return rows.sortedWith(comparator).map { it.item }.toList()
    }

    /**
     * Plain-language direction for a sort key, so the toggle never reads as a
     * bare arrow. Text keys read A–Z/Z–A; measured keys say which end is first.
     */
    fun label(kind: Kind, direction: UnifiedSortDirection): String {
        val ascending = direction == UnifiedSortDirection.ASCENDING
        return when (kind) {
            Kind.NAME -> if (ascending) tr("model.transfer_sort_ordering.a_z", "A–Z") else tr("model.transfer_sort_ordering.z_a", "Z–A")
            Kind.SIZE -> if (ascending) tr("model.transfer_sort_ordering.smallest_first", "Smallest first") else tr("common.largest_first", "Largest first")
            Kind.PROGRESS -> if (ascending) tr("model.transfer_sort_ordering.least_complete_first", "Least complete first") else tr("model.transfer_sort_ordering.most_complete_first",
                "Most complete first")
            Kind.SPEED -> if (ascending) tr("model.transfer_sort_ordering.slowest_first", "Slowest first") else tr("common.fastest_first", "Fastest first")
            Kind.PEERS -> if (ascending) tr("model.transfer_sort_ordering.fewest_peers_first", "Fewest peers first") else tr("model.transfer_sort_ordering.most_peers_first", "Most peers first")
            Kind.RATIO -> if (ascending) tr("model.transfer_sort_ordering.lowest_ratio_first", "Lowest ratio first") else tr("model.transfer_sort_ordering.highest_ratio_first",
                "Highest ratio first")
            Kind.REMAINING -> if (ascending) tr("model.transfer_sort_ordering.least_left_first", "Least left first") else tr("model.transfer_sort_ordering.most_left_first", "Most left first")
            Kind.SEEDS -> if (ascending) tr("model.transfer_sort_ordering.fewest_seeds_first", "Fewest seeds first") else tr("model.transfer_sort_ordering.most_seeds_first", "Most seeds first")
            Kind.AVAILABILITY -> if (ascending) tr("model.transfer_sort_ordering.scarcest_first", "Scarcest first") else tr("model.transfer_sort_ordering.most_available_first",
                "Most available first")
            Kind.TIME_LEFT -> if (ascending) tr("model.transfer_sort_ordering.soonest_first", "Soonest first") else tr("model.transfer_sort_ordering.longest_first", "Longest first")
            Kind.UPLOADED -> if (ascending) tr("model.transfer_sort_ordering.least_sent_first", "Least sent first") else tr("model.transfer_sort_ordering.most_sent_first", "Most sent first")
            Kind.ACTIVE -> if (ascending) tr("model.transfer_sort_ordering.longest_ago_first", "Longest ago first") else tr("model.transfer_sort_ordering.most_recent_first", "Most recent first")
            Kind.QUEUE -> if (ascending) tr("model.transfer_sort_ordering.front_of_the_queue_first", "Front of the queue first") else tr("model.transfer_sort_ordering.back_of_the_queue_first",
                "Back of the queue first")
            Kind.ADDED -> if (ascending) tr("model.transfer_sort_ordering.oldest_first", "Oldest first") else tr("model.transfer_sort_ordering.newest_first", "Newest first")
        }
    }

    enum class Kind { NAME, SIZE, PROGRESS, SPEED, PEERS, ADDED, RATIO, REMAINING, SEEDS, AVAILABILITY, TIME_LEFT, UPLOADED, ACTIVE, QUEUE }

    /** Text keys start A–Z, and waits start with the shortest. Other measured keys start with the largest value. */
    fun naturalDirection(kind: Kind): UnifiedSortDirection =
        if (kind == Kind.NAME || kind == Kind.TIME_LEFT || kind == Kind.QUEUE) UnifiedSortDirection.ASCENDING else UnifiedSortDirection.DESCENDING
}
