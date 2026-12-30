package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import io.github.gamesbyian.chunks.SecurePasswordInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import io.github.gamesbyian.chunks.Button
import io.github.gamesbyian.chunks.Checkbox
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.SOURCE_AUTHORITY_CHANGED
import io.github.gamesbyian.chunks.HomeServiceAccess
import io.github.gamesbyian.chunks.HomeServices
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.TorrentLinkTransportRefusal
import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.defaultTorrentLinkTransport
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * P6 existing-service connection: one Prowlarr instance the person already runs. Chunks reads its status and indexer
 * list with the person's API key (sent only as Prowlarr's `X-Api-Key` header, to that one origin), never changes
 * anything in Prowlarr, and adds only the torrent indexers the person ticks, each as an ordinary Torznab source at
 * Prowlarr's own per-indexer endpoint. Every request checks the Discovery switch when it is sent.
 */
data class ProwlarrIndexer(val id: Int, val name: String, val protocol: String, val enabled: Boolean, val privacy: String,
                           val categories: Map<Int, String> = emptyMap(), val textSearch: Boolean? = null,
                           val categoriesIncomplete: Boolean = false) {
    /** Why Chunks cannot use this indexer, or null when it can. */
    val unsupported: String? get() = when {
        protocol !in setOf("torrent", "usenet") -> "Unknown protocol. Check this source in Prowlarr."
        protocol != "torrent" -> "Usenet indexer: Chunks searches torrent indexers only."
        !enabled -> "Turned off in Prowlarr."
        textSearch == false -> "No general text search reported by Prowlarr."
        else -> null
    }
    override fun toString() = "ProwlarrIndexer($id, ${name.take(40)}, $protocol)"
}

sealed class ProwlarrCheck {
    class Connected internal constructor(
        val version: String, val indexers: List<ProwlarrIndexer>,
        private val base: String, private val apiKey: String,
        private val gate: DiscoveryGate, private val ticket: DiscoveryGate.Ticket,
        private val source: FeedSubscriptionStore.SourceTicket?,
        private val client: ProwlarrClient, val skipped: Int
    ) : ProwlarrCheck() {
        internal fun current(): Boolean = gate.stillAllowed(ticket) && source?.current != false

        internal fun refresh(active: () -> Boolean): ProwlarrCheck {
            val saved = source ?: return ProwlarrCheck.Stopped
            return client.checkSaved(saved) { current() && active() }
        }

        /** Compare the saved sign-in's exact endpoints with this response, without importing or searching. */
        internal fun compareSaved(roster: List<FeedSubscription>): ProwlarrComparison? {
            if (!current()) return null
            val selected = source?.source ?: return null
            val managed = ProwlarrDisconnectReview.from(selected, roster)?.sources ?: return null
            val endpoints = indexers.associateBy { ProwlarrClient.torznabUrl(base, it) }
            val managedByUrl = managed.associateBy { it.url }
            val saved = roster.associateBy { it.url }
            val labels = endpoints.mapNotNull { (url, ix) ->
                val status = when {
                    url in managedByUrl -> "Saved with this sign-in"
                    saved[url]?.prowlarrBase == base -> "Saved separately here. Sign-in unchanged."
                    url in saved -> "Independent source. Sign-in unchanged."
                    ix.unsupported == null -> "Available to add"
                    else -> return@mapNotNull null
                }
                ix.id to status
            }.toMap()
            val absent = managed.filter { it.url !in endpoints }.map { it.label }
            return ProwlarrComparison(labels, absent).takeIf { current() }
        }

        internal fun saveSelected(store: FeedSubscriptionStore, selected: Set<Int>, now: Long): ProwlarrImport.Outcome? {
            var saved: ProwlarrImport.Outcome? = null
            gate.publishIfAllowed(ticket) {
                val save = {
                    saved = ProwlarrImport.saveVerified(store, base, apiKey, indexers.filter { it.id in selected }, now)
                }
                if (source == null) save() else store.publishIfCurrent(listOf(source)) {
                    if (store.ticket(source.source) === source) save()
                }
            }
            return saved
        }
    }
    data class Refused(val message: String) : ProwlarrCheck()
    object Stopped : ProwlarrCheck()
}

/** One bounded GET with headers; no redirects are followed. */
fun interface ServiceHttp {
    /** Status and body, or throws [IOException] with a person-readable message. */
    fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray>

    fun get(uri: URI, headers: Map<String, String>, current: () -> Boolean): Pair<Int, ByteArray> {
        if (!current()) throw ServiceRequestNotSent(SOURCE_AUTHORITY_CHANGED)
        return get(uri, headers)
    }

    /**
     * One signed JSON POST, never retried. [ServiceRequestNotSent] proves nothing left the
     * device; any other [IOException] means the request may have been received.
     */
    fun postJson(uri: URI, headers: Map<String, String>, body: ByteArray): Pair<Int, ByteArray> =
        throw ServiceRequestNotSent("This service connection cannot send requests. Nothing was sent.")

    /**
     * One GET that asks the service to act (such as a Plex library scan), never retried. Like [postJson],
     * [ServiceRequestNotSent] proves nothing left the device; any other [IOException] means it may have been received.
     */
    fun sendGet(uri: URI, headers: Map<String, String>, current: () -> Boolean): Pair<Int, ByteArray> =
        throw ServiceRequestNotSent("This service connection cannot send requests. Nothing was sent.")
}

/** Refused before any connection was opened: nothing was sent. */
class ServiceRequestNotSent(message: String) : IOException(message)

/** The production [ServiceHttp]: HTTPS only, public or allowed in [HomeServices], DNS pinned and checked per request, the pinned transport. */
internal class PinnedServiceHttp(
    private val resolve: (String) -> List<InetAddress> = WebTraffic.PROWLARR.lease().resolver { InetAddress.getAllByName(it).toList() },
    transport: TorrentLinkTransport? = null,
    private val timeoutMs: Int = 15_000,
    private val use: HomeServices.Use = HomeServices.Use.SOURCES,
    traffic: WebTraffic = WebTraffic.PROWLARR
) : ServiceHttp {
    private val transport = transport ?: defaultTorrentLinkTransport(traffic, use)

    override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> = exchange(uri, headers, null)

    override fun get(uri: URI, headers: Map<String, String>, current: () -> Boolean): Pair<Int, ByteArray> =
        exchange(uri, headers, null, current)

    override fun postJson(uri: URI, headers: Map<String, String>, body: ByteArray): Pair<Int, ByteArray> =
        exchange(uri, headers, body)

    override fun sendGet(uri: URI, headers: Map<String, String>, current: () -> Boolean): Pair<Int, ByteArray> =
        exchange(uri, headers, null, current, write = true)

    private fun exchange(uri: URI, headers: Map<String, String>, body: ByteArray?,
                         current: () -> Boolean = { true }, write: Boolean = body != null): Pair<Int, ByteArray> {
        // Every refusal before the transport connects proves the request was not sent.
        fun notSent(reason: String): Nothing =
            if (!write) throw IOException(reason) else throw ServiceRequestNotSent(reason)
        if (!current()) notSent(SOURCE_AUTHORITY_CHANGED)
        val check = TorrentLinkCheck.inspect(uri.toString()) as? TorrentLinkCheck.Fetchable
            ?: notSent(ProwlarrClient.NOT_HTTPS)
        val host = check.uri.host ?: notSent(ProwlarrClient.NOT_HTTPS)
        val addresses = try { resolve(host) } catch (_: UnknownHostException) { notSent(ProwlarrClient.NO_HOST) }
        if (!current()) notSent(SOURCE_AUTHORITY_CHANGED)
        if (addresses.isEmpty()) notSent(ProwlarrClient.NO_HOST)
        if (!HomeServices.admits(check.uri, addresses, use)) notSent(ProwlarrClient.LOCAL_NETWORK)
        try {
            (if (body == null) transport.getSigned(check.uri, addresses, timeoutMs, headers, current)
                else transport.postJsonSigned(check.uri, addresses, timeoutMs, headers, body)).use { hop ->
                if (hop.contentLength > ProwlarrClient.MAX_BYTES) throw IOException(ProwlarrClient.TOO_LARGE)
                val out = java.io.ByteArrayOutputStream()
                hop.body().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (out.size() + n > ProwlarrClient.MAX_BYTES) throw IOException(ProwlarrClient.TOO_LARGE)
                        out.write(buffer, 0, n)
                    }
                }
                return hop.status to out.toByteArray()
            }
        } catch (refused: TorrentLinkTransportRefusal) { notSent(refused.reason) }
    }
}

class ProwlarrClient internal constructor(
    private val gate: DiscoveryGate,
    private val http: ServiceHttp,
    /** Loopback interop with a disposable Prowlarr only; the production transport refuses plain HTTP anyway. */
    private val allowHttpForInterop: Boolean = false
) {
    internal constructor(gate: DiscoveryGate) : this(gate, PinnedServiceHttp())

    /** Read Prowlarr's identity, then its indexers; nothing is written anywhere. */
    fun check(base: String, apiKey: String): ProwlarrCheck = check(base, apiKey, source = null)

    internal fun checkSaved(source: FeedSubscriptionStore.SourceTicket, active: () -> Boolean = { true }): ProwlarrCheck {
        val saved = source.source
        val base = saved.prowlarrBase?.takeIf { FeedSubscription.prowlarrBaseFor(it, saved.url, saved.kind) == it }
        val key = saved.apiKey
        if (!source.current || base == null || key == null) return ProwlarrCheck.Refused(SOURCE_CHANGED)
        return check(base, key, source, active)
    }

    private fun check(base: String, apiKey: String, source: FeedSubscriptionStore.SourceTicket?, active: () -> Boolean = { true }): ProwlarrCheck {
        val root = normalBase(base, allowHttpForInterop) ?: return ProwlarrCheck.Refused(NOT_HTTPS)
        val key = apiKey.trim()
        if (!FeedSubscription.validApiKey(key)) return ProwlarrCheck.Refused(FeedSubscriptionStore.API_KEY)
        val headers = mapOf("X-Api-Key" to key, "Accept" to "application/json")
        val ticket = gate.begin() ?: return ProwlarrCheck.Stopped
        fun blocked(): ProwlarrCheck? = when {
            !active() || !gate.stillAllowed(ticket) -> ProwlarrCheck.Stopped
            source?.current == false -> ProwlarrCheck.Refused(SOURCE_CHANGED)
            else -> null
        }
        blocked()?.let { return it }
        val status = call(URI("$root/api/v1/system/status"), headers) { blocked() == null }
        blocked()?.let { return it }
        if (status is ProwlarrCheck.Refused) return status
        val identity = (status as Reply).json as? JSONObject ?: return ProwlarrCheck.Refused(NOT_PROWLARR)
        if (identity.optString("appName") != "Prowlarr") return ProwlarrCheck.Refused(NOT_PROWLARR)
        // The Discovery switch is checked again when the second request is sent.
        blocked()?.let { return it }
        val listed = call(URI("$root/api/v1/indexer"), headers) { blocked() == null }
        blocked()?.let { return it }
        if (listed is ProwlarrCheck.Refused) return listed
        val array = (listed as Reply).json as? JSONArray ?: return ProwlarrCheck.Refused(UNEXPECTED)
        val indexers = (0 until minOf(array.length(), MAX_INDEXERS)).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            readProwlarrIndexer(o)
        }
        if (indexers.distinctBy(ProwlarrIndexer::id).size != indexers.size) return ProwlarrCheck.Refused(UNEXPECTED)
        return ProwlarrCheck.Connected(identity.optString("version").take(40), indexers, root, key, gate, ticket, source, this, array.length() - indexers.size)
    }

    private class Reply(val json: Any?)

    private fun call(uri: URI, headers: Map<String, String>, current: () -> Boolean): Any {
        val (code, body) = try { http.get(uri, headers, current) } catch (e: IOException) {
            return ProwlarrCheck.Refused(e.message?.takeIf { it in MESSAGES } ?: OFFLINE)
        }
        return when (code) {
            200 -> Reply(runCatching { val text = String(body, Charsets.UTF_8).trim()
                if (text.startsWith("[")) JSONArray(text) else JSONObject(text) }.getOrNull())
            401, 403 -> ProwlarrCheck.Refused(KEY_REFUSED)
            in 300..399 -> ProwlarrCheck.Refused(REDIRECTED)
            404 -> ProwlarrCheck.Refused(NOT_PROWLARR)
            else -> ProwlarrCheck.Refused(UNEXPECTED)
        }
    }

    companion object {
        const val MAX_BYTES = 1024 * 1024
        const val MAX_INDEXERS = 200
        const val NOT_HTTPS = "Enter the https:// address of your Prowlarr, as you open it in a browser."
        const val NO_HOST = "That Prowlarr address could not be found."
        const val LOCAL_NETWORK = "That Prowlarr is on a private network or this device. Allow a private address where you connect Prowlarr, or use a public HTTPS address."
        const val TOO_LARGE = "Prowlarr's answer was larger than Chunks reads."
        const val OFFLINE = "Prowlarr could not be reached. Check the address and your connection."
        const val KEY_REFUSED = "Prowlarr refused this API key. Copy it again from Prowlarr → Settings → General."
        const val REDIRECTED = "That address redirected elsewhere. Enter Prowlarr's own address, including any base path."
        const val NOT_PROWLARR = "That address did not answer as Prowlarr."
        const val UNEXPECTED = "Prowlarr gave an unexpected answer. Nothing was added."
        const val SOURCE_CHANGED = "The saved Prowlarr sign-in changed. Choose a current sign-in and review the indexers again."
        private val MESSAGES = setOf(NOT_HTTPS, NO_HOST, LOCAL_NETWORK, TOO_LARGE)

        /** `scheme://host[:port][/base]` without a trailing slash; no query, fragment or sign-in in the address. */
        fun normalBase(raw: String, allowHttp: Boolean = false): String? {
            val uri = try { URI(raw.trim()) } catch (_: Exception) { return null }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (!(scheme == "https" || (allowHttp && scheme == "http")) || uri.host.isNullOrEmpty() ||
                uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
            val path = uri.rawPath.orEmpty().trimEnd('/')
            if (path.split('/').any { it == ".." || it == "." }) return null
            return "$scheme://${uri.host.lowercase(Locale.ROOT)}" + (if (uri.port == -1) "" else ":${uri.port}") + path
        }

        /** Prowlarr's own Torznab endpoint for one indexer. */
        fun torznabUrl(base: String, indexer: ProwlarrIndexer) = "$base/${indexer.id}/api"
    }
}

/** Adds the ticked indexers as Torznab sources; an indexer already added is reported, never duplicated. */
internal object ProwlarrImport {
    data class Outcome(
        val added: List<String>, val alreadyThere: List<String>, val independent: List<String>,
        val failed: List<String>, val memoryOnly: Boolean
    )

    fun saveVerified(store: FeedSubscriptionStore, base: String, apiKey: String, chosen: List<ProwlarrIndexer>, now: Long): Outcome {
        val added = ArrayList<String>()
        val there = ArrayList<String>()
        val independent = ArrayList<String>()
        val failed = ArrayList<String>()
        var memory = false
        val existing = store.list().associateBy { it.url }
        chosen.filter { it.unsupported == null }.forEach { ix ->
            val url = ProwlarrClient.torznabUrl(base, ix)
            val known = existing[url]
            if (known != null) {
                // Older independent credentials can still reopen through the roster key.
                // Only sources created with a Prowlarr key belong to its disconnect authority.
                if (known.prowlarrBase == base) there += ix.name else independent += known.label
                return@forEach
            }
            when (val saved = store.add("${ix.name} · Prowlarr", url, now, FeedSubscription.Kind.TORZNAB, apiKey, prowlarrBase = base)) {
                is FeedSubscriptionStore.Saved.Persisted -> added += ix.name
                is FeedSubscriptionStore.Saved.MemoryOnly -> { added += ix.name; memory = true }
                is FeedSubscriptionStore.Saved.Refused -> failed += ix.name
            }
        }
        return Outcome(added, there, independent, failed, memory)
    }

    fun describe(o: Outcome): String = buildList {
        if (o.added.isNotEmpty()) add("Added ${o.added.size}: ${o.added.joinToString()}.")
        if (o.alreadyThere.isNotEmpty()) add("Already added: ${o.alreadyThere.joinToString()}.")
        if (o.independent.isNotEmpty()) add("Managed separately in Sources: ${o.independent.joinToString()}.")
        if (o.failed.isNotEmpty()) add("Could not add: ${o.failed.joinToString()}.")
        if (o.memoryOnly) add("They could not be saved securely, so they are kept only until Chunks closes.")
        if (isEmpty()) add("Nothing was chosen.")
    }.joinToString(" ")
}

internal const val PROWLARR_TAG = "chunks.discover.prowlarr"

internal class ProwlarrComparison(val labels: Map<Int, String>, val absent: List<String>)

internal class ProwlarrDisconnectReview private constructor(val selected: FeedSubscription, val sources: List<FeedSubscription>) {
    companion object {
        fun from(selected: FeedSubscription, roster: List<FeedSubscription>): ProwlarrDisconnectReview? {
            val base = selected.prowlarrBase ?: return null
            val key = selected.apiKey ?: return null
            if (selected !in roster) return null
            val sources = roster.filter { it.prowlarrBase == base && it.apiKey == key }
            return ProwlarrDisconnectReview(selected, sources)
        }
    }
}

@Composable
internal fun ProwlarrConnectSection(
    enabled: Boolean,
    check: (String, String) -> ProwlarrCheck,
    import: (ProwlarrCheck.Connected, Set<Int>) -> String,
    savedSources: List<FeedSubscription> = emptyList(),
    checkSaved: ((FeedSubscription) -> ProwlarrCheck)? = null,
    disconnect: (suspend (ProwlarrDisconnectReview) -> FeedSubscriptionStore.DisconnectResult)? = null
) {
    val confirmSensitive = rememberSensitiveActionGate()
    val scope = rememberCoroutineScope()
    val stillEnabled by rememberUpdatedState(enabled)
    // The address and key are private: in memory only, never in saved state.
    var base by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ProwlarrCheck?>(null) }
    var chosen by remember { mutableStateOf(setOf<Int>()) }
    var message by remember { mutableStateOf<String?>(null) }
    var showSaved by remember { mutableStateOf(false) }
    var reviewDisconnect by remember { mutableStateOf<ProwlarrDisconnectReview?>(null) }
    var differences by remember { mutableStateOf(emptyList<IndexerChange>()) }
    var refresh by remember { mutableStateOf<ProwlarrRefresh?>(null) }
    fun stopRefresh() {
        refresh?.stop()
        refresh = null
    }
    fun discardReview() {
        stopRefresh()
        result = null
        differences = emptyList()
        chosen = emptySet()
        message = null
    }
    LaunchedEffect(enabled) { if (!enabled) discardReview() }
    fun beginCheck(stillCurrent: () -> Boolean, readIndexers: () -> ProwlarrCheck) {
        if (!stillEnabled || busy) return
        busy = true
        discardReview()
        scope.launch {
            val read = withContext(Dispatchers.IO) {
                try { readIndexers() } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { ProwlarrCheck.Refused(ProwlarrClient.UNEXPECTED) }
            }
            busy = false
            if (!stillEnabled || !stillCurrent()) return@launch
            if (read is ProwlarrCheck.Connected && !read.current()) {
                message = ProwlarrClient.SOURCE_CHANGED
                return@launch
            }
            result = read
            message = when (read) {
                is ProwlarrCheck.Refused -> read.message
                ProwlarrCheck.Stopped -> "Discovery is off, so Chunks did not contact Prowlarr."
                is ProwlarrCheck.Connected -> if (read.indexers.isEmpty()) "Prowlarr ${read.version} returned no readable indexers." else null
            }
        }
    }
    Column(Modifier.fillMaxWidth().testTag(PROWLARR_TAG), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Connect Prowlarr", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text("Optional, if you already run Prowlarr. Chunks reads its indexer list with your API key, sent only to that " +
            "address, and never changes anything in Prowlarr. You choose which torrent indexers to add.",
            style = MaterialTheme.typography.bodySmall)
        val reusable = savedSources.filter { source ->
            source.prowlarrBase != null && source.apiKey?.let { FeedSubscription.validApiKey(it) } == true
        }.distinctBy { it.prowlarrBase to it.apiKey }
        if (reusable.isNotEmpty() && (checkSaved != null || disconnect != null)) {
            OutlinedButton(onClick = { showSaved = !showSaved }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(when {
                    showSaved -> "Hide saved Prowlarr sign-ins"
                    enabled -> "Use a saved Prowlarr sign-in"
                    else -> "Manage saved Prowlarr sign-ins"
                })
            }
            if (showSaved) reusable.forEach { source ->
                if (enabled && checkSaved != null) {
                    OutlinedButton(onClick = { beginCheck({ true }) { checkSaved(source) } }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$PROWLARR_TAG.saved.${source.id}")) {
                        Text("Review using ${source.label} on ${source.host}")
                    }
                }
                if (disconnect != null) OutlinedButton(onClick = {
                    stopRefresh()
                    if (!busy) reviewDisconnect = ProwlarrDisconnectReview.from(source, savedSources)
                }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Review disconnect for ${source.label}")
                }
            }
        }
        val revoke = reviewDisconnect
        if (revoke != null && disconnect != null) ReviewableAlertDialog(onDismissRequest = { reviewDisconnect = null },
            title = { Text("Disconnect Prowlarr sign-in?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Remove the saved key for ${revoke.selected.host} from these sources. Each source will need a new key before search.")
                    revoke.sources.forEach { Text(it.label) }
                }
            },
            confirmButton = { OutlinedButton(onClick = {
                if (busy || reviewDisconnect !== revoke) return@OutlinedButton
                confirmSensitive("Remove a saved key") confirmed@{
                if (busy || reviewDisconnect !== revoke) return@confirmed
                reviewDisconnect = null
                discardReview()
                busy = true
                scope.launch {
                    try {
                        message = when (disconnect(revoke)) {
                            FeedSubscriptionStore.DisconnectResult.CONFIRMED -> "Prowlarr sign-in removed."
                            FeedSubscriptionStore.DisconnectResult.CHANGED -> "The saved sources changed. Review the sign-in again."
                            FeedSubscriptionStore.DisconnectResult.UNCONFIRMED -> "The sign-in removal could not be confirmed. Review the saved sources."
                        }
                    } finally { busy = false }
                }
                }
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Disconnect sign-in") } },
            dismissButton = { OutlinedButton(onClick = { reviewDisconnect = null },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } })
        OutlinedTextField(base, { base = it.take(300); discardReview() }, label = { Text("Prowlarr address (https://…)") }, singleLine = true,
            enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("$PROWLARR_TAG.base"))
        HomeServiceAccess(base, HomeServices.Use.SOURCES, enabled = !busy)
        SecurePasswordInput(key, { key = it.take(200); discardReview() }, label = "Prowlarr API key", enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("$PROWLARR_TAG.key"))
        Button(onClick = {
            val submittedBase = base
            val submittedKey = key
            beginCheck({ base == submittedBase && key == submittedKey }) { check(submittedBase, submittedKey) }
        }, enabled = enabled && !busy && base.isNotBlank() && key.isNotBlank(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$PROWLARR_TAG.check")) {
            Text(if (busy) "Checking…" else "Show Prowlarr's indexers")
        }
        if (!enabled) Text("Turn on Discovery to connect.", style = MaterialTheme.typography.bodySmall)
        (result as? ProwlarrCheck.Connected)?.takeIf { enabled && it.current() }?.let { connected ->
            val comparison = connected.compareSaved(savedSources)
            if (comparison != null) {
                ProwlarrRefreshControl(connected, refresh, !busy && chosen.isEmpty() && reviewDisconnect == null,
                    start = { once ->
                        if (result === connected && stillEnabled && !busy && chosen.isEmpty() &&
                            reviewDisconnect == null && refresh == null && connected.current()) {
                            refresh = ProwlarrRefresh(connected, once)
                        }
                    }, stop = { stopRefresh() },
                    received = { session, response ->
                        if (session === refresh && session.active && result === connected && connected.current() &&
                            stillEnabled && !busy && chosen.isEmpty()) {
                            if (response is ProwlarrCheck.Connected && response.current()) {
                                val old = connected.indexers.associateBy { it.id }
                                val fresh = response.indexers.associateBy { it.id }
                                val changed = fresh.count { (id, item) -> old[id] != item }
                                session.stop()
                                refresh = if (session.once) null else ProwlarrRefresh(response, false)
                                differences = compareIndexers(connected.indexers, response.indexers)
                                result = response
                                message = "Refreshed at ${java.text.DateFormat.getTimeInstance().format(java.util.Date())}. " +
                                    "$changed new or changed · ${(old.keys - fresh.keys).size} no longer listed."
                            } else {
                                stopRefresh()
                                message = "Refresh stopped. Showing the earlier response. " +
                                    ((response as? ProwlarrCheck.Refused)?.message ?: "Review the sign-in again.")
                            }
                        }
                    })
                IndexerChanges(differences)
                Text("Compared saved endpoints with this response. Links, names and sign-ins stay unchanged.")
                if (comparison.absent.isNotEmpty()) {
                    Text("Not listed in this response for the selected sign-in. The list may be incomplete.")
                    comparison.absent.forEach { label -> Text(label) }
                }
            }
            if (connected.skipped > 0) Text("Incomplete response review · ${connected.skipped} entries exceeded the limit or lacked a usable ID. Absence does not establish removal.")
            if (connected.indexers.isEmpty()) return@let
            Text("Prowlarr ${connected.version}: ${connected.indexers.size} indexer(s). Nothing is added until you choose.",
                style = MaterialTheme.typography.bodyMedium)
            var category by remember(connected) { mutableStateOf("") }
            val number = category.toIntOrNull()
            if (connected.indexers.any { it.categories.isNotEmpty() }) {
                OutlinedTextField(category, { if (it.length <= 5 && it.all { c -> c in '0'..'9' }) category = it },
                    label = { Text("Find indexers by category number") }, enabled = !busy, singleLine = true)
                Text("Only reported categories are searchable here. Selected sources stay visible. This filter does not change saved searches.")
            }
            val shown = connected.indexers.filter { ix ->
                category.isEmpty() || ix.id in chosen || number != null && number in ix.categories
            }
            if (shown.isEmpty()) Text("No indexer in this response reported that category.")
            shown.forEach { ix ->
                val reason = ix.unsupported
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = ix.id in chosen, enabled = reason == null && !busy,
                    role = Role.Checkbox, onValueChange = { on ->
                        if (result === connected && connected.current() && stillEnabled && !busy && reviewDisconnect == null) {
                            stopRefresh()
                            chosen = if (on) chosen + ix.id else chosen - ix.id
                        }
                    })
                    .testTag("$PROWLARR_TAG.indexer.${ix.id}"), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox("ProwlarrConnect.1", checked = ix.id in chosen, onCheckedChange = null, enabled = reason == null)
                    Column(Modifier.weight(1f)) {
                        Text(ix.name, style = MaterialTheme.typography.bodyMedium)
                        comparison?.labels?.get(ix.id)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        Text(reason ?: (ix.privacy.replaceFirstChar { it.titlecase(Locale.ROOT) }.ifEmpty { "Torrent" } + " torrent indexer"),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (ix.protocol == "torrent") ProwlarrCategoryReview(ix, number)
            }
            Button(onClick = {
                if (busy || !stillEnabled || result !== connected || !connected.current()) return@Button
                val picked = chosen
                busy = true
                scope.launch {
                    message = withContext(Dispatchers.IO) {
                        try { import(connected, picked) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) { "The indexers could not be added." } }
                    if (picked.isNotEmpty()) { result = null; chosen = emptySet(); key = "" }
                    busy = false
                }
            }, enabled = chosen.isNotEmpty() && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$PROWLARR_TAG.add")) {
                Text("Add ${chosen.size} indexer" + if (chosen.size == 1) "" else "s")
            }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$PROWLARR_TAG.message")) }
    }
}

private class ProwlarrRefresh(val owner: ProwlarrCheck.Connected, val once: Boolean) {
    @Volatile var active = true
        private set
    fun stop() { active = false }
}

@Composable
private fun ProwlarrRefreshControl(review: ProwlarrCheck.Connected, session: ProwlarrRefresh?, available: Boolean,
                                   start: (Boolean) -> Unit, stop: () -> Unit,
                                   received: (ProwlarrRefresh, ProwlarrCheck) -> Unit) {
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val deliver by androidx.compose.runtime.rememberUpdatedState(received)
    androidx.compose.runtime.DisposableEffect(session, lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) stop()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            session?.stop()
        }
    }
    LaunchedEffect(session, review) {
        if (session == null || session.owner !== review || !session.active) return@LaunchedEffect
        if (!session.once) kotlinx.coroutines.delay(15 * 60_000L)
        val job = coroutineContext[kotlinx.coroutines.Job]!!
        val response = withContext(Dispatchers.IO) {
            try { review.refresh { job.isActive && session.active } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { ProwlarrCheck.Refused(ProwlarrClient.UNEXPECTED) }
        }
        deliver(session, response)
    }
    val running = session?.active == true
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (!running) OutlinedButton({
            if (available && review.current() && lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED) start(true)
        }, enabled = available, modifier = place) { Text("Refresh and compare now") }
        OutlinedButton(onClick = {
            if (running) stop()
            else if (available && review.current() && lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED) start(false)
        }, enabled = running || available, modifier = place) {
            Text(if (running) "Stop refreshing indexers" else "Refresh this sign-in every 15 minutes")
        }
    }
    Text("Reads status and indexers only while this review stays open. Selecting an indexer or leaving stops checks. New sources stay off.",
        style = MaterialTheme.typography.bodySmall)
}
