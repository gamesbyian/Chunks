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
import io.github.gamesbyian.chunks.HomeServiceAccess
import io.github.gamesbyian.chunks.HomeServices
import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.PinnedServiceHttp
import io.github.gamesbyian.chunks.ServiceHttp
import io.github.gamesbyian.chunks.ServiceHttpFailure
import io.github.gamesbyian.chunks.ServiceHttpProblem
import io.github.gamesbyian.chunks.normalServiceBase
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import java.io.IOException
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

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
        protocol != "torrent" && protocol != "usenet" -> tr("discovery.prowlarr_connect.unknown_protocol_check_this_source_in_prowlarr",
            "Unknown protocol. Check this source in Prowlarr.")
        protocol != "torrent" -> tr("discovery.prowlarr_connect.usenet_indexer_chunks_searches_torrent_indexers_only",
            "Usenet indexer: Chunks searches torrent indexers only.")
        !enabled -> tr("discovery.prowlarr_connect.turned_off_in_prowlarr", "Turned off in Prowlarr.")
        textSearch == false -> tr("discovery.prowlarr_connect.no_general_text_search_reported_by_prowlarr",
            "No general text search reported by Prowlarr.")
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
                    url in managedByUrl -> tr("discovery.prowlarr_connect.saved_with_this_sign_in", "Saved with this sign-in")
                    saved[url]?.prowlarrBase == base -> tr("discovery.prowlarr_connect.saved_separately_here_sign_in_unchanged",
                        "Saved separately here. Sign-in unchanged.")
                    url in saved -> tr("discovery.prowlarr_connect.independent_source_sign_in_unchanged",
                        "Independent source. Sign-in unchanged.")
                    ix.unsupported == null -> tr("discovery.prowlarr_connect.available_to_add", "Available to add")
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

/** Verifies a Prowlarr instance and reads its advertised indexers. */
class ProwlarrClient internal constructor(
    private val gate: DiscoveryGate,
    private val http: ServiceHttp,
    /** Loopback interop with a disposable Prowlarr only; the production transport refuses plain HTTP anyway. */
    private val allowHttpForInterop: Boolean = false
) {
    internal constructor(gate: DiscoveryGate) : this(gate, PinnedServiceHttp(traffic = WebTraffic.PROWLARR))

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
        val root = normalServiceBase(base, allowHttpForInterop) ?: return ProwlarrCheck.Refused(NOT_HTTPS)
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
        val status = call(URI("$root/api/v1/system/status"), headers, NOT_PROWLARR, { blocked() == null }) {
            ExactRpcJson.objectBody(it)
        }
        blocked()?.let { return it }
        val identity = when (status) {
            is Reply.Received -> status.value
            is Reply.Refused -> return ProwlarrCheck.Refused(status.reason)
        }
        if (identity.optString("appName") != "Prowlarr") return ProwlarrCheck.Refused(NOT_PROWLARR)
        // The Discovery switch is checked again when the second request is sent.
        blocked()?.let { return it }
        val listed = call(URI("$root/api/v1/indexer"), headers, UNEXPECTED, { blocked() == null }, ExactRpcJson::arrayBody)
        blocked()?.let { return it }
        val array = when (listed) {
            is Reply.Received -> listed.value
            is Reply.Refused -> return ProwlarrCheck.Refused(listed.reason)
        }
        val seen = HashSet<Int>()
        val indexers = (0 until minOf(array.length(), MAX_INDEXERS)).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val indexer = readProwlarrIndexer(o) ?: return@mapNotNull null
            if (!seen.add(indexer.id)) return ProwlarrCheck.Refused(UNEXPECTED)
            indexer
        }
        return ProwlarrCheck.Connected(identity.optString("version").take(40), indexers, root, key, gate, ticket, source, this, array.length() - indexers.size)
    }

    private sealed interface Reply<out T> {
        data class Received<T>(val value: T) : Reply<T>
        data class Refused(val reason: String) : Reply<Nothing>
    }

    private fun <T> call(
        uri: URI, headers: Map<String, String>, malformed: String, current: () -> Boolean, decode: (String) -> T
    ): Reply<T> {
        val (code, body) = try { http.get(uri, headers, current) } catch (e: IOException) {
            val reason = when ((e as? ServiceHttpFailure)?.problem) {
                ServiceHttpProblem.INVALID_ADDRESS -> NOT_HTTPS
                ServiceHttpProblem.HOST_UNAVAILABLE -> NO_HOST
                ServiceHttpProblem.PRIVATE_ADDRESS -> LOCAL_NETWORK
                ServiceHttpProblem.REPLY_TOO_LARGE -> TOO_LARGE
                null -> OFFLINE
            }
            return Reply.Refused(reason)
        }
        return when (code) {
            200 -> try { Reply.Received(decode(body.decodeToString(throwOnInvalidSequence = true))) }
                catch (_: IOException) { Reply.Refused(malformed) }
            401, 403 -> Reply.Refused(KEY_REFUSED)
            in 300..399 -> Reply.Refused(REDIRECTED)
            404 -> Reply.Refused(NOT_PROWLARR)
            else -> Reply.Refused(UNEXPECTED)
        }
    }

    companion object {
        const val MAX_INDEXERS = 200
        val NOT_HTTPS: String get() = tr("discovery.prowlarr_connect.enter_the_https_address_of_your_prowlarr",
            "Enter the https:// address of your Prowlarr, as you open it in a browser.")
        val NO_HOST: String get() = tr("discovery.prowlarr_connect.that_prowlarr_address_could_not_be_found",
            "That Prowlarr address could not be found.")
        val LOCAL_NETWORK: String get() = tr("discovery.prowlarr_connect.that_prowlarr_is_on_a_private_network",
            "That Prowlarr is on a private network or this device. Allow a private address where you connect Prowlarr, or use a " +
            "public HTTPS address.")
        val TOO_LARGE: String get() = tr("discovery.prowlarr_connect.prowlarrs_answer_was_larger_than_chunks_reads",
            "Prowlarr's answer was larger than Chunks reads.")
        val OFFLINE: String get() = tr("discovery.prowlarr_connect.prowlarr_could_not_be_reached_check_the",
            "Prowlarr could not be reached. Check the address and your connection.")
        val KEY_REFUSED: String get() = tr("discovery.prowlarr_connect.prowlarr_refused_this_api_key_copy_it",
            "Prowlarr refused this API key. Copy it again from Prowlarr → Settings → General.")
        val REDIRECTED: String get() = tr("discovery.prowlarr_connect.that_address_redirected_elsewhere_enter_prowlarrs_own",
            "That address redirected elsewhere. Enter Prowlarr's own address, including any base path.")
        val NOT_PROWLARR: String get() = tr("discovery.prowlarr_connect.that_address_did_not_answer_as_prowlarr",
            "That address did not answer as Prowlarr.")
        val UNEXPECTED: String get() = tr("discovery.prowlarr_connect.prowlarr_gave_an_unexpected_answer_nothing_was",
            "Prowlarr gave an unexpected answer. Nothing was added.")
        val SOURCE_CHANGED: String get() = tr("discovery.prowlarr_connect.the_saved_prowlarr_sign_in_changed_choose",
            "The saved Prowlarr sign-in changed. Choose a current sign-in and review the indexers again.")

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
        if (o.added.isNotEmpty()) add(tr("discovery.prowlarr_connect.added",
            "Added {addedCount}: {added}.",
            o.added.size, o.added.joinToString()))
        if (o.alreadyThere.isNotEmpty()) add(tr("discovery.prowlarr_connect.already_added",
            "Already added: {alreadyThere}.",
            o.alreadyThere.joinToString()))
        if (o.independent.isNotEmpty()) add(tr("discovery.prowlarr_connect.managed_separately_in_sources",
            "Managed separately in Sources: {independent}.",
            o.independent.joinToString()))
        if (o.failed.isNotEmpty()) add(tr("discovery.prowlarr_connect.could_not_add", "Could not add: {failed}.", o.failed.joinToString()))
        if (o.memoryOnly) add(tr("discovery.prowlarr_connect.they_could_not_be_saved_securely_so",
            "They could not be saved securely, so they are kept only until Chunks closes."))
        if (isEmpty()) add(tr("discovery.prowlarr_connect.nothing_was_chosen", "Nothing was chosen."))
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
                ProwlarrCheck.Stopped -> tr("discovery.prowlarr_connect.discovery_is_off_so_chunks_did_not",
                    "Discovery is off, so Chunks did not contact Prowlarr.")
                is ProwlarrCheck.Connected -> if (read.indexers.isEmpty()) tr("discovery.prowlarr_connect.prowlarr_returned_no_readable_indexers",
                    "Prowlarr {version} returned no readable indexers.",
                    read.version) else null
            }
        }
    }
    Column(Modifier.fillMaxWidth().testTag(PROWLARR_TAG), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("discovery.prowlarr_connect.connect_prowlarr", "Connect Prowlarr"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text(tr("discovery.prowlarr_connect.optional_if_you_already_run_prowlarr_chunks",
            "Optional, if you already run Prowlarr. Chunks reads its indexer list with your API key, sent only to that address, and " +
            "never changes anything in Prowlarr. You choose which torrent indexers to add."),
            style = MaterialTheme.typography.bodySmall)
        val reusable = savedSources.filter { source ->
            source.prowlarrBase != null && source.apiKey?.let { FeedSubscription.validApiKey(it) } == true
        }.distinctBy { it.prowlarrBase to it.apiKey }
        if (reusable.isNotEmpty() && (checkSaved != null || disconnect != null)) {
            OutlinedButton(onClick = { showSaved = !showSaved }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(when {
                    showSaved -> tr("discovery.prowlarr_connect.hide_saved_prowlarr_sign_ins", "Hide saved Prowlarr sign-ins")
                    enabled -> tr("discovery.prowlarr_connect.use_a_saved_prowlarr_sign_in", "Use a saved Prowlarr sign-in")
                    else -> tr("discovery.prowlarr_connect.manage_saved_prowlarr_sign_ins", "Manage saved Prowlarr sign-ins")
                })
            }
            if (showSaved) reusable.forEach { source ->
                if (enabled && checkSaved != null) {
                    OutlinedButton(onClick = { beginCheck({ true }) { checkSaved(source) } }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$PROWLARR_TAG.saved.${source.id}")) {
                        Text(tr("discovery.prowlarr_connect.review_using_on",
                            "Review using {sourceLabel} on {host}",
                            source.label, source.host))
                    }
                }
                if (disconnect != null) OutlinedButton(onClick = {
                    stopRefresh()
                    if (!busy) reviewDisconnect = ProwlarrDisconnectReview.from(source, savedSources)
                }, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("discovery.prowlarr_connect.review_disconnect_for", "Review disconnect for {sourceLabel}", source.label))
                }
            }
        }
        val revoke = reviewDisconnect
        if (revoke != null && disconnect != null) ReviewableAlertDialog(onDismissRequest = { reviewDisconnect = null },
            title = { Text(tr("discovery.prowlarr_connect.disconnect_prowlarr_sign_in", "Disconnect Prowlarr sign-in?")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(tr("discovery.prowlarr_connect.remove_the_saved_key_for_from_these",
                        "Remove the saved key for {host} from these sources. Each source will need a new key before search.",
                        revoke.selected.host))
                    revoke.sources.forEach { Text(it.label) }
                }
            },
            confirmButton = { OutlinedButton(onClick = {
                if (busy || reviewDisconnect !== revoke) return@OutlinedButton
                confirmSensitive(tr("common.remove_a_saved_key", "Remove a saved key")) confirmed@{
                if (busy || reviewDisconnect !== revoke) return@confirmed
                reviewDisconnect = null
                discardReview()
                busy = true
                scope.launch {
                    try {
                        message = when (disconnect(revoke)) {
                            FeedSubscriptionStore.DisconnectResult.CONFIRMED -> tr("discovery.prowlarr_connect.prowlarr_sign_in_removed",
                                "Prowlarr sign-in removed.")
                            FeedSubscriptionStore.DisconnectResult.CHANGED -> tr("discovery.prowlarr_connect.the_saved_sources_changed_review_the_sign",
                                "The saved sources changed. Review the sign-in again.")
                            FeedSubscriptionStore.DisconnectResult.UNCONFIRMED -> tr("discovery.prowlarr_connect.the_sign_in_removal_could_not_be",
                                "The sign-in removal could not be confirmed. Review the saved sources.")
                        }
                    } finally { busy = false }
                }
                }
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.prowlarr_connect.disconnect_sign_in", "Disconnect sign-in")) } },
            dismissButton = { OutlinedButton(onClick = { reviewDisconnect = null },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) } })
        OutlinedTextField(base, { base = it.take(300); discardReview() }, label = { Text(tr("discovery.prowlarr_connect.prowlarr_address_https",
            "Prowlarr address (https://…)")) }, singleLine = true,
            enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("$PROWLARR_TAG.base"))
        HomeServiceAccess(base, HomeServices.Use.SOURCES, enabled = !busy)
        SecurePasswordInput(key, { key = it.take(200); discardReview() }, label = tr("discovery.prowlarr_connect.prowlarr_api_key",
            "Prowlarr API key"), enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("$PROWLARR_TAG.key"))
        Button(onClick = {
            val submittedBase = base
            val submittedKey = key
            beginCheck({ base == submittedBase && key == submittedKey }) { check(submittedBase, submittedKey) }
        }, enabled = enabled && !busy && base.isNotBlank() && key.isNotBlank(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$PROWLARR_TAG.check")) {
            Text(if (busy) tr("common.checking", "Checking…") else tr("discovery.prowlarr_connect.show_prowlarrs_indexers", "Show Prowlarr's indexers"))
        }
        if (!enabled) Text(tr("discovery.prowlarr_connect.turn_on_discovery_to_connect", "Turn on Discovery to connect."), style = MaterialTheme.typography.bodySmall)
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
                                message = tr("discovery.prowlarr_connect.refreshed_at_new_or_changed_no_longer",
                                    "Refreshed at {getTimeInstanceFormat}. {changed} new or changed · {keysCount} no longer listed.",
                                    java.text.DateFormat.getTimeInstance().format(java.util.Date()), changed, (old.keys - fresh.keys).size)
                            } else {
                                stopRefresh()
                                message = tr("discovery.prowlarr_connect.refresh_stopped_showing_the_earlier_response",
                                    "Refresh stopped. Showing the earlier response. {message}",
                                    ((response as? ProwlarrCheck.Refused)?.message ?: tr("discovery.prowlarr_connect.review_the_sign_in_again",
                                        "Review the sign-in again.")))
                            }
                        }
                    })
                IndexerChanges(differences)
                Text(tr("discovery.prowlarr_connect.compared_saved_endpoints_with_this_response_links",
                    "Compared saved endpoints with this response. Links, names and sign-ins stay unchanged."))
                if (comparison.absent.isNotEmpty()) {
                    Text(tr("discovery.prowlarr_connect.not_listed_in_this_response_for_the",
                        "Not listed in this response for the selected sign-in. The list may be incomplete."))
                    comparison.absent.forEach { label -> Text(label) }
                }
            }
            if (connected.skipped > 0) Text(tr("discovery.prowlarr_connect.incomplete_response_review_entries_exceeded_the_limit",
                "Incomplete response review · {skipped} entries exceeded the limit or lacked a usable ID. Absence does not establish " +
                "removal.",
                connected.skipped))
            if (connected.indexers.isEmpty()) return@let
            Text(tr("discovery.prowlarr_connect.prowlarr_indexer_s_nothing_is_added_until",
                "Prowlarr {version}: {indexersCount} indexer(s). Nothing is added until you choose.",
                connected.version, connected.indexers.size),
                style = MaterialTheme.typography.bodyMedium)
            var category by remember(connected) { mutableStateOf("") }
            val number = category.toIntOrNull()
            if (connected.indexers.any { it.categories.isNotEmpty() }) {
                OutlinedTextField(category, { if (it.length <= 5 && it.all { c -> c in '0'..'9' }) category = it },
                    label = { Text(tr("discovery.prowlarr_connect.find_indexers_by_category_number", "Find indexers by category number")) }, enabled = !busy, singleLine = true)
                Text(tr("discovery.prowlarr_connect.only_reported_categories_are_searchable_here_selected",
                    "Only reported categories are searchable here. Selected sources stay visible. This filter does not change saved " +
                    "searches."))
            }
            val shown = connected.indexers.filter { ix ->
                category.isEmpty() || ix.id in chosen || number != null && number in ix.categories
            }
            if (shown.isEmpty()) Text(tr("discovery.prowlarr_connect.no_indexer_in_this_response_reported_that",
                "No indexer in this response reported that category."))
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
                        Text(reason ?: (tr("discovery.prowlarr_connect.torrent_indexer",
                            "{privacy} torrent indexer",
                            ix.privacy.replaceFirstChar { it.titlecase(Locale.ROOT) }.ifEmpty { tr("discovery.prowlarr_connect.torrent",
                            "Torrent") })),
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
                        catch (_: Exception) { tr("common.the_indexers_could_not_be_added", "The indexers could not be added.") } }
                    if (picked.isNotEmpty()) { result = null; chosen = emptySet(); key = "" }
                    busy = false
                }
            }, enabled = chosen.isNotEmpty() && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$PROWLARR_TAG.add")) {
                Text(tr("discovery.prowlarr_connect.add_indexer",
                    "Add {chosenCount} indexer{chosenCount, plural, one {} other {s}}",
                    chosen.size))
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
        }, enabled = available, modifier = place) { Text(tr("discovery.prowlarr_connect.refresh_and_compare_now", "Refresh and compare now")) }
        OutlinedButton(onClick = {
            if (running) stop()
            else if (available && review.current() && lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED) start(false)
        }, enabled = running || available, modifier = place) {
            Text(if (running) tr("discovery.prowlarr_connect.stop_refreshing_indexers", "Stop refreshing indexers") else tr("discovery.prowlarr_connect.refresh_this_sign_in_every_15_minutes",
                "Refresh this sign-in every 15 minutes"))
        }
    }
    Text(tr("discovery.prowlarr_connect.reads_status_and_indexers_only_while_this",
        "Reads status and indexers only while this review stays open. Selecting an indexer or leaving stops checks. New sources stay " +
        "off."),
        style = MaterialTheme.typography.bodySmall)
}
