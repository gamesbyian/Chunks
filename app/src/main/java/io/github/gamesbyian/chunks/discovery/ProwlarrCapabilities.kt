package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.exactWireInteger
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** Display only advertised numeric categories. Ignore arbitrary indexer fields and credentials. */
internal fun readProwlarrIndexer(row: JSONObject): ProwlarrIndexer? {
    val id = exactWireInteger(row.opt("id"))?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt() ?: return null
    val caps = row.optJSONObject("capabilities")
    val params = caps?.optJSONArray("searchParams")
    val search = if (params == null || params.length() > 32 ||
        (0 until params.length()).any { params.opt(it) !is String }) null
        else (0 until params.length()).any { params.getString(it).equals("q", true) }
    val categories = linkedMapOf<Int, String>()
    var incomplete = false
    var count = 0
    fun add(category: JSONObject?) {
        val code = exactWireInteger(category?.opt("id"))?.takeIf { it in 1L..99999L }?.toInt()
        if (code == null) {
            incomplete = true
            return
        }
        val label = (category?.opt("name") as? String).orEmpty().take(64).filterNot {
            it.isISOControl() || it.category == CharCategory.FORMAT
        }.trim()
        if (categories.putIfAbsent(code, label)?.let { it != label } == true) {
            incomplete = true
            categories[code] = ""
        }
    }
    caps?.optJSONArray("categories")?.let { top ->
        for (i in 0 until top.length()) {
            if (++count > 128) break
            val group = top.optJSONObject(i)
            add(group)
            val children = group?.optJSONArray("subCategories") ?: continue
            for (j in 0 until children.length()) {
                if (++count > 128) break
                add(children.optJSONObject(j))
            }
        }
    }
    fun label(field: String, limit: Int) = (row.opt(field) as? String).orEmpty()
        .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.take(limit)
    return ProwlarrIndexer(id, label("name", 80).ifEmpty { tr("discovery.prowlarr_capabilities.indexer", "Indexer {id}", id) },
        (row.opt("protocol") as? String)?.lowercase(java.util.Locale.ROOT)
            ?.takeIf { it == "torrent" || it == "usenet" } ?: "unknown", row.opt("enable") == true,
        label("privacy", 64), categories, search, incomplete || count > 128)
}

@Composable
internal fun ProwlarrCategoryReview(indexer: ProwlarrIndexer, number: Int?) {
    var show by remember(indexer.id, indexer.categories) { mutableStateOf(false) }
    if (number != null && number in indexer.categories) Text(tr("discovery.prowlarr_capabilities.category",
        "Category {number} · {categories}",
        number, indexer.categories[number]))
    if (indexer.categories.isEmpty() && indexer.textSearch == null && !indexer.categoriesIncomplete) return
    TextButton({ show = !show }, Modifier.heightIn(min = 48.dp)) {
        Text(if (show) tr("discovery.prowlarr_capabilities.hide_capabilities", "Hide capabilities") else tr("discovery.prowlarr_capabilities.search_and_categories",
            "Search and categories · {categoriesCount}",
            indexer.categories.size))
    }
    if (show) {
        Text(when (indexer.textSearch) {
            true -> tr("discovery.prowlarr_capabilities.general_text_query_advertised", "General text query advertised")
            false -> tr("discovery.prowlarr_capabilities.general_text_query_unavailable", "General text query unavailable")
            null -> tr("discovery.prowlarr_capabilities.general_text_query_support_unknown", "General text query support unknown")
        })
        if (indexer.categoriesIncomplete) Text(tr("discovery.prowlarr_capabilities.category_list_incomplete", "Category list incomplete"))
        if (indexer.categories.isNotEmpty()) androidx.compose.foundation.text.selection.SelectionContainer {
            Text(indexer.categories.entries.joinToString("\n") { "${it.key} · ${it.value}" })
        }
    }
}

/** Compare only public-to-the-signed-in-user indexer fields from two reads in one review. */
internal class IndexerChange(val id: Int, val label: String, val changes: List<String>) {
    override fun toString() = "Indexer change ($id)"
}

internal fun compareIndexers(before: List<ProwlarrIndexer>, after: List<ProwlarrIndexer>): List<IndexerChange> {
    val original = before.associateBy { it.id }
    val refreshed = after.associateBy { it.id }
    return (original.keys + refreshed.keys).sorted().mapNotNull { id ->
        val old = original[id]
        val new = refreshed[id]
        if (old == new) return@mapNotNull null
        val changes = when {
            old == null -> listOf(tr("discovery.prowlarr_capabilities.new_in_this_response", "New in this response"))
            new == null -> listOf(tr("discovery.prowlarr_capabilities.absent_from_this_response", "Absent from this response"))
            else -> buildList {
                if (old.name != new.name) add(tr("discovery.prowlarr_capabilities.previous_name", "Previous name · {oldName}", old.name))
                if (old.enabled != new.enabled) add(if (new.enabled) tr("discovery.prowlarr_capabilities.now_enabled", "Now enabled") else tr("discovery.prowlarr_capabilities.now_disabled",
                    "Now disabled"))
                if (old.protocol != new.protocol) add("Protocol · ${old.protocol} → ${new.protocol}")
                if (old.privacy != new.privacy) add("Privacy · ${old.privacy.ifBlank { "unknown" }} → ${new.privacy.ifBlank { "unknown" }}")
                fun search(flag: Boolean?) = when (flag) { true -> "yes"; false -> "no"; null -> "unknown" }
                if (old.textSearch != new.textSearch) add(tr("discovery.prowlarr_capabilities.general_search",
                    "General search · {search} → {search2}",
                    search(old.textSearch), search(new.textSearch)))
                val added = new.categories.keys - old.categories.keys
                val absent = old.categories.keys - new.categories.keys
                val renamed = new.categories.keys.intersect(old.categories.keys).filter { new.categories[it] != old.categories[it] }
                if (added.isNotEmpty()) add(tr("discovery.prowlarr_capabilities.new_category_numbers",
                    "New category numbers · {added}",
                    added.sorted().joinToString()))
                if (absent.isNotEmpty()) add(tr("discovery.prowlarr_capabilities.absent_category_numbers",
                    "Absent category numbers · {absent}",
                    absent.sorted().joinToString()))
                if (renamed.isNotEmpty()) add(tr("discovery.prowlarr_capabilities.changed_category_names",
                    "Changed category names · {renamed}",
                    renamed.sorted().joinToString()))
                if (old.categoriesIncomplete || new.categoriesIncomplete) add(tr("discovery.prowlarr_capabilities.category_comparison_incomplete",
                    "Category comparison incomplete"))
            }
        }
        IndexerChange(id, requireNotNull(new ?: old).name, changes)
    }
}

@Composable
internal fun IndexerChanges(changes: List<IndexerChange>) {
    if (changes.isEmpty()) return
    var page by remember(changes) { mutableIntStateOf(0) }
    val item = changes[page]
    Text(tr("discovery.prowlarr_capabilities.since_the_previous_check_of_indexer",
        "Since the previous check · {page} of {changesCount} · indexer {id}",
        page + 1, changes.size, item.id))
    Text(item.label)
    Text(item.changes.joinToString("\n"))
    Text(tr("discovery.prowlarr_capabilities.this_compares_responses_only_saved_searches_and",
        "This compares responses only. Saved searches and sign-ins are unchanged."))
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (page > 0) TextButton({ page = (page - 1).coerceAtLeast(0) }, modifier = place) { Text(tr("discovery.prowlarr_capabilities.previous_indexer_change",
            "Previous indexer change")) }
        if (page < changes.lastIndex) TextButton({ page = (page + 1).coerceAtMost(changes.lastIndex) }, modifier = place) { Text(tr("discovery.prowlarr_capabilities.next_indexer_change",
            "Next indexer change")) }
    }
}
