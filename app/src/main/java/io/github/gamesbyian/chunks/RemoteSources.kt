package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.RemotePeerBans.Result
import io.github.gamesbyian.chunks.engine.SourceAddresses
import io.github.gamesbyian.chunks.engine.LocalWebSeedEditOutcome
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientSource
import io.github.gamesbyian.chunks.rpc.ClientSourceKind
import io.github.gamesbyian.chunks.rpc.ClientSourceText
import io.github.gamesbyian.chunks.rpc.ClientSources
import io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * O219/O220 on a remote client: add or remove one tracker or web seed of one public transfer, turn a tracker off
 * or on, or move a tracker tier one place earlier. The list is read again
 * just before the change and must be the one the person saw. A change counts only when another fresh read shows
 * exactly that change and nothing else. A lost reply is never retried.
 */
internal object RemoteSources {
    private const val MAX_ADDED_TO = 50

    /** Null when [address] may be sent, otherwise what is wrong with it. */
    fun problem(kind: ClientSourceKind, address: String): String? = when (kind) {
        ClientSourceKind.TRACKER -> if (SourceAddresses.trackerAdmitted(address) &&
            SourceAddresses.label(address).first.isNotEmpty()) null
            else "Enter one tracker address that starts with https://, http:// or udp://."
        ClientSourceKind.WEB_SEED -> when (SourceAddresses.webSeedRefusal(address)) {
            null -> null
            LocalWebSeedEditOutcome.CREDENTIALS -> "That address contains a user name or password, so it is not sent."
            else -> "Enter one web address that starts with https:// or http://."
        }
    }

    suspend fun change(client: TorrentClient, environment: String?, hash: String, kind: ClientSourceKind, shown: ClientSources,
                       add: String?, remove: ClientSource?, waitMs: Long = 500): Result {
        require((add == null) != (remove == null))
        if (add != null) problem(kind, add)?.let { return Result.Refused(it) }
        privacyRefusal(client, hash)?.let { return it }
        val fresh = read(client, hash, kind) ?: return UNREAD
        if (!fresh.same(shown)) return CHANGED
        val named = (add ?: requireNotNull(remove).address).let(ClientSourceText::canonical)
        val matches = fresh.entries.filter { ClientSourceText.canonical(it.address) == named }
        if (add != null) {
            if (!fresh.adds) return Result.Refused("This remote client does not take additions from Chunks.")
            if (matches.isNotEmpty()) return Result.Refused("That address is already listed. Nothing was changed.")
            if (fresh.entries.size >= MAX_ADDED_TO) return Result.Refused("This transfer already lists $MAX_ADDED_TO or more. Nothing was changed.")
        } else {
            if (!fresh.removes) return Result.Refused("This remote client does not remove addresses for Chunks.")
            if (matches.size != 1) return Result.Refused("That address is listed more than once, so it cannot be removed exactly.")
        }
        val action = if (kind == ClientSourceKind.TRACKER) TransferActionKind.TRACKERS else TransferActionKind.WEB_SEEDS
        fun addresses(list: ClientSources) = list.entries.map { ClientSourceText.canonical(it.address) }.sorted()
        val wanted = addresses(fresh).let { if (add != null) (it + named).sorted() else it - named }
        return send(client, environment, hash, kind, action, fresh, wanted, ::addresses, waitMs) {
            client.changeSource(hash, kind, fresh, add, matches.firstOrNull())
        }
    }

    /** Exchange one whole tier with the one before it. The trackers themselves stay exactly the same. */
    suspend fun promote(client: TorrentClient, environment: String?, hash: String, shown: ClientSources, tier: Int,
                        waitMs: Long = 500): Result {
        privacyRefusal(client, hash)?.let { return it }
        val fresh = read(client, hash, ClientSourceKind.TRACKER) ?: return UNREAD
        if (!fresh.same(shown)) return CHANGED
        if (!fresh.orders) return Result.Refused("This remote client does not reorder tracker tiers for Chunks.")
        val order = fresh.promoted(tier) ?: return Result.Refused("That tier is already first. Nothing was changed.")
        // A client may number its tiers anew, so only which trackers share a tier and the order of the tiers count.
        fun tiers(list: List<List<ClientSource>>) = list.map { t -> t.map { ClientSourceText.canonical(it.address) }.sorted() }
        fun ranked(list: ClientSources) = tiers(list.entries.groupBy { it.tier ?: -1 }.toSortedMap().values.toList())
        return send(client, environment, hash, ClientSourceKind.TRACKER, TransferActionKind.TRACKERS, fresh, tiers(order), ::ranked, waitMs) {
            client.orderTrackers(hash, order)
        }
    }

    /** Stop using one tracker without losing its address, or use it again. */
    suspend fun switch(client: TorrentClient, environment: String?, hash: String, shown: ClientSources, listed: ClientSource,
                       on: Boolean, waitMs: Long = 500): Result {
        privacyRefusal(client, hash)?.let { return it }
        val fresh = read(client, hash, ClientSourceKind.TRACKER) ?: return UNREAD
        if (!fresh.same(shown)) return CHANGED
        if (!fresh.switches) return Result.Refused("This remote client does not turn trackers off for Chunks.")
        val named = ClientSourceText.canonical(listed.address)
        val match = fresh.entries.filter { ClientSourceText.canonical(it.address) == named }.let { rows ->
            rows.singleOrNull() ?: return Result.Refused("That address is listed more than once, so it cannot be changed exactly.")
        }
        if (match.enabled != !on) return Result.Refused("That tracker is already ${if (on) "on" else "off"}. Nothing was changed.")
        fun states(list: ClientSources) = list.entries.map { ClientSourceText.canonical(it.address) to it.enabled }.sortedBy { it.first }
        val wanted = states(fresh).map { if (it.first == named) named to on else it }
        return send(client, environment, hash, ClientSourceKind.TRACKER, TransferActionKind.TRACKERS, fresh, wanted, ::states, waitMs) {
            client.switchSource(hash, match, on)
        }
    }

    private val UNREAD = Result.Refused("The list could not be read, so nothing was changed.")
    private val CHANGED = Result.Refused("The list changed since it was shown. Check it again; nothing was changed.")

    private suspend fun privacyRefusal(client: TorrentClient, hash: String): Result? =
        when (try { client.privateTorrent(hash) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }) {
            true -> Result.Refused("This torrent is private, so its sources stay as its tracker set them.")
            null -> Result.Refused("The remote client did not say whether this torrent is private, so nothing was changed.")
            false -> null
        }

    private suspend fun <T> send(client: TorrentClient, environment: String?, hash: String, kind: ClientSourceKind,
                                 action: TransferActionKind, before: ClientSources, wanted: T, view: (ClientSources) -> T,
                                 waitMs: Long, write: suspend () -> Unit): Result =
        TransferActionLog.remote(environment, hash, action, ::recorded) { beforeWrite ->
            beforeWrite()
            val lost = try {
                write(); false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: ClientRefusedException) {
                return@remote Result.Refused("The remote client refused the change.")
            } catch (_: ClientWriteUncertainException) {
                true
            } catch (_: Exception) {
                true
            }
            confirm(client, hash, kind, view(before), wanted, view, lost, waitMs)
        }

    private suspend fun <T> confirm(client: TorrentClient, hash: String, kind: ClientSourceKind, before: T, wanted: T,
                                    view: (ClientSources) -> T, lost: Boolean, waitMs: Long): Result {
        var last: T? = null
        repeat(8) { attempt ->
            if (attempt > 0) delay(waitMs)
            last = read(client, hash, kind)?.let(view) ?: last
            if (last == wanted) return Result.Verified
        }
        val seen = last
        return when {
            seen == null || lost && seen == before -> Result.Uncertain
            seen == before -> Result.NotConfirmed("The remote client answered, but its list has not changed.")
            else -> Result.NotConfirmed("The list changed, but not in exactly the way that was asked. Check it again.")
        }
    }

    private suspend fun read(client: TorrentClient, hash: String, kind: ClientSourceKind): ClientSources? = try {
        client.sources(hash, kind)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    private fun recorded(result: Result) = when (result) {
        Result.Verified -> TransferActionResult.VERIFIED
        is Result.NotConfirmed -> TransferActionResult.ACCEPTED
        Result.Uncertain -> TransferActionResult.UNCERTAIN
        is Result.Refused -> TransferActionResult.REFUSED
    }

    /** Scheme and host only: the rest can be a passkey. */
    fun name(source: ClientSource): String = SourceAddresses.label(source.address).let { (scheme, host) ->
        if (scheme.isEmpty()) "an address that cannot be read" else "$host (${scheme.uppercase(java.util.Locale.ROOT)})"
    }
}

/** Details on a remote client: the transfer's labels, trackers and web seeds on request, with the exact changes that client takes. */
@Composable
internal fun RemoteDetailsSources(hash: String, clientLabel: String, environment: String?, current: Boolean, client: TorrentClient) {
    InSection(DetailsSection.COLLECTIONS) { RemoteDetailsLabels(hash, clientLabel, environment, current, client) }
    InSection(DetailsSection.PEERS) { for (kind in ClientSourceKind.entries) if (kind in client.sourceKinds)
        RemoteSourceList(kind, hash, clientLabel, environment, current, client) }
}

@Composable
private fun RemoteSourceList(kind: ClientSourceKind, hash: String, clientLabel: String, environment: String?, current: Boolean,
                             client: TorrentClient) {
    val noun = if (kind == ClientSourceKind.TRACKER) "tracker" else "web seed"
    val tag = "${ChunksSemantics.PROTOCOL_SOURCES}.${kind.name.lowercase(java.util.Locale.ROOT)}"
    val scope = rememberCoroutineScope()
    var request by remember(hash, client) { mutableIntStateOf(0) }
    var busy by remember(hash, client) { mutableStateOf(false) }
    var list by remember(hash, client) { mutableStateOf<ClientSources?>(null) }
    var removing by remember(hash, client) { mutableStateOf<ClientSource?>(null) }
    var message by remember(hash, client) { mutableStateOf<String?>(null) }
    LaunchedEffect(hash, client, request) {
        if (request == 0) return@LaunchedEffect
        busy = true
        var failed = false
        list = withContext(Dispatchers.IO) {
            try { client.sources(hash, kind) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { failed = true; null }
        }
        if (list == null) message = if (failed) "The ${noun}s could not be read from $clientLabel." else "$clientLabel does not report ${noun}s."
        busy = false
    }
    fun change(add: String?, remove: ClientSource?, done: String) {
        val shown = list ?: return
        busy = true
        removing = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { RemoteSources.change(client, environment, hash, kind, shown, add, remove) }
            message = RemotePeerBans.describe(result, clientLabel, done)
            request++
        }
    }
    fun promote(tier: Int) {
        val shown = list ?: return
        busy = true
        removing = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { RemoteSources.promote(client, environment, hash, shown, tier) }
            message = RemotePeerBans.describe(result, clientLabel, "$clientLabel now lists that tier one place earlier.")
            request++
        }
    }
    fun switch(source: ClientSource, on: Boolean) {
        val shown = list ?: return
        busy = true
        removing = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { RemoteSources.switch(client, environment, hash, shown, source, on) }
            message = RemotePeerBans.describe(result, clientLabel, "$clientLabel now lists ${RemoteSources.name(source)} as ${if (on) "on" else "off"}.")
            request++
        }
    }
    val button = Modifier.heightIn(min = 48.dp)
    ReadWhenShown(hash, client, ready = current) { if (request == 0) request++ }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PartRead(if (kind == ClientSourceKind.TRACKER) "Trackers" else "Web seeds",
            if (list == null) "Show ${noun}s" else "Show ${noun}s again", current && !busy, tag) {
            message = null; removing = null; request++
        }
        val shown = list
        if (shown != null) {
            if (shown.entries.isEmpty()) Text("$clientLabel lists no ${noun}s for this transfer.", style = MaterialTheme.typography.bodyMedium)
            shown.entries.take(MAX_SOURCES_SHOWN).forEach { source ->
                val name = RemoteSources.name(source)
                Text(name + (source.tier?.let { " · tier $it" } ?: "") + (if (source.enabled == false) " · off" else ""), style = MaterialTheme.typography.bodySmall)
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    if (shown.removes && removing !== source) OutlinedButton(onClick = { removing = source; message = null },
                        enabled = current && !busy, modifier = place.testTag("$tag.remove")) { Text("Remove $name…") }
                    if (shown.switches && source.enabled != null) OutlinedButton(onClick = { switch(source, !source.enabled) },
                        enabled = current && !busy, modifier = place.testTag("$tag.switch")) {
                        Text("Turn $name ${if (source.enabled) "off" else "on"}")
                    }
                }
                if (removing === source) {
                    Text("Remove this $noun from the transfer on $clientLabel? Downloaded files stay. To use it again you need its " +
                        "full address.", style = MaterialTheme.typography.bodyMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { change(null, source, "$clientLabel no longer lists $name for this transfer.") },
                            enabled = current && !busy, modifier = button.testTag("$tag.confirm")) { Text("Remove $noun") }
                        OutlinedButton(onClick = { removing = null }, modifier = button) { Text("Keep it") }
                    }
                }
            }
            if (shown.entries.size > MAX_SOURCES_SHOWN) Text("and ${shown.entries.size - MAX_SOURCES_SHOWN} more, managed on $clientLabel",
                style = MaterialTheme.typography.bodySmall)
            if (!shown.removes) Text("Chunks cannot ${if (shown.adds) "remove" else "change"} ${noun}s on this $clientLabel.",
                style = MaterialTheme.typography.bodySmall)
            if (shown.switches) Text("$clientLabel does not contact a tracker that is off. The address stays listed. " +
                "One that is turned on can be contacted at once.", style = MaterialTheme.typography.bodySmall)
            if (shown.orders) SourceTierOrder(shown, clientLabel, tag, current && !busy, ::promote)
            if (shown.adds) SourceAdd(kind, noun, tag, clientLabel, current && !busy) { address ->
                change(address, null, "$clientLabel now lists ${RemoteSources.name(ClientSource(address))} for this transfer.")
            }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$tag.message")) }
    }
}

/** Each tier after the first can be moved one place earlier, after its new order was shown. */
@Composable
private fun SourceTierOrder(shown: ClientSources, clientLabel: String, tag: String, enabled: Boolean, promote: (Int) -> Unit) {
    val tiers = remember(shown) { shown.entries.mapNotNull { it.tier }.distinct().sorted() }
    if (tiers.size < 2 || shown.entries.size > MAX_SOURCES_SHOWN) return
    var open by remember(shown) { mutableStateOf(false) }
    var chosen by remember(shown) { mutableStateOf<Int?>(null) }
    val button = Modifier.heightIn(min = 48.dp)
    if (!open) {
        OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = button.testTag("$tag.order")) { Text("Change tier order…") }
        return
    }
    val tier = chosen
    if (tier == null) {
        Text("A client usually asks the trackers of the first tier first. Choose a tier to move one place earlier.",
            style = MaterialTheme.typography.bodyMedium)
        tiers.drop(1).forEach { row ->
            OutlinedButton(onClick = { chosen = row }, enabled = enabled, modifier = button) { Text("Move tier $row earlier") }
        }
        OutlinedButton(onClick = { open = false }, modifier = button) { Text("Keep this order") }
        return
    }
    val order = remember(shown, tier) { shown.promoted(tier) } ?: return
    Text("New order on $clientLabel:", style = MaterialTheme.typography.bodyMedium)
    order.forEachIndexed { index, sources ->
        Text("${index + 1}. " + sources.joinToString(" · ") { RemoteSources.name(it) }, style = MaterialTheme.typography.bodySmall)
    }
    Text("$clientLabel takes only the whole list, so a tracker that someone else changes there at the same moment could be lost. " +
        "It may contact its trackers again.", style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { promote(tier) }, enabled = enabled, modifier = button.testTag("$tag.order.confirm")) { Text("Use this order") }
        OutlinedButton(onClick = { chosen = null; open = false }, modifier = button) { Text("Keep this order") }
    }
}

/** Not saveable: a typed address may hold a passkey. */
@Composable
private fun SourceAdd(kind: ClientSourceKind, noun: String, tag: String, clientLabel: String, enabled: Boolean, add: (String) -> Unit) {
    var address by remember { mutableStateOf("") }
    val exact = address.trim()
    val problem = if (exact.isEmpty()) null else RemoteSources.problem(kind, exact)
    OutlinedTextField(value = address, onValueChange = { address = it }, singleLine = true, enabled = enabled, isError = problem != null,
        label = { Text("New $noun address") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().testTag("$tag.address"))
    if (problem != null) Text(problem, style = MaterialTheme.typography.bodySmall)
    if (exact.isNotEmpty() && problem == null) Text("$clientLabel may contact this server at once. " +
        (if (kind == ClientSourceKind.TRACKER) "It learns the client's address and which torrent this is." else "It is asked for the files.") +
        (if (exact.startsWith("http://")) " This address is not encrypted." else ""), style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { add(exact); address = "" }, enabled = enabled && exact.isNotEmpty() && problem == null,
        modifier = Modifier.heightIn(min = 48.dp).testTag("$tag.add")) { Text("Add $noun") }
}

private const val MAX_SOURCES_SHOWN = 50
