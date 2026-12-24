package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientAccount
import io.github.gamesbyian.chunks.rpc.ClientRoute
import io.github.gamesbyian.chunks.rpc.ClientRouteLookup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * O098: the proxies for web traffic and for each remote client's server, as addresses only. A proxy's sign-in never
 * leaves the device it was entered on. A proxy decides where traffic goes, so each imported one needs its own choice.
 */
internal object PortableProxies {
    private const val MAX_ROWS = 100

    /** One proxy: for a kind of web [traffic], or for one client [server]. [text] is that owner's own saved form. */
    data class Entry(val traffic: WebTraffic?, val server: String?, val text: String) {
        override fun toString() = "PortableProxies.Entry(private)"
    }

    data class Saved(val entries: List<Entry>, val unreadable: Int)

    /** What this device uses now for the same thing: "" is no proxy of its own, null cannot be read. */
    fun current(context: Context, entry: Entry): String? = when {
        entry.traffic != null -> try { entry.traffic.raw() }
            catch (_: java.io.IOException) { null }
            catch (_: IllegalArgumentException) { null }
            catch (_: SecurityException) { null }
        else -> when (val found = ClientProxyStore.shared(context).lookup(requireNotNull(entry.server))) {
            ClientRouteLookup.None -> ""
            ClientRouteLookup.Unreadable -> null
            is ClientRouteLookup.Saved -> found.route.text
        }
    }

    fun read(context: Context): Saved {
        val all = WebTraffic.entries.map { Entry(it, null, "") } +
            ClientProxyStore.shared(context).origins().map { Entry(null, it, "") }
        val read = all.map { it to current(context, it) }.filter { it.second != "" }
        val entries = read.mapNotNull { (entry, text) -> text?.let { entry.copy(text = it) }?.takeIf(::valid) }
        return Saved(entries, read.size - entries.size)
    }

    fun encode(entries: List<Entry>): JSONArray? = if (entries.size !in 1..MAX_ROWS) null else JSONArray().apply {
        entries.forEach { entry ->
            put(JSONObject().apply { if (entry.traffic != null) put("traffic", entry.traffic.name) else put("server", entry.server) }
                .put("proxy", entry.text))
        }
    }

    /** Throws for anything this version cannot store exactly, which refuses the whole file. */
    fun decode(rows: JSONArray): List<Entry> {
        require(rows.length() in 1..MAX_ROWS)
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val keys = row.keys().asSequence().toSet()
            val text = row.get("proxy") as String
            when (keys) {
                setOf("traffic", "proxy") -> Entry(WebTraffic.valueOf(row.get("traffic") as String), null, text)
                setOf("server", "proxy") -> Entry(null, row.get("server") as String, text)
                else -> throw IllegalArgumentException()
            }.also { require(valid(it)) }
        }.also { all -> require(all.distinctBy { it.traffic to it.server }.size == all.size) }
    }

    private fun valid(entry: Entry): Boolean =
        if (entry.traffic != null) entry.text.isNotBlank() && entry.text.length <= 8192 &&
            runCatching { entry.traffic.parse(entry.text) }.isSuccess
        else ClientAccount.of(requireNotNull(entry.server), "")?.origin == entry.server && ClientRoute.parse(entry.text)?.text == entry.text

    /** Writes one chosen proxy, only while this device still uses what the person compared it with. */
    fun apply(context: Context, entry: Entry, compared: String): Boolean = when {
        !valid(entry) || current(context, entry) != compared -> false
        entry.traffic != null -> entry.traffic.save(compared, entry.text)
        else -> ClientProxyStore.shared(context).save(requireNotNull(entry.server), requireNotNull(ClientRoute.parse(entry.text)))
    }

    fun label(entry: Entry): String = entry.traffic?.label ?: requireNotNull(entry.server).removePrefix("https://")
}

@Composable
internal fun ProxyPart(entries: List<PortableProxies.Entry>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var here by remember(entries) { mutableStateOf<Map<PortableProxies.Entry, String?>?>(null) }
    var chosen by remember(entries) { mutableStateOf<Set<PortableProxies.Entry>>(emptySet()) }
    var results by remember(entries) { mutableStateOf<Map<PortableProxies.Entry, Boolean>>(emptyMap()) }
    var busy by remember(entries) { mutableStateOf(false) }
    LaunchedEffect(entries) { here = withContext(Dispatchers.IO) { entries.associateWith { PortableProxies.current(context, it) } } }
    Text("Proxies in the file", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text("A proxy sees where its traffic goes, so use only one you trust. Chosen traffic then goes only through it, and stops if it " +
        "does not answer. Nothing is tested here. If a proxy needs a sign-in, enter it in that proxy's settings.",
        style = MaterialTheme.typography.bodySmall)
    val known = here ?: return
    entries.forEach { entry ->
        val now = known[entry]
        val open = now != null && now != entry.text && entry !in results
        val state = when {
            results[entry] == true -> "Saved on this device."
            results[entry] == false -> "Not saved. Its setting on this device may have changed."
            now == null -> "The proxy saved here cannot be read. Change it in its own settings."
            now == entry.text -> "Already used here."
            now.isEmpty() && entry.traffic?.parent != null -> "Here: uses ${entry.traffic.parent.label}"
            now.isEmpty() -> "Here: no proxy"
            else -> "Here: $now"
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(entry in chosen, enabled = open && !busy, role = Role.Checkbox) {
            chosen = if (it) chosen + entry else chosen - entry
        }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox(entry in chosen, null, enabled = open && !busy)
            Text("${PortableProxies.label(entry)}\n${entry.text}\n$state")
        }
    }
    OutlinedButton({
        val picked = entries.filter { it in chosen }
        busy = true
        scope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) { picked.associateWith { entry -> PortableProxies.apply(context, entry, known[entry].orEmpty()) } }
                results = results + outcome
                chosen = emptySet()
            } finally { busy = false }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy && chosen.isNotEmpty()) { Text("Use ${chosen.size} chosen proxies") }
    if (results.isNotEmpty()) Text("${results.count { it.value }} of ${results.size} proxies saved.",
        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
