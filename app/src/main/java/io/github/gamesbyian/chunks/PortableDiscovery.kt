package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.discovery.DiscoverySavedFilterStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * O098: the saved Discover searches and title filters, as the words the person typed. They show what someone looks for,
 * so they are exported only when chosen. No feed, indexer, key, check or automatic Add goes with them.
 */
internal object PortableDiscovery {
    data class Words(val filters: List<String>, val searches: List<String>) {
        override fun toString() = "PortableDiscovery.Words(private)"
    }

    /** Null when either saved list exists but cannot be read. */
    fun read(filters: DiscoverySavedFilterStore, searches: DiscoverySavedFilterStore): Words? {
        return Words(filters.readable() ?: return null, searches.readable() ?: return null)
    }

    fun encode(words: Words): JSONObject? = if (words.filters.isEmpty() && words.searches.isEmpty()) null else JSONObject()
        .put("filters", JSONArray(words.filters)).put("searches", JSONArray(words.searches))

    /** Throws for anything Discover would not save exactly as written, which refuses the whole file. */
    fun decode(part: JSONObject): Words {
        require(part.keys().asSequence().toSet() == setOf("filters", "searches"))
        fun list(name: String): List<String> {
            val rows = part.getJSONArray(name)
            require(rows.length() <= DiscoverySavedFilterStore.MAX)
            return List(rows.length()) { index -> (rows.get(index) as String).also { require(DiscoverySavedFilterStore.normalize(it) == it) } }
                .also { require(it.distinct().size == it.size) }
        }
        return Words(list("filters"), list("searches")).also { require(it.filters.isNotEmpty() || it.searches.isNotEmpty()) }
    }

    /** What happened to one list, in words. */
    fun describe(what: String, result: DiscoverySavedFilterStore.Added?): String = when {
        result == null -> "The $what could not be saved securely, so none were added."
        result.left > 0 -> "Added ${result.added} $what. ${result.left} did not fit: Discover keeps up to ${DiscoverySavedFilterStore.MAX}."
        result.added == 0 -> "These $what are already saved."
        else -> "Added ${result.added} $what."
    }
}

@Composable
internal fun DiscoveryPart(
    words: PortableDiscovery.Words,
    filters: (Context) -> DiscoverySavedFilterStore = { DiscoverySavedFilterStore(it) },
    searches: (Context) -> DiscoverySavedFilterStore = { DiscoverySavedFilterStore.searches(it) }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(words) { mutableStateOf(false) }
    var said by remember(words) { mutableStateOf<List<String>?>(null) }
    Text("Discover searches and filters in the file", style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { heading() })
    if (words.searches.isNotEmpty()) Text("Searches\n" + words.searches.joinToString("\n"))
    if (words.filters.isNotEmpty()) Text("Filters\n" + words.filters.joinToString("\n"))
    val done = said
    if (done != null) {
        done.forEach { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        return
    }
    Text("Saving them does not search, check or add anything.", style = MaterialTheme.typography.bodySmall)
    OutlinedButton({
        busy = true
        scope.launch {
            try {
                said = withContext(Dispatchers.IO) {
                    listOfNotNull(
                        words.searches.takeIf { it.isNotEmpty() }?.let { PortableDiscovery.describe("searches", searches(context).addAll(it)) },
                        words.filters.takeIf { it.isNotEmpty() }?.let { PortableDiscovery.describe("filters", filters(context).addAll(it)) })
                }
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy) { Text("Save searches and filters in Discover") }
}
