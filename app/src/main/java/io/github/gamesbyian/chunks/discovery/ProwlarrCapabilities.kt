package io.github.gamesbyian.chunks.discovery

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.exactWireInteger
import org.json.JSONObject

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
    return ProwlarrIndexer(id, row.optString("name").filterNot { it.isISOControl() }.take(80).ifEmpty { "Indexer $id" },
        row.optString("protocol").lowercase(java.util.Locale.ROOT), row.opt("enable") == true,
        row.optString("privacy").take(64), categories, search, incomplete || count > 128)
}

@Composable
internal fun ProwlarrCategoryReview(indexer: ProwlarrIndexer, number: Int?) {
    var show by remember(indexer.id, indexer.categories) { mutableStateOf(false) }
    if (number != null && number in indexer.categories) Text("Category $number · ${indexer.categories[number]}")
    if (indexer.categories.isEmpty() && indexer.textSearch == null && !indexer.categoriesIncomplete) return
    TextButton({ show = !show }, Modifier.heightIn(min = 48.dp)) {
        Text(if (show) "Hide capabilities" else "Search and categories · ${indexer.categories.size}")
    }
    if (show) {
        Text(when (indexer.textSearch) {
            true -> "General text query advertised"
            false -> "General text query unavailable"
            null -> "General text query support unknown"
        })
        if (indexer.categoriesIncomplete) Text("Category list incomplete")
        if (indexer.categories.isNotEmpty()) androidx.compose.foundation.text.selection.SelectionContainer {
            Text(indexer.categories.entries.joinToString("\n") { "${it.key} · ${it.value}" })
        }
    }
}
