package io.github.gamesbyian.chunks.discovery

import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/** Never turn paging or category options into saved query text. */
internal data class IndexerPage(val page: Int, val category: Int?) {
    val valid get() = page in 1..100 && (category == null || category in 1..99999)
    val description get() = tr("discovery.indexer_page.requested_page_50_per_indexer",
        "Requested page {page} · 50 per indexer{category}",
        page, (category?.let { tr("common.category", " · Category {value}", it) } ?: ""))

    fun adjacent(step: Int): IndexerPage? {
        if (!valid || (step != -1 && step != 1)) return null
        return copy(page = page + step).takeIf { it.valid }
    }

    fun supports(source: FeedSubscription): Boolean =
        valid && '?' !in source.url && '#' !in source.url && source.canSearch()

    fun request(source: FeedSubscription, query: IndexerQuery): String? {
        if (!supports(source)) return null
        val plain = source.searchUrl(query) ?: return null
        return plain + "&limit=50&offset=" + (page - 1) * 50 + (category?.let { "&cat=$it" } ?: "")
    }

    fun request(source: FeedSubscription, words: String): String? = IndexerQuery.read(words)?.let { request(source, it) }
}

@Composable
internal fun IndexerPageControls(words: String, sources: List<FeedSubscription>, enabled: Boolean,
                                 run: (IndexerPage) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ expanded = !expanded }, modifier = button) {
        Text(if (expanded) tr("discovery.indexer_page.hide_page_and_category", "Hide page and category") else tr("discovery.indexer_page.request_a_specific_page_or_category",
            "Request a specific page or category"))
    }
    if (!expanded) return
    val active = DiscoveryResults.requestedPage.value.takeIf { DiscoveryResults.searchQuery.value == words.trim() }
    var page by remember(words, sources, active) { mutableStateOf(active?.page?.toString() ?: "1") }
    var category by remember(words, sources, active) { mutableStateOf(active?.category?.toString().orEmpty()) }
    Text(tr("discovery.indexer_page.send_a_page_request_and_optional_torznab",
        "Send a page request and optional Torznab category to the selected indexers. Each may limit or ignore these options. This " +
        "does not change scheduled checks."))
    OutlinedTextField(page, { page = it }, label = { Text(tr("discovery.indexer_page.page_1_100", "Page (1–100)")) }, singleLine = true,
        isError = page.toIntOrNull() !in 1..100)
    OutlinedTextField(category, { category = it }, label = { Text(tr("discovery.indexer_page.category_number_optional",
        "Category number, optional")) }, singleLine = true,
        isError = category.isNotEmpty() && category.toIntOrNull() !in 1..99999,
        supportingText = { Text(tr("discovery.indexer_page.for_example_2000_for_movies_or_5000",
            "For example, 2000 for movies or 5000 for TV.")) })
    val requested = IndexerPage(page.toIntOrNull() ?: 0, if (category.isEmpty()) null else category.toIntOrNull() ?: 0)
    val query = remember(words) { IndexerQuery.read(words) }
    val available = query != null && sources.isNotEmpty() && sources.all(requested::supports)
    if (sources.any { '?' in it.url || '#' in it.url })
        Text(tr("discovery.indexer_page.select_only_indexers_without_existing_url_parameters",
            "Select only indexers without existing URL parameters for a page request."))
    OutlinedButton({ if (available) run(requested) }, enabled = enabled && available, modifier = button) {
        Text(if (requested.valid) tr("discovery.indexer_page.search_page", "Search page {page}", requested.page) else tr("discovery.indexer_page.search_page_2", "Search page"))
    }
    if (available && active == requested && DiscoveryResults.searchStates.keys == sources.map { it.id }.toSet()) {
        val ready = enabled && DiscoveryResults.searchStates.values.none { it === FeedRefreshState.Refreshing }
        for (step in listOf(-1, 1)) {
            val target = requested.adjacent(step) ?: continue
            OutlinedButton({ run(target) }, enabled = ready, modifier = button) {
                Text(if (step < 0) tr("discovery.indexer_page.previous_page", "Previous page · {page}", target.page) else tr("discovery.indexer_page.next_page",
                    "Next page · {page}",
                    target.page))
            }
        }
    }
}

/** A plain ID retains the original request. Only an explicit schedule review adds a category. */
internal data class ScheduledIndexerSearch(val wordsId: String, val category: Int?) {
    init {
        require(wordsId.length == 64 && wordsId.all { it in '0'..'9' || it in 'a'..'f' })
        require(category == null || category in 1..99999)
    }
    val id get() = wordsId + (category?.let { ":$it" } ?: "")
    val page get() = category?.let { IndexerPage(1, it) }

    fun request(sub: FeedSubscription, words: String): String? {
        if (DiscoveryWatchPolicy.filterIdentity(words) != wordsId) return null
        return if (category == null) sub.searchUrl(words) else IndexerPage(1, category).request(sub, words)
    }

    companion object {
        fun parse(id: String): ScheduledIndexerSearch? {
            val wordsId = id.substringBefore(':')
            val category = if (id == wordsId) null else id.substringAfter(':').toIntOrNull() ?: return null
            return try { ScheduledIndexerSearch(wordsId, category).takeIf { it.id == id } }
            catch (_: IllegalArgumentException) { null }
        }
    }
}
