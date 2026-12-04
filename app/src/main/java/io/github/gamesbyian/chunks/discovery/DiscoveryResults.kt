package io.github.gamesbyian.chunks.discovery

import androidx.compose.runtime.mutableStateMapOf
import java.util.Locale

/** What one feed's last manual refresh produced, held in process memory only. */
sealed class FeedRefreshState {
    object Refreshing : FeedRefreshState()
    data class Updated(val feedTitle: String?, val entries: List<FeedEntry>, val atMillis: Long, val truncated: Boolean) :
        FeedRefreshState()
    /** [previous] keeps the last good list visible, labelled as older, after a failed refresh. */
    data class Failed(val message: String, val previous: Updated?) : FeedRefreshState()
}

/** One result row: an item, deduplicated across feeds by its key (info-hash when known). */
data class DiscoverRow(val entry: FeedEntry, val feedLabels: List<String>)

/**
 * Explainable result filter for voluntarily configured feeds (F06.14, first slice): every
 * plain word must appear in the title (case-insensitive), a word starting with `-`
 * excludes titles containing it. Filtering never changes, renames or adds anything.
 */
data class DiscoveryFilter(val include: List<String>, val exclude: List<String>) {
    fun matches(title: String): Boolean {
        val t = title.lowercase(Locale.ROOT)
        return include.all { it in t } && exclude.none { it in t }
    }
    val isEmpty: Boolean get() = include.isEmpty() && exclude.isEmpty()

    companion object {
        fun parse(text: String): DiscoveryFilter {
            val words = text.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
            return DiscoveryFilter(
                include = words.filterNot { it.startsWith("-") },
                exclude = words.filter { it.startsWith("-") && it.length > 1 }.map { it.substring(1) })
        }
    }
}

object DiscoveryResults {
    /** Subscription id → last state. Process memory only; turning Discovery off clears it. */
    val states = mutableStateMapOf<String, FeedRefreshState>()

    fun clear() = states.clear()

    /**
     * Merge feeds in subscription order; an item seen in several feeds appears once, newest
     * first, listing every feed that carried it. A failed refresh keeps its older list.
     */
    fun rows(subscriptions: List<FeedSubscription>, states: Map<String, FeedRefreshState>): List<DiscoverRow> {
        val byKey = LinkedHashMap<String, Pair<FeedEntry, MutableList<String>>>()
        subscriptions.forEach { sub ->
            val updated = when (val s = states[sub.id]) {
                is FeedRefreshState.Updated -> s
                is FeedRefreshState.Failed -> s.previous
                else -> null
            } ?: return@forEach
            updated.entries.forEach { entry ->
                val existing = byKey[entry.key]
                if (existing == null) byKey[entry.key] = entry to mutableListOf(sub.label)
                else {
                    if (sub.label !in existing.second) existing.second += sub.label
                    // Prefer the copy that can actually be added (magnet over link over neither).
                    if (rank(entry) > rank(existing.first)) byKey[entry.key] = entry to existing.second
                }
            }
        }
        return byKey.values.map { DiscoverRow(it.first, it.second.toList()) }
            .sortedByDescending { it.entry.publishedAtMillis ?: Long.MIN_VALUE }
    }

    private fun rank(e: FeedEntry) = when { e.magnet != null -> 2; e.torrentLink != null -> 1; else -> 0 }
}
