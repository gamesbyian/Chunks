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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import io.github.gamesbyian.chunks.rpc.ClientSource
import io.github.gamesbyian.chunks.rpc.ClientSourceKind
import io.github.gamesbyian.chunks.rpc.ClientSourceText
import io.github.gamesbyian.chunks.rpc.ClientSources
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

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
            else tr("remote_sources.enter_one_tracker_address_that_starts_with",
                "Enter one tracker address that starts with https://, http:// or udp://.")
        ClientSourceKind.WEB_SEED -> when (SourceAddresses.webSeedRefusal(address)) {
            null -> null
            LocalWebSeedEditOutcome.CREDENTIALS -> tr("remote_sources.that_address_contains_a_user_name_or",
                "That address contains a user name or password, so it is not sent.")
            else -> tr("remote_sources.enter_one_web_address_that_starts_with",
                "Enter one web address that starts with https:// or http://.")
        }
    }

    suspend fun change(client: TorrentClient, environment: String?, hash: String, kind: ClientSourceKind, shown: ClientSources,
                       add: String?, remove: ClientSource?, waitMs: Long = 500, ownerCurrent: (() -> Boolean)? = null): Result {
        require((add == null) != (remove == null))
        if (add != null) problem(kind, add)?.let { return Result.Refused(it) }
        privacyRefusal(client, hash)?.let { return it }
        val fresh = read(client, hash, kind) ?: return UNREAD
        if (!fresh.same(shown)) return CHANGED
        val named = (add ?: requireNotNull(remove).address).let(ClientSourceText::canonical)
        val matches = fresh.entries.filter { ClientSourceText.canonical(it.address) == named }
        if (add != null) {
            if (!fresh.adds) return Result.Refused(tr("remote_sources.this_remote_client_does_not_take_additions",
                "This remote client does not take additions from Chunks."))
            if (matches.isNotEmpty()) return Result.Refused(tr("remote_sources.that_address_is_already_listed_nothing_was",
                "That address is already listed. Nothing was changed."))
            if (fresh.entries.size >= MAX_ADDED_TO) return Result.Refused(tr("remote_sources.this_transfer_already_lists_or_more_nothing",
                "This transfer already lists {maxADDEDTO} or more. Nothing was changed.",
                MAX_ADDED_TO))
        } else {
            if (!fresh.removes) return Result.Refused(tr("remote_sources.this_remote_client_does_not_remove_addresses",
                "This remote client does not remove addresses for Chunks."))
            if (matches.size != 1) return Result.Refused(tr("remote_sources.that_address_is_listed_more_than_once",
                "That address is listed more than once, so it cannot be removed exactly."))
        }
        val action = if (kind == ClientSourceKind.TRACKER) TransferActionKind.TRACKERS else TransferActionKind.WEB_SEEDS
        fun addresses(list: ClientSources) = list.entries.map { ClientSourceText.canonical(it.address) }.sorted()
        val wanted = addresses(fresh).let { if (add != null) (it + named).sorted() else it - named }
        return send(client, environment, hash, kind, action, fresh, wanted, ::addresses, waitMs, ownerCurrent) {
            client.changeSource(hash, kind, fresh, add, matches.firstOrNull())
        }
    }

    /** Exchange one whole tier with the one before it. The trackers themselves stay exactly the same. */
    suspend fun promote(client: TorrentClient, environment: String?, hash: String, shown: ClientSources, tier: Int,
                        waitMs: Long = 500, ownerCurrent: (() -> Boolean)? = null): Result {
        privacyRefusal(client, hash)?.let { return it }
        val fresh = read(client, hash, ClientSourceKind.TRACKER) ?: return UNREAD
        if (!fresh.same(shown)) return CHANGED
        if (!fresh.orders) return Result.Refused(tr("remote_sources.this_remote_client_does_not_reorder_tracker",
            "This remote client does not reorder tracker tiers for Chunks."))
        val order = fresh.promoted(tier) ?: return Result.Refused(tr("remote_sources.that_tier_is_already_first_nothing_was",
            "That tier is already first. Nothing was changed."))
        // A client may number its tiers anew, so only which trackers share a tier and the order of the tiers count.
        fun tiers(list: List<List<ClientSource>>) = list.map { t -> t.map { ClientSourceText.canonical(it.address) }.sorted() }
        fun ranked(list: ClientSources) = tiers(list.entries.groupBy { it.tier ?: -1 }.toSortedMap().values.toList())
        return send(client, environment, hash, ClientSourceKind.TRACKER, TransferActionKind.TRACKERS, fresh, tiers(order), ::ranked, waitMs, ownerCurrent) {
            client.orderTrackers(hash, order)
        }
    }

    /** Stop using one tracker without losing its address, or use it again. */
    suspend fun switch(client: TorrentClient, environment: String?, hash: String, shown: ClientSources, listed: ClientSource,
                       on: Boolean, waitMs: Long = 500, ownerCurrent: (() -> Boolean)? = null): Result {
        privacyRefusal(client, hash)?.let { return it }
        val fresh = read(client, hash, ClientSourceKind.TRACKER) ?: return UNREAD
        if (!fresh.same(shown)) return CHANGED
        if (!fresh.switches) return Result.Refused(tr("remote_sources.this_remote_client_does_not_turn_trackers",
            "This remote client does not turn trackers off for Chunks."))
        val named = ClientSourceText.canonical(listed.address)
        val match = fresh.entries.filter { ClientSourceText.canonical(it.address) == named }.let { rows ->
            rows.singleOrNull() ?: return Result.Refused(tr("remote_sources.that_address_is_listed_more_than_once_2",
                "That address is listed more than once, so it cannot be changed exactly."))
        }
        if (match.enabled != !on) return Result.Refused(tr("remote_sources.that_tracker_is_already_on_nothing_was",
            "That tracker is already {on, select, yes {on} other {off}}. Nothing was changed.",
            on))
        fun states(list: ClientSources) = list.entries.map { ClientSourceText.canonical(it.address) to it.enabled }.sortedBy { it.first }
        val wanted = states(fresh).map { if (it.first == named) named to on else it }
        return send(client, environment, hash, ClientSourceKind.TRACKER, TransferActionKind.TRACKERS, fresh, wanted, ::states, waitMs, ownerCurrent) {
            client.switchSource(hash, match, on)
        }
    }

    private val UNREAD by localized { Result.Refused(tr("remote_sources.the_list_could_not_be_read_so",
        "The list could not be read, so nothing was changed.")) }
    private val CHANGED by localized { Result.Refused(tr("remote_sources.the_list_changed_since_it_was_shown",
        "The list changed since it was shown. Check it again; nothing was changed.")) }

    private suspend fun privacyRefusal(client: TorrentClient, hash: String): Result? =
        when (try { client.privateTorrent(hash) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }) {
            true -> Result.Refused(tr("remote_sources.this_torrent_is_private_so_its_sources",
                "This torrent is private, so its sources stay as its tracker set them."))
            null -> Result.Refused(tr("remote_sources.the_remote_client_did_not_say_whether",
                "The remote client did not say whether this torrent is private, so nothing was changed."))
            false -> null
        }

    private suspend fun <T : Any> send(
        client: TorrentClient, environment: String?, hash: String, kind: ClientSourceKind,
        action: TransferActionKind, before: ClientSources, wanted: T, view: (ClientSources) -> T,
        waitMs: Long, ownerCurrent: (() -> Boolean)?, write: suspend () -> Unit
    ): Result = ReviewedRemoteMetadataEdit.send(
        environment, hash, action, ownerCurrent, view(before), wanted, waitMs,
        read = { read(client, hash, kind)?.let(view) }, write = write
    )

    private suspend fun read(client: TorrentClient, hash: String, kind: ClientSourceKind): ClientSources? = try {
        client.sources(hash, kind)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    /** Scheme and host only: the rest can be a passkey. */
    fun name(source: ClientSource): String = SourceAddresses.label(source.address).let { (scheme, host) ->
        if (scheme.isEmpty()) tr("remote_sources.an_address_that_cannot_be_read", "an address that cannot be read") else "$host (${scheme.uppercase(java.util.Locale.ROOT)})"
    }
}

/** Details on a remote client: the transfer's labels, trackers and web seeds on request, with the exact changes that client takes. */
@Composable
internal fun RemoteDetailsSources(
    hash: String, clientLabel: String, environment: String?, current: Boolean, client: TorrentClient,
    ownerCurrent: () -> Boolean
) {
    key(hash, environment, client, current) {
        InSection(DetailsSection.COLLECTIONS) { RemoteDetailsLabels(hash, clientLabel, environment, current, client, ownerCurrent) }
        InSection(DetailsSection.PEERS) { for (kind in ClientSourceKind.entries) if (kind in client.sourceKinds)
            RemoteSourceList(kind, hash, clientLabel, environment, current, client, ownerCurrent) }
    }
}

@Composable
private fun RemoteSourceList(kind: ClientSourceKind, hash: String, clientLabel: String, environment: String?, current: Boolean,
                             client: TorrentClient, ownerCurrent: () -> Boolean) {
    val noun = if (kind == ClientSourceKind.TRACKER) tr("remote_sources.tracker", "tracker") else tr("remote_sources.web_seed", "web seed")
    val tag = "${ChunksSemantics.PROTOCOL_SOURCES}.${kind.name.lowercase(java.util.Locale.ROOT)}"
    val scope = rememberCoroutineScope()
    val owner by rememberUpdatedState(ownerCurrent)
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
        if (list == null) message = if (failed) tr("remote_sources.the_s_could_not_be_read_from",
            "The {noun}s could not be read from {clientLabel}.",
            noun, clientLabel) else tr("remote_sources.does_not_report_s",
            "{clientLabel} does not report {noun}s.",
            clientLabel, noun)
        busy = false
    }
    fun change(add: String?, remove: ClientSource?, done: String) {
        val shown = list ?: return
        busy = true
        removing = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { RemoteSources.change(client, environment, hash, kind, shown, add, remove, ownerCurrent = { owner() }) }
            message = RemotePeerBans.describe(result, clientLabel, done)
            request++
        }
    }
    fun promote(tier: Int) {
        val shown = list ?: return
        busy = true
        removing = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { RemoteSources.promote(client, environment, hash, shown, tier, ownerCurrent = { owner() }) }
            message = RemotePeerBans.describe(result, clientLabel, tr("remote_sources.now_lists_that_tier_one_place_earlier",
                "{clientLabel} now lists that tier one place earlier.",
                clientLabel))
            request++
        }
    }
    fun switch(source: ClientSource, on: Boolean) {
        val shown = list ?: return
        busy = true
        removing = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { RemoteSources.switch(client, environment, hash, shown, source, on, ownerCurrent = { owner() }) }
            message = RemotePeerBans.describe(result, clientLabel, tr("remote_sources.now_lists_as_on",
                "{clientLabel} now lists {source} as {on, select, yes {on} other {off}}.",
                clientLabel, RemoteSources.name(source), on))
            request++
        }
    }
    val button = Modifier.heightIn(min = 48.dp)
    ReadWhenShown(hash, client, ready = current) { if (request == 0) request++ }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PartRead(if (kind == ClientSourceKind.TRACKER) tr("common.trackers", "Trackers") else tr("common.web_seeds", "Web seeds"),
            if (list == null) tr("remote_sources.show_s", "Show {noun}s", noun) else tr("remote_sources.show_s_again", "Show {noun}s again", noun), current && !busy, tag) {
            message = null; removing = null; request++
        }
        val shown = list
        if (shown != null) {
            if (shown.entries.isEmpty()) Text(tr("remote_sources.lists_no_s_for_this_transfer",
                "{clientLabel} lists no {noun}s for this transfer.",
                clientLabel, noun), style = MaterialTheme.typography.bodyMedium)
            shown.entries.take(MAX_SOURCES_SHOWN).forEach { source ->
                val name = RemoteSources.name(source)
                Text(name + (source.tier?.let { " · tier $it" } ?: "") + (if (source.enabled == false) " · off" else ""), style = MaterialTheme.typography.bodySmall)
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    if (shown.removes && removing !== source) OutlinedButton(onClick = { removing = source; message = null },
                        enabled = current && !busy, modifier = place.testTag("$tag.remove")) { Text(tr("common.remove_2",
                            "Remove {name}…",
                            name)) }
                    if (shown.switches && source.enabled != null) OutlinedButton(onClick = { switch(source, !source.enabled) },
                        enabled = current && !busy, modifier = place.testTag("$tag.switch")) {
                        Text(tr("remote_sources.turn_off", "Turn {name} {enabled, select, yes {off} other {on}}", name, source.enabled))
                    }
                }
                if (removing === source) {
                    Text(tr("remote_sources.remove_this_from_the_transfer_on_downloaded",
                        "Remove this {noun} from the transfer on {clientLabel}? Downloaded files stay. To use it again you need its " +
                        "full address.",
                        noun, clientLabel), style = MaterialTheme.typography.bodyMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { change(null, source, tr("remote_sources.no_longer_lists_for_this_transfer",
                            "{clientLabel} no longer lists {name} for this transfer.",
                            clientLabel, name)) },
                            enabled = current && !busy, modifier = button.testTag("$tag.confirm")) { Text(tr("remote_sources.remove",
                                "Remove {noun}",
                                noun)) }
                        OutlinedButton(onClick = { removing = null }, modifier = button) { Text(tr("common.keep_it", "Keep it")) }
                    }
                }
            }
            if (shown.entries.size > MAX_SOURCES_SHOWN) Text(tr("remote_sources.and_more_managed_on",
                "and {entriesCount} more, managed on {clientLabel}",
                shown.entries.size - MAX_SOURCES_SHOWN, clientLabel),
                style = MaterialTheme.typography.bodySmall)
            if (!shown.removes) Text(tr("remote_sources.chunks_cannot_remove_s_on_this",
                "Chunks cannot {adds, select, yes {remove} other {change}} {noun}s on this {clientLabel}.",
                shown.adds, noun, clientLabel),
                style = MaterialTheme.typography.bodySmall)
            if (shown.switches) Text(tr("remote_sources.does_not_contact_a_tracker_that_is",
                "{clientLabel} does not contact a tracker that is off. The address stays listed. One that is turned on can be " +
                "contacted at once.",
                clientLabel), style = MaterialTheme.typography.bodySmall)
            if (shown.orders) SourceTierOrder(shown, clientLabel, tag, current && !busy, ::promote)
            if (shown.adds) SourceAdd(kind, noun, tag, clientLabel, current && !busy) { address ->
                change(address, null, tr("remote_sources.now_lists_for_this_transfer",
                    "{clientLabel} now lists {clientSource} for this transfer.",
                    clientLabel, RemoteSources.name(ClientSource(address))))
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
        OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = button.testTag("$tag.order")) { Text(tr("remote_sources.change_tier_order",
            "Change tier order…")) }
        return
    }
    val tier = chosen
    if (tier == null) {
        Text(tr("remote_sources.a_client_usually_asks_the_trackers_of",
            "A client usually asks the trackers of the first tier first. Choose a tier to move one place earlier."),
            style = MaterialTheme.typography.bodyMedium)
        tiers.drop(1).forEach { row ->
            OutlinedButton(onClick = { chosen = row }, enabled = enabled, modifier = button) { Text(tr("remote_sources.move_tier_earlier",
                "Move tier {row} earlier",
                row)) }
        }
        OutlinedButton(onClick = { open = false }, modifier = button) { Text(tr("remote_sources.keep_this_order", "Keep this order")) }
        return
    }
    val order = remember(shown, tier) { shown.promoted(tier) } ?: return
    Text(tr("remote_sources.new_order_on", "New order on {clientLabel}:", clientLabel), style = MaterialTheme.typography.bodyMedium)
    order.forEachIndexed { index, sources ->
        Text("${index + 1}. " + sources.joinToString(" · ") { RemoteSources.name(it) }, style = MaterialTheme.typography.bodySmall)
    }
    Text(tr("remote_sources.takes_only_the_whole_list_so_a",
        "{clientLabel} takes only the whole list, so a tracker that someone else changes there at the same moment could be lost. It " +
        "may contact its trackers again.",
        clientLabel), style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { promote(tier) }, enabled = enabled, modifier = button.testTag("$tag.order.confirm")) { Text(tr("common.use_this_order",
            "Use this order")) }
        OutlinedButton(onClick = { chosen = null; open = false }, modifier = button) { Text(tr("remote_sources.keep_this_order",
            "Keep this order")) }
    }
}

/** Not saveable: a typed address may hold a passkey. */
@Composable
private fun SourceAdd(kind: ClientSourceKind, noun: String, tag: String, clientLabel: String, enabled: Boolean, add: (String) -> Unit) {
    var address by remember { mutableStateOf("") }
    val exact = address.trim()
    val problem = if (exact.isEmpty()) null else RemoteSources.problem(kind, exact)
    OutlinedTextField(value = address, onValueChange = { address = it }, singleLine = true, enabled = enabled, isError = problem != null,
        label = { Text(tr("remote_sources.new_address", "New {noun} address", noun)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().testTag("$tag.address"))
    if (problem != null) Text(problem, style = MaterialTheme.typography.bodySmall)
    if (exact.isNotEmpty() && problem == null) Text(tr("remote_sources.may_contact_this_server_at_once_it",
        "{clientLabel} may contact this server at once. {kind, select, yes {It learns the client's address and which torrent this " +
        "is.} other {It is asked for the files.}}{startsWith, select, yes { This address is not encrypted.} other {}}",
        clientLabel, kind == ClientSourceKind.TRACKER, exact.startsWith("http://")), style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { add(exact); address = "" }, enabled = enabled && exact.isNotEmpty() && problem == null,
        modifier = Modifier.heightIn(min = 48.dp).testTag("$tag.add")) { Text(tr("common.add_2", "Add {noun}", noun)) }
}

private const val MAX_SOURCES_SHOWN = 50
