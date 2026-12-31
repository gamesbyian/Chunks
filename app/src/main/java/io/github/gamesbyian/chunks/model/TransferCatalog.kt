package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.organize.Classifier
import io.github.gamesbyian.chunks.organize.Suggestion
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

enum class TransferFilter(private val labelMessage: Message) {
    ALL(message("common.all", "All")), ACTIVE(message("common.start_set", "Start set")), TRANSFERRING(message("model.transfer_catalog.traffic_now", "Traffic now")),
    ZERO_DOWNLOAD(message("model.transfer_catalog.0_b_s_down", "0 B/s down")), COMPLETE(message("common.complete", "Complete")), STOPPED(message("common.stopped_2", "Stopped")),
    NEEDS_SORTING(message("model.transfer_catalog.needs_sorting", "Needs sorting"));
    val label: String get() = labelMessage.text
}

enum class TransferOrder(private val labelMessage: Message, internal val kind: TransferSortOrdering.Kind) {
    NAME(message("common.name", "Name"), TransferSortOrdering.Kind.NAME),
    PROGRESS(message("common.progress", "Progress"), TransferSortOrdering.Kind.PROGRESS),
    SIZE(message("common.size", "Size"), TransferSortOrdering.Kind.SIZE),
    /** Observed download rate. */
    SPEED(message("model.transfer_catalog.speed", "Speed"), TransferSortOrdering.Kind.SPEED);
    val label: String get() = labelMessage.text

    val naturalDirection: UnifiedSortDirection get() = TransferSortOrdering.naturalDirection(kind)
    fun directionLabel(direction: UnifiedSortDirection): String = TransferSortOrdering.label(kind, direction)
}

object TransferCatalog {
    fun visible(
        items: List<RemoteTransfer>,
        query: String,
        filter: TransferFilter,
        order: TransferOrder,
        direction: UnifiedSortDirection = order.naturalDirection,
        checkActive: () -> Unit = {},
        /** Confirmed media match title (local presentation data), searchable like a name. */
        mediaTitle: (RemoteTransfer) -> String? = { null },
        // Keep last: callers pass the display-name lambda as a trailing lambda.
        displayName: (RemoteTransfer) -> String = { it.name }
    ): List<RemoteTransfer> {
        val search = LocalSearchQuery(query, LocalSearchQuery.Domain.TRANSFERS)
        // A job without a positive size has unknown progress, and an
        // unreported rate is UNKNOWN, not 0 B/s: both stay last in either direction.
        fun known(item: RemoteTransfer): Long? = when (order) {
            TransferOrder.NAME -> null
            // Divide in floating point: completed * 1e6 overflows Long above ~9.2 TB.
            TransferOrder.PROGRESS -> item.sizeBytes.takeIf { it > 0 }?.let { size ->
                (item.completedBytes.coerceIn(0, size).toDouble() / size * 1_000_000).toLong()
            }
            TransferOrder.SIZE -> item.sizeBytes.takeIf { it > 0 }
            TransferOrder.SPEED -> item.downBytesPerSecond?.takeIf { it >= 0 }
        }
        val matching = items.asSequence().filter { item ->
            checkActive()
            when (filter) {
                TransferFilter.ALL -> true
                TransferFilter.ACTIVE -> item.started
                // Positive observed rates are evidence of traffic for one
                // loaded view; a missing rate is unknown, not measured zero.
                TransferFilter.TRANSFERRING ->
                    (item.downBytesPerSecond ?: 0L) > 0L ||
                    (item.upBytesPerSecond ?: 0L) > 0L
                // This is a diagnostic snapshot filter, not proof of a failed
                // tracker, dead swarm, or an inactive rTorrent engine.
                TransferFilter.ZERO_DOWNLOAD ->
                    item.started && item.sizeBytes > item.completedBytes &&
                        item.downBytesPerSecond == 0L
                TransferFilter.COMPLETE -> item.sizeBytes > 0 && item.completedBytes >= item.sizeBytes
                TransferFilter.STOPPED -> !item.started
                TransferFilter.NEEDS_SORTING -> Classifier.needsSorting(item.name)
            }
        }.mapNotNull { item ->
            val label = displayName(item)
            if (search.matchesTransfer(item.hash, label, item.name, item.directory) { mediaTitle(item) })
                TransferSortOrdering.QueueRow(item, label, known(item), item.hash)
            else null
        }
        return TransferSortOrdering.singleQueue(matching, order.kind, direction, checkActive)
    }

    fun places(items: List<RemoteTransfer>): List<Pair<String, Int>> =
        items.groupingBy { it.directory.ifBlank { tr("model.transfer_catalog.remote_location_not_reported",
            "(remote location not reported)") } }
            .eachCount().toList().sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

    internal data class OrganizationIdeas(
        val collections: List<Pair<String, Int>>,
        val examples: List<Pair<RemoteTransfer, Suggestion>>,
    )

    /** Count every discovered collection while retaining only the examples the screen can show. */
    internal fun organizationIdeas(items: List<RemoteTransfer>): OrganizationIdeas {
        val counts = mutableMapOf<String, Int>()
        val examples = ArrayList<Pair<RemoteTransfer, Suggestion>>(minOf(items.size, 60))
        for (transfer in items) {
            val collection = if (examples.size < 60) {
                Classifier.catalogHint(transfer.name) { example -> examples.add(transfer to example) }
            } else Classifier.collectionHint(transfer.name)
            if (collection != null) counts[collection] = counts.getOrDefault(collection, 0) + 1
        }
        val collections = counts.toList().sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
        return OrganizationIdeas(collections, examples)
    }
}

object Units {
    private val byteUnits = arrayOf("B", "KiB", "MiB", "GiB", "TiB", "PiB")
    private val elapsedUnits = listOf("day" to 86_400L, "hour" to 3_600L, "minute" to 60L, "second" to 1L)

    fun bytes(size: Long): String {
        val safe = size.coerceAtLeast(0)
        var result = safe.toDouble()
        var index = 0
        while (result >= 1024 && index < byteUnits.lastIndex) {
            result /= 1024.0
            index++
        }
        return if (index == 0) "${safe} B" else String.format(java.util.Locale.US, "%.1f %s", result, byteUnits[index])
    }

    /**
     * Approximate time left at the current reported download rate, or null
     * when there is nothing left, no meaningful rate (under 1 KiB/s) or the
     * estimate exceeds a week. Always worded as an estimate ("about").
     */
    fun timeLeft(remainingBytes: Long, rateBytesPerSecond: Long?): String? {
        val rate = rateBytesPerSecond ?: return null
        if (remainingBytes <= 0 || rate < 1024) return null
        val seconds = 1 + (remainingBytes - 1) / rate
        if (seconds > 7L * 24 * 3600) return null
        if (seconds < 60) return tr("model.transfer_catalog.less_than_1_min_left", "less than 1 min left")
        val minutes = (seconds + 59) / 60
        val text = when {
            minutes < 60 -> tr("model.transfer_catalog.min", "{minutes} min", minutes)
            minutes < 24 * 60 -> (minutes / 60).toString() + " h" +
                (minutes % 60).let { if (it == 0L) "" else " $it min" }
            else -> (minutes / (24 * 60)).toString() + " d" +
                ((minutes / 60) % 24).let { if (it == 0L) "" else " $it h" }
        }
        return tr("model.transfer_catalog.about_left", "about {text} left", text)
    }

    /** A length of time in its largest unit and the next smaller one, without a zero unit. The rest is cut off, not rounded. */
    fun elapsed(seconds: Long): String {
        fun say(count: Long, name: String) = "$count $name" + if (count == 1L) "" else "s"
        val at = elapsedUnits.indexOfFirst { seconds >= it.second }
        if (at < 0) return tr("common.under_a_second", "under a second")
        val (name, size) = elapsedUnits[at]
        val largest = say(seconds / size, name)
        val (smaller, length) = elapsedUnits.getOrNull(at + 1) ?: return largest
        val remainder = seconds % size / length
        return if (remainder == 0L) largest else "$largest, ${say(remainder, smaller)}"
    }

    /**
     * How long a complete transfer took from its own client's time of adding to its time of finishing, pauses included.
     * Null while it is incomplete, or when either time is missing or they contradict each other.
     */
    fun finishedIn(addedAtMillis: Long?, finishedAtMillis: Long?, progressPpm: Int?): String? =
        if (progressPpm != 1_000_000 || addedAtMillis == null || finishedAtMillis == null || addedAtMillis <= 0 || finishedAtMillis < addedAtMillis) null
        else elapsed((finishedAtMillis - addedAtMillis) / 1_000)
}
