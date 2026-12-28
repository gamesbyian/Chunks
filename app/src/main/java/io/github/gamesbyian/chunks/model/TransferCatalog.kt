package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.organize.Classifier

enum class TransferFilter(val label: String) {
    ALL("All"), ACTIVE("Start set"), TRANSFERRING("Traffic now"),
    ZERO_DOWNLOAD("0 B/s down"), COMPLETE("Complete"), STOPPED("Stopped"),
    NEEDS_SORTING("Needs sorting")
}

enum class TransferOrder(val label: String, internal val kind: TransferSortOrdering.Kind) {
    NAME("Name", TransferSortOrdering.Kind.NAME),
    PROGRESS("Progress", TransferSortOrdering.Kind.PROGRESS),
    SIZE("Size", TransferSortOrdering.Kind.SIZE),
    /** Observed download rate. */
    SPEED("Speed", TransferSortOrdering.Kind.SPEED);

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
        // Resolve a potentially persisted alias exactly once per passing transfer.
        // Sorting a large remote queue must not rehash/read SharedPreferences on every
        // comparator invocation (O(N log N) alias lookups for ordinary name ordering).
        val subset = items.asSequence().filter { item ->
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
                TransferFilter.NEEDS_SORTING -> Classifier.suggest(item.name).category == "Unsorted"
            }
        }.map { item -> item to displayName(item) }.filter { (item, label) ->
            search.matchesTransfer(item.hash, label, item.name, item.directory) { mediaTitle(item) }
        }.toList()

        // A zero-size (metadata-less) job has UNKNOWN size/progress and an
        // unreported rate is UNKNOWN, not 0 B/s: both stay last in either direction.
        fun known(item: RemoteTransfer): Long? = when (order) {
            TransferOrder.NAME -> null
            // Divide in floating point: completed * 1e6 overflows Long above ~9.2 TB.
            TransferOrder.PROGRESS -> item.completedBytes.coerceIn(0, item.sizeBytes)
                .takeIf { item.sizeBytes > 0 }?.let { (it.toDouble() / item.sizeBytes * 1_000_000).toLong() }
            TransferOrder.SIZE -> item.sizeBytes.takeIf { it > 0 }
            TransferOrder.SPEED -> item.downBytesPerSecond?.takeIf { it >= 0 }
        }
        val ordered = subset.sortedWith(Comparator { x, y ->
            checkActive()
            val primary = if (order == TransferOrder.NAME)
                TransferSortOrdering.compareNames(x.second, y.second, direction)
            else TransferSortOrdering.compareKnown(known(x.first), known(y.first), direction)
            if (primary != 0) primary
            // Fixed A–Z then exact hash: ties never flip with the direction toggle.
            else String.CASE_INSENSITIVE_ORDER.compare(x.second, y.second).takeIf { it != 0 }
                ?: x.first.hash.compareTo(y.first.hash)
        })
        return ordered.map { it.first }
    }

    fun places(items: List<RemoteTransfer>): List<Pair<String, Int>> =
        items.groupingBy { it.directory.ifBlank { "(remote location not reported)" } }
            .eachCount().toList().sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })

    fun discoveredCollections(items: List<RemoteTransfer>): List<Pair<String, Int>> =
        items.map { Classifier.suggest(it.name).collection }
            .filterNotNull().groupingBy { it }.eachCount().toList()
            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
}

object Units {
    fun bytes(size: Long): String {
        val safe = size.coerceAtLeast(0)
        val values = arrayOf("B", "KiB", "MiB", "GiB", "TiB", "PiB")
        var result = safe.toDouble()
        var index = 0
        while (result >= 1024 && index < values.lastIndex) {
            result /= 1024.0
            index++
        }
        return if (index == 0) "${safe} B" else String.format(java.util.Locale.US, "%.1f %s", result, values[index])
    }

    /**
     * Approximate time left at the current reported download rate, or null
     * when there is nothing left, no meaningful rate (under 1 KiB/s) or the
     * estimate exceeds a week. Always worded as an estimate ("about").
     */
    fun timeLeft(remainingBytes: Long, rateBytesPerSecond: Long?): String? {
        val rate = rateBytesPerSecond ?: return null
        if (remainingBytes <= 0 || rate < 1024) return null
        val seconds = (remainingBytes + rate - 1) / rate
        if (seconds > 7L * 24 * 3600) return null
        if (seconds < 60) return "less than 1 min left"
        val minutes = (seconds + 59) / 60
        val text = when {
            minutes < 60 -> "$minutes min"
            minutes < 24 * 60 -> (minutes / 60).toString() + " h" +
                (minutes % 60).let { if (it == 0L) "" else " $it min" }
            else -> (minutes / (24 * 60)).toString() + " d" +
                ((minutes / 60) % 24).let { if (it == 0L) "" else " $it h" }
        }
        return "about $text left"
    }

    /** A length of time in its largest unit and the next smaller one, without a zero unit. The rest is cut off, not rounded. */
    fun elapsed(seconds: Long): String {
        val units = listOf("day" to 86_400L, "hour" to 3_600L, "minute" to 60L, "second" to 1L)
        fun say(count: Long, name: String) = "$count $name" + if (count == 1L) "" else "s"
        val at = units.indexOfFirst { seconds >= it.second }
        if (at < 0) return "under a second"
        val (name, size) = units[at]
        val next = units.getOrNull(at + 1)?.let { (smaller, length) -> say(seconds % size / length, smaller).takeIf { seconds % size >= length } }
        return listOfNotNull(say(seconds / size, name), next).joinToString(", ")
    }

    /**
     * How long a complete transfer took from its own client's time of adding to its time of finishing, pauses included.
     * Null while it is incomplete, or when either time is missing or they contradict each other.
     */
    fun finishedIn(addedAtMillis: Long?, finishedAtMillis: Long?, progressPpm: Int?): String? =
        if (progressPpm != 1_000_000 || addedAtMillis == null || finishedAtMillis == null || addedAtMillis <= 0 || finishedAtMillis < addedAtMillis) null
        else elapsed((finishedAtMillis - addedAtMillis) / 1_000)
}

data class AddDraft(val magnet: String, val destination: String) {
    val looksLikeMagnet: Boolean get() {
        val url = magnet.trim()
        if (url.length > 8192 || !url.startsWith("magnet:?", ignoreCase = true)) return false
        val xt = url.substringAfter("?").split("&").firstOrNull {
            it.startsWith("xt=", ignoreCase = true)
        }?.substringAfter("=") ?: return false
        val decoded = try {
            java.net.URLDecoder.decode(xt, "UTF-8")
        } catch (_: IllegalArgumentException) {
            return false
        }
        return when {
            decoded.startsWith("urn:btih:", ignoreCase = true) -> {
                val hash = decoded.substringAfterLast(":")
                Regex("[a-fA-F0-9]{40}").matches(hash) ||
                    Regex("[A-Za-z2-7]{32}").matches(hash)
            }
            decoded.startsWith("urn:btmh:", ignoreCase = true) -> {
                Regex("(?i)1220[a-f0-9]{64}").matches(decoded.substringAfterLast(":"))
            }
            else -> false
        }
    }

    val hasDestination: Boolean get() {
        val name = destination.trim()
        return name.startsWith("/") && name.length <= 4096 &&
            name.none { it.code < 32 } && name.split("/").none { it == ".." }
    }

    val canPreview: Boolean get() = looksLikeMagnet && hasDestination
}
