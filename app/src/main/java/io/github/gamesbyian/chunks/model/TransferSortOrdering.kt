package io.github.gamesbyian.chunks.model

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
            Kind.NAME -> if (ascending) "A–Z" else "Z–A"
            Kind.SIZE -> if (ascending) "Smallest first" else "Largest first"
            Kind.PROGRESS -> if (ascending) "Least complete first" else "Most complete first"
            Kind.SPEED -> if (ascending) "Slowest first" else "Fastest first"
            Kind.PEERS -> if (ascending) "Fewest peers first" else "Most peers first"
            Kind.RATIO -> if (ascending) "Lowest ratio first" else "Highest ratio first"
            Kind.REMAINING -> if (ascending) "Least left first" else "Most left first"
            Kind.SEEDS -> if (ascending) "Fewest seeds first" else "Most seeds first"
            Kind.AVAILABILITY -> if (ascending) "Scarcest first" else "Most available first"
            Kind.TIME_LEFT -> if (ascending) "Soonest first" else "Longest first"
            Kind.UPLOADED -> if (ascending) "Least sent first" else "Most sent first"
            Kind.ACTIVE -> if (ascending) "Longest ago first" else "Most recent first"
            Kind.QUEUE -> if (ascending) "Front of the queue first" else "Back of the queue first"
            Kind.ADDED -> if (ascending) "Oldest first" else "Newest first"
        }
    }

    enum class Kind { NAME, SIZE, PROGRESS, SPEED, PEERS, ADDED, RATIO, REMAINING, SEEDS, AVAILABILITY, TIME_LEFT, UPLOADED, ACTIVE, QUEUE }

    /** Text keys start A–Z, and waits start with the shortest. Other measured keys start with the largest value. */
    fun naturalDirection(kind: Kind): UnifiedSortDirection =
        if (kind == Kind.NAME || kind == Kind.TIME_LEFT || kind == Kind.QUEUE) UnifiedSortDirection.ASCENDING else UnifiedSortDirection.DESCENDING
}
