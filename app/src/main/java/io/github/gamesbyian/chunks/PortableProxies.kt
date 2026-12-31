package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.engine.LocalPeerProxy
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O098: the proxies for web traffic, for each remote client's server and for this device's peers, as addresses only. A proxy's sign-in never
 * leaves the device it was entered on. A proxy decides where traffic goes, so each imported one needs its own choice.
 */
internal object PortableProxies {
    private const val MAX_ROWS = 100

    /**
     * One proxy: for a kind of web [traffic], for one client [server], or with neither for this device's peers.
     * [text] is that owner's own saved form, or [peerText].
     */
    data class Entry(val traffic: WebTraffic?, val server: String?, val text: String) {
        val peers get() = traffic == null && server == null
        override fun toString() = "PortableProxies.Entry(private)"
    }

    data class Saved(val entries: List<Entry>, val unreadable: Int)

    /** What this device uses now for the same thing: "" is no proxy of its own, null cannot be read. */
    fun current(context: Context, entry: Entry): String? = when {
        entry.traffic != null -> try { entry.traffic.raw() }
            catch (_: java.io.IOException) { null }
            catch (_: IllegalArgumentException) { null }
            catch (_: SecurityException) { null }
        entry.peers -> try {
            when (val saved = LocalPeerProxyStore(context).read()) {
                null -> ""
                is SavedPeerProxy.Usable -> peerText(saved.proxy)
                is SavedPeerProxy.Unreadable -> null
            }
        } catch (_: RuntimeException) { null }
        else -> when (val found = ClientProxyStore.shared(context).lookup(requireNotNull(entry.server))) {
            ClientRouteLookup.None -> ""
            ClientRouteLookup.Unreadable -> null
            is ClientRouteLookup.Saved -> found.route.text
        }
    }

    fun read(context: Context): Saved {
        val all = listOf(Entry(null, null, "")) + WebTraffic.entries.map { Entry(it, null, "") } +
            ClientProxyStore.shared(context).origins().map { Entry(null, it, "") }
        val read = all.map { it to current(context, it) }.filter { it.second != "" }
        val entries = read.mapNotNull { (entry, text) -> text?.let { entry.copy(text = it) }?.takeIf(::valid) }
        return Saved(entries, read.size - entries.size)
    }

    /** The peer proxy without its sign-in: protocol, address and, unless it carries everything, what it carries. */
    fun peerText(proxy: LocalPeerProxy): String = proxy.kind.name.lowercase() + "://" + LocalPeerProxySettings.address(proxy) +
        if (proxy.carries == LocalPeerProxy.Carries.ALL) "" else "#" + proxy.carries.name.lowercase()

    /** Null unless [text] is exactly what [peerText] writes. */
    fun peerProxy(text: String): LocalPeerProxy? {
        val match = PEER.matchEntire(text) ?: return null
        val (kind, host, port, carries) = match.destructured
        return try {
            LocalPeerProxy(host.removeSurrounding("[", "]"), port.toInt(), kind = LocalPeerProxy.Kind.valueOf(kind.uppercase()),
                carries = if (carries.isEmpty()) LocalPeerProxy.Carries.ALL else LocalPeerProxy.Carries.valueOf(carries.uppercase()))
                .takeIf { peerText(it) == text }
        } catch (_: IllegalArgumentException) { null }
    }

    private val PEER = Regex("(socks5|http)://(\\[[0-9a-fA-F:.]{2,45}]|[A-Za-z0-9.-]{1,253}):([0-9]{1,5})(?:#(peers|trackers))?")

    fun encode(entries: List<Entry>): JSONArray? = if (entries.size !in 1..MAX_ROWS) null else JSONArray().apply {
        entries.forEach { entry ->
            require(!entry.peers)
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
        if (entry.peers) peerProxy(entry.text) != null
        else if (entry.traffic != null) entry.text.isNotBlank() && entry.text.length <= 8192 &&
            runCatching { entry.traffic.parse(entry.text) }.isSuccess
        else ClientAccount.of(requireNotNull(entry.server), "")?.origin == entry.server && ClientRoute.parse(entry.text)?.text == entry.text

    /** Writes one chosen proxy, only while this device still uses what the person compared it with. */
    fun apply(context: Context, entry: Entry, compared: String): Outcome = when {
        !valid(entry) || current(context, entry) != compared -> Outcome(false)
        entry.peers -> when (val result = LocalEngineHolder.usePeerProxy(context, requireNotNull(peerProxy(entry.text)))) {
            is LocalPeerProxySettings.Result.Applied -> Outcome(true, result.message)
            is LocalPeerProxySettings.Result.Refused -> Outcome(false, result.reason)
        }
        entry.traffic != null -> Outcome(entry.traffic.save(compared, entry.text))
        else -> Outcome(ClientProxyStore.shared(context).save(requireNotNull(entry.server), requireNotNull(ClientRoute.parse(entry.text))))
    }

    data class Outcome(val saved: Boolean,
        val detail: String = if (saved) tr("portable_proxies.saved_on_this_device", "Saved on this device.") else tr("portable_proxies.not_saved_its_setting_on_this_device",
            "Not saved. Its setting on this device may have changed."))

    fun label(entry: Entry): String = if (entry.peers) tr("portable_proxies.peers_and_trackers_on_this_device",
        "Peers and trackers on this device")
        else entry.traffic?.label ?: requireNotNull(entry.server).removePrefix("https://")

    fun shown(entry: Entry, text: String): String = if (!entry.peers) text else peerProxy(text)?.let {
        tr("portable_proxies.proxy",
            "{kind} proxy {value} · {carries}",
            LocalPeerProxySettings.kindName(it.kind), LocalPeerProxySettings.address(it), LocalPeerProxySettings.carriesName(it.carries))
    } ?: text
}

@Composable
internal fun ProxyPart(entries: List<PortableProxies.Entry>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var here by remember(entries) { mutableStateOf<Map<PortableProxies.Entry, String?>?>(null) }
    var chosen by remember(entries) { mutableStateOf<Set<PortableProxies.Entry>>(emptySet()) }
    var results by remember(entries) { mutableStateOf<Map<PortableProxies.Entry, PortableProxies.Outcome>>(emptyMap()) }
    var busy by remember(entries) { mutableStateOf(false) }
    LaunchedEffect(entries) { here = withContext(Dispatchers.IO) { entries.associateWith { PortableProxies.current(context, it) } } }
    Text(tr("portable_proxies.proxies_in_the_file", "Proxies in the file"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text(tr("portable_proxies.a_proxy_sees_where_its_traffic_goes",
        "A proxy sees where its traffic goes, so use only one you trust. Chosen traffic then goes only through it, and stops if it " +
        "does not answer. Nothing is tested here. If a proxy needs a sign-in, enter it in that proxy's settings."),
        style = MaterialTheme.typography.bodySmall)
    val known = here ?: return
    entries.forEach { entry ->
        val now = known[entry]
        val open = now != null && now != entry.text && entry !in results
        val state = when {
            entry in results -> results.getValue(entry).detail
            now == null -> tr("portable_proxies.the_proxy_saved_here_cannot_be_read",
                "The proxy saved here cannot be read. Change it in its own settings.")
            now == entry.text -> tr("portable_proxies.already_used_here", "Already used here.")
            now.isEmpty() && entry.traffic?.parent != null -> tr("portable_proxies.here_uses",
                "Here: uses {parentLabel}",
                entry.traffic.parent.label)
            now.isEmpty() -> tr("portable_proxies.here_no_proxy", "Here: no proxy")
            else -> tr("portable_proxies.here", "Here: {entry}", PortableProxies.shown(entry, now))
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(entry in chosen, enabled = open && !busy, role = Role.Checkbox) {
            chosen = if (it) chosen + entry else chosen - entry
        }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox("PortableProxies.1", entry in chosen, null, enabled = open && !busy)
            Text("${PortableProxies.label(entry)}\n${PortableProxies.shown(entry, entry.text)}\n$state")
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
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = !busy && chosen.isNotEmpty()) { Text(tr("portable_proxies.use_chosen_proxies",
        "Use {chosenCount} chosen proxies",
        chosen.size)) }
    if (results.isNotEmpty()) Text(tr("portable_proxies.of_proxies_saved",
        "{resultsCount} of {resultsCount2} proxies saved.",
        results.count { it.value.saved }, results.size),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
