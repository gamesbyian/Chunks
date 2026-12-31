package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalPeerAddress
import io.github.gamesbyian.chunks.model.RemoteConnectedPeer
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientSettingRecord
import io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F04.11 on a remote client: add, drop, ban or unban one exact peer address. A peer counts as added or dropped only
 * when a fresh read of this transfer's connected peers shows it. A ban is verified only by a fresh read of the
 * client's own banned list; an unban is verified only when that read lacks the address and still holds every
 * other ban Chunks read just before the change. A lost reply is never retried.
 */
internal object RemotePeerBans {
    sealed interface Result {
        data object Verified : Result
        /** The client answered, but its fresh banned list does not show the change. */
        data class NotConfirmed(val reason: String) : Result
        /** The change may or may not have been made. */
        data object Uncertain : Result
        data class Refused(val reason: String) : Result
    }

    suspend fun ban(client: TorrentClient, address: String): Result =
        recorded(client, ClientSettingRecord.WHOLE_CLIENT, TransferActionKind.PEER_BAN) { sent -> banNow(client, address, sent) }

    private suspend fun banNow(client: TorrentClient, address: String, sent: () -> Unit): Result {
        val exact = LocalPeerAddress.canonical(address) ?: return Result.Refused(tr("remote_peer_bans.only_one_exact_ip_address_can_be",
            "Only one exact IP address can be banned."))
        if (!client.supportsPeerBans) return Result.Refused(tr("remote_peer_bans.this_remote_client_cannot_ban_peers_from",
            "This remote client cannot ban peers from Chunks."))
        val lost = write(sent) { client.banPeerAddress(exact) } ?: return Result.Refused(tr("remote_peer_bans.the_remote_client_refused_the_ban",
            "The remote client refused the ban."))
        val after = read(client) ?: return Result.Uncertain
        return when {
            exact in after -> Result.Verified
            lost -> Result.Uncertain
            else -> Result.NotConfirmed(tr("remote_peer_bans.the_remote_client_answered_but_its_banned",
                "The remote client answered, but its banned list does not include {exact}.",
                exact))
        }
    }

    /** [beforeWrite] runs once, right before the request; it may stop the change by throwing. */
    suspend fun unban(client: TorrentClient, address: String, beforeWrite: () -> Unit = {}): Result =
        recorded(client, ClientSettingRecord.WHOLE_CLIENT, TransferActionKind.PEER_BAN) { sent -> unbanNow(client, address, beforeWrite, sent) }

    private suspend fun unbanNow(client: TorrentClient, address: String, beforeWrite: () -> Unit, sent: () -> Unit): Result {
        val exact = LocalPeerAddress.canonical(address) ?: return Result.Refused(tr("remote_peer_bans.only_one_exact_ip_address_can_be_2",
            "Only one exact IP address can be unbanned."))
        if (!client.supportsPeerBans) return Result.Refused(tr("remote_peer_bans.this_remote_client_cannot_change_bans_from",
            "This remote client cannot change bans from Chunks."))
        val before = read(client) ?: return Result.Refused(tr("remote_peer_bans.the_banned_list_could_not_be_read",
            "The banned list could not be read, so nothing was changed."))
        if (exact !in before) return Result.Verified
        val lost = run { beforeWrite(); write(sent) { client.unbanPeerAddress(exact) } } ?: return Result.Refused(tr("common.the_remote_client_refused_the_change",
            "The remote client refused the change."))
        val after = read(client) ?: return Result.Uncertain
        val othersLost = (before - exact) - after
        return when {
            exact in after && lost -> Result.Uncertain
            exact in after -> Result.NotConfirmed(tr("remote_peer_bans.the_remote_client_answered_but_is_still",
                "The remote client answered, but {exact} is still banned.",
                exact))
            othersLost.isNotEmpty() -> Result.NotConfirmed(tr("remote_peer_bans.is_no_longer_banned_but_other_ban",
                "{exact} is no longer banned, but {othersLostCount} other {othersLostCount, plural, one {ban} other {bans}} also " +
                "disappeared from the list. Check the remote client.",
                exact, othersLost.size))
            else -> Result.Verified
        }
    }

    /** Private torrents are refused: their peers may come only from the torrent's own tracker. */
    suspend fun add(client: TorrentClient, hash: String, address: String, port: Int, waitMs: Long = 1_500): Result =
        recorded(client, hash, TransferActionKind.PEERS) { sent -> addNow(client, hash, address, port, waitMs, sent) }

    private suspend fun addNow(client: TorrentClient, hash: String, address: String, port: Int, waitMs: Long, sent: () -> Unit): Result {
        val exact = LocalPeerAddress.canonical(address) ?: return Result.Refused(tr("remote_peer_bans.enter_one_exact_ip_address_and_port",
            "Enter one exact IP address and port."))
        if (port !in 1..65535) return Result.Refused(tr("remote_peer_bans.enter_one_exact_ip_address_and_port",
            "Enter one exact IP address and port."))
        if (!client.supportsPeerAdd) return Result.Refused(tr("remote_peer_bans.this_remote_client_does_not_take_peers",
            "This remote client does not take peers from Chunks."))
        when (try { client.privateTorrent(hash) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }) {
            true -> return Result.Refused(tr("common.this_torrent_is_private_so_its_peers",
                "This torrent is private, so its peers may come only from its own tracker."))
            null -> return Result.Refused(tr("remote_peer_bans.the_remote_client_did_not_say_whether",
                "The remote client did not say whether this torrent is private, so nothing was sent."))
            false -> Unit
        }
        if (connected(client, hash, exact, port) == true) return Result.Verified
        val lost = write(sent) { client.addPeer(hash, exact, port) } ?: return Result.Refused(tr("remote_peer_bans.the_remote_client_refused_the_peer",
            "The remote client refused the peer."))
        repeat(8) {
            delay(waitMs)
            if (connected(client, hash, exact, port) == true) return Result.Verified
        }
        return if (lost) Result.Uncertain else Result.NotConfirmed(tr("remote_peer_bans.the_remote_client_took_the_address_but",
            "The remote client took the address, but {exact} has not connected yet. The peer may be offline, unreachable or not have " +
            "this torrent.",
            exact))
    }

    suspend fun drop(client: TorrentClient, hash: String, address: String, port: Int, waitMs: Long = 500): Result =
        recorded(client, hash, TransferActionKind.PEERS) { sent -> dropNow(client, hash, address, port, waitMs, sent) }

    private suspend fun dropNow(client: TorrentClient, hash: String, address: String, port: Int, waitMs: Long, sent: () -> Unit): Result {
        if (!client.supportsPeerDrop) return Result.Refused(tr("remote_peer_bans.this_remote_client_cannot_disconnect_one_peer",
            "This remote client cannot disconnect one peer."))
        val lost = write(sent) { client.dropPeer(hash, address, port) }
            ?: return Result.Refused(tr("remote_peer_bans.the_remote_client_did_not_disconnect_that",
                "The remote client did not disconnect that peer. It may have left already."))
        repeat(6) {
            if (connected(client, hash, address, port) == false) return Result.Verified
            delay(waitMs)
        }
        return if (lost) Result.Uncertain else Result.NotConfirmed(tr("remote_peer_bans.the_remote_client_answered_but_is_still_2",
            "The remote client answered, but {address} is still connected.",
            address))
    }

    /** Null when the list could not be read. */
    private suspend fun connected(client: TorrentClient, hash: String, address: String, port: Int): Boolean? = try {
        client.connectedPeers(hash)?.any { it.address == address && it.port == port }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    /** O077: the change in the command history, without its address. */
    private suspend fun recorded(client: TorrentClient, identity: String, kind: TransferActionKind,
                                 change: suspend (sent: () -> Unit) -> Result): Result =
        TransferActionLog.remote(client.actionEnvironment, identity, kind, { result: Result -> when (result) {
            Result.Verified -> TransferActionResult.VERIFIED
            is Result.NotConfirmed -> TransferActionResult.ACCEPTED
            Result.Uncertain -> TransferActionResult.UNCERTAIN
            is Result.Refused -> TransferActionResult.REFUSED
        } }, change)

    /** True when the reply was lost after sending, false when answered, null when refused before any change. */
    private suspend fun write(sent: () -> Unit, block: suspend () -> Unit): Boolean? = try {
        sent()
        block(); false
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: ClientWriteUncertainException) {
        true
    } catch (_: ClientRefusedException) {
        null
    } catch (_: Exception) {
        true
    }

    internal suspend fun read(client: TorrentClient): Set<String>? = try {
        client.bannedPeerAddresses()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    fun describe(result: Result, address: String, clientLabel: String, banning: Boolean): String =
        describe(result, clientLabel, if (banning) tr("remote_peer_bans.now_bans",
            "{clientLabel} now bans {address}.",
            clientLabel, address) else tr("remote_peer_bans.no_longer_bans",
            "{clientLabel} no longer bans {address}.",
            clientLabel, address))

    fun describe(result: Result, clientLabel: String, verified: String): String = when (result) {
        Result.Verified -> verified
        is Result.NotConfirmed -> result.reason
        Result.Uncertain -> tr("remote_peer_bans.the_reply_from_was_lost_so_it",
            "The reply from {clientLabel} was lost, so it is not known whether the change was made. Check again before trying " +
            "anything else.",
            clientLabel)
        is Result.Refused -> result.reason
    }
}

/** Details on a remote client: its connected peers on request, with the exact peer changes that client supports. */
@Composable
internal fun RemoteDetailsPeers(hash: String, clientLabel: String, current: Boolean, client: TorrentClient,
                                timed: (Context) -> TimedSwitchTarget? = { null }) {
    val context = LocalContext.current.applicationContext
    var ends by remember(hash, client) { mutableStateOf<TimedBanState?>(null) }
    val scope = rememberCoroutineScope()
    var request by remember(hash, client) { mutableIntStateOf(0) }
    var reading by remember(hash, client) { mutableStateOf(false) }
    var peers by remember(hash, client) { mutableStateOf<List<RemoteConnectedPeer>?>(null) }
    var bans by remember(hash, client) { mutableStateOf<Set<String>?>(null) }
    var confirm by remember(hash, client) { mutableStateOf<String?>(null) }
    var busy by remember(hash, client) { mutableStateOf(false) }
    var message by remember(hash, client) { mutableStateOf<String?>(null) }
    LaunchedEffect(hash, client, request) {
        if (request == 0) return@LaunchedEffect
        reading = true
        val read = withContext(Dispatchers.IO) {
            val p = try { client.connectedPeers(hash) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
            val b = if (!client.supportsPeerBans) null else try { client.bannedPeerAddresses() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
            ends = if (b == null) null else TimedBanState.read(context, timed)
            p to b
        }
        peers = read.first; bans = read.second
        if (read.first == null) message = tr("remote_peer_bans.connected_peers_could_not_be_read_from",
            "Connected peers could not be read from {clientLabel}.",
            clientLabel)
        else if (read.second == null && client.supportsPeerBans) message = tr("remote_peer_bans.the_banned_list_could_not_be_read_2",
            "The banned list could not be read from {clientLabel}, so banning is not offered.",
            clientLabel)
        reading = false
    }
    fun run(change: suspend () -> String) {
        busy = true
        scope.launch {
            message = change()
            confirm = null
            busy = false
            request++
        }
    }
    fun change(address: String, banning: Boolean) = run {
        val result = if (banning) RemotePeerBans.ban(client, address) else RemotePeerBans.unban(client, address)
        // A new ban without an end, or a confirmed unban, replaces an earlier end. After a failed unban the end still applies.
        if (banning || result == RemotePeerBans.Result.Verified) ends?.target?.let { keepBanned(context, it, address) }
        RemotePeerBans.describe(result, address, clientLabel, banning)
    }
    ReadWhenShown(hash, client, ready = current) { if (request == 0) request++ }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PartRead(tr("common.connected_peers", "Connected peers"), if (peers == null) tr("common.show_connected_peers", "Show connected peers") else tr("common.show_connected_peers_again",
            "Show connected peers again"), current && !reading && !busy, ChunksSemantics.PROTOCOL_PEER_BANS) { message = null; request++ }
        if (reading) Text(tr("remote_peer_bans.reading_this_transfers_peers_on",
            "Reading this transfer's peers on {clientLabel}…",
            clientLabel), style = MaterialTheme.typography.bodyMedium)
        val shown = peers
        val banned = bans
        if (!reading && shown != null) {
            Text(if (shown.isEmpty()) tr("remote_peer_bans.no_peers_are_connected_to_this_transfer",
                "No peers are connected to this transfer on {clientLabel} now.",
                clientLabel) else
                tr("remote_peer_bans.connected_on_now_client_names_are_what",
                    "{shownCount} connected on {clientLabel} now. Client names are what each peer reports about itself.",
                    shown.size, clientLabel),
                style = MaterialTheme.typography.bodyMedium)
            shown.take(MAX_REMOTE_SHOWN).forEach { peer ->
                val address = peer.address
                Text("${address ?: tr("remote_peer_bans.address_not_readable", "address not readable")} · ${peer.client.ifBlank { tr("common.unnamed_client", "unnamed client") }} · " +
                    when (peer.incoming) { true -> tr("remote_peer_bans.it_connected_to", "it connected to {clientLabel}", clientLabel); false -> tr("remote_peer_bans.connected_to_it",
                        "{clientLabel} connected to it",
                        clientLabel)
                        null -> tr("remote_peer_bans.direction_not_reported", "direction not reported") } +
                    " · ↓ ${remoteRate(peer.downBytesPerSecond)} ↑ ${remoteRate(peer.upBytesPerSecond)}",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.row"))
                if (address != null && banned != null && address !in banned)
                    OutlinedButton(onClick = { confirm = address; message = null }, enabled = current && !busy,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.ban")) {
                        Text(tr("remote_peer_bans.ban", "Ban {address}…", address))
                    }
                val port = peer.port
                if (address != null && port != null && client.supportsPeerDrop) RemotePeerDrop(address, port, clientLabel, current && !busy) {
                    run { RemotePeerBans.describe(RemotePeerBans.drop(client, hash, address, port), clientLabel,
                        tr("remote_peer_bans.disconnected_from_this_transfer",
                            "{clientLabel} disconnected {address} from this transfer.",
                            clientLabel, address)) }
                }
                if (address != null && confirm == address) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tr("remote_peer_bans.ban_on_will_disconnect_it_and_refuse",
                        "Ban {address} on {clientLabel}? {clientLabel} will disconnect it and refuse this exact address for every " +
                        "transfer it runs, until it is unbanned. Other addresses, including others on the same network, are not " +
                        "affected.",
                        address, clientLabel), style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { heading() })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { change(address, banning = true) }, enabled = current && !busy,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.confirm")) {
                            Text(if (ends?.target == null) tr("remote_peer_bans.ban_on", "Ban on {clientLabel}", clientLabel) else tr("remote_peer_bans.until_i_unban_it",
                                "Until I unban it"))
                        }
                        ends?.target?.let { target -> TimedBanChoices(current && !busy) { span ->
                            run { withContext(Dispatchers.IO) { TimedPeerBans.ban(context, client, target, address, span, clientLabel) } }
                        } }
                        OutlinedButton(onClick = { confirm = null }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(tr("common.cancel", "Cancel"))
                        }
                    }
                }
            }
            if (shown.size > MAX_REMOTE_SHOWN) Text(tr("remote_peer_bans.and_more", "and {shownCount} more", shown.size - MAX_REMOTE_SHOWN), style = MaterialTheme.typography.bodySmall)
        }
        if (!reading && banned != null && banned.isNotEmpty()) {
            Text(tr("remote_peer_bans.banned_on", "Banned on {clientLabel} ({bannedCount})", clientLabel, banned.size), style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() })
            banned.sorted().take(MAX_REMOTE_SHOWN).forEach { address ->
                Text(address, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { change(address, banning = false) }, enabled = current && !busy,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.unban")) {
                    Text(tr("remote_peer_bans.unban", "Unban {address}", address))
                }
                ends?.let { TimedBanEnd(it, address, current && !busy) { target ->
                    run { if (keepBanned(context, target, address)) tr("remote_peer_bans.stays_banned_on_until_you_unban_it",
                        "{address} stays banned on {clientLabel} until you unban it.",
                        address, clientLabel)
                        else tr("remote_peer_bans.the_end_of_this_ban_could_not", "The end of this ban could not be removed.") }
                } }
            }
            if (banned.size > MAX_REMOTE_SHOWN) Text(tr("remote_peer_bans.and_more_managed_on",
                "and {bannedCount} more, managed on {clientLabel}",
                banned.size - MAX_REMOTE_SHOWN, clientLabel),
                style = MaterialTheme.typography.bodySmall)
        }
        if (!reading) ends?.let { state -> TimedBanNotes(state) { run {
            withContext(Dispatchers.IO) { TimedPeerBans.Store(context).reset(); TemporarySpeedMode.sync(context) }
            tr("remote_peer_bans.the_saved_ends_were_cleared_no_ban", "The saved ends were cleared. No ban was changed.")
        } } }
        if (!reading && shown != null && client.supportsPeerAdd) ExactPeerAdd(clientLabel, ChunksSemantics.PROTOCOL_PEER_BANS, current && !busy) { address, port ->
            run { RemotePeerBans.describe(RemotePeerBans.add(client, hash, address, port), clientLabel,
                tr("remote_peer_bans.is_connected_to_for_this_transfer",
                    "{clientLabel} is connected to {address} for this transfer.",
                    clientLabel, address)) }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.message")) }
    }
}

/** What Chunks remembers about timed bans on this client. [target] is null when the client is not saved. */
private class TimedBanState(val target: TimedSwitchTarget?, val readable: Boolean, val ends: Map<String, TimedPeerBans.Ban>,
                            val results: List<TimedPeerBans.Result>) {
    companion object {
        fun read(context: Context, timed: (Context) -> TimedSwitchTarget?): TimedBanState? {
            val target = try { timed(context) } catch (_: Exception) { null } ?: return null
            val store = TimedPeerBans.Store(context)
            val all = store.bansOrNull()
            return TimedBanState(target.takeIf { all != null }, all != null,
                all.orEmpty().filter { it.profileId == target.profileId && it.binding == target.binding }.associateBy { it.address },
                store.results().filter { it.profileId == target.profileId }.takeLast(5))
        }
    }
}

private suspend fun keepBanned(context: Context, target: TimedSwitchTarget, address: String): Boolean = withContext(Dispatchers.IO) {
    TimedPeerBans.Store(context).forget(target.profileId, address).also { TemporarySpeedMode.sync(context) }
}

@Composable
private fun TimedBanChoices(enabled: Boolean, ban: (Long) -> Unit) {
    listOf("For 1 day" to LocalPeerBlocks.DAY, "For 7 days" to 7 * LocalPeerBlocks.DAY).forEach { (label, span) ->
        OutlinedButton(onClick = { ban(span) }, enabled = enabled,
            modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.timed")) { Text(label) }
    }
    Text(tr("remote_peer_bans.chunks_lifts_a_timed_ban_itself_while",
        "Chunks lifts a timed ban itself, while it is open or in a background check Android may delay."),
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun TimedBanEnd(state: TimedBanState, address: String, enabled: Boolean, keep: (TimedSwitchTarget) -> Unit) {
    val ban = state.ends[address] ?: return
    val target = state.target ?: return
    Text(if (ban.sent) tr("remote_peer_bans.ending_this_ban_waiting_to_confirm_it", "Ending this ban; waiting to confirm it.") else tr("remote_peer_bans.until",
        "Until {banTime}",
        banTime(ban.endsAtMillis)),
        style = MaterialTheme.typography.bodySmall)
    if (!ban.sent) OutlinedButton(onClick = { keep(target) }, enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.keep")) { Text(tr("remote_peer_bans.keep_banned",
            "Keep {address} banned",
            address)) }
}

@Composable
private fun TimedBanNotes(state: TimedBanState, reset: () -> Unit) {
    if (!state.readable) {
        Text(tr("remote_peer_bans.saved_ends_of_timed_bans_could_not",
            "Saved ends of timed bans could not be read, so none will be lifted. Clearing them changes no client."),
            style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = reset, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("remote_peer_bans.clear_timed_bans",
            "Clear timed bans")) }
    }
    state.results.forEach { Text("${it.address}, ${banTime(it.atMillis)}: ${it.text}", style = MaterialTheme.typography.bodySmall) }
}

private fun banTime(millis: Long): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(millis))

@Composable
private fun RemotePeerDrop(address: String, port: Int, clientLabel: String, enabled: Boolean, drop: () -> Unit) {
    var asking by remember(address, port) { mutableStateOf(false) }
    OutlinedButton(onClick = { asking = !asking }, enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.drop")) {
        Text(if (asking) tr("remote_peer_bans.keep", "Keep {address}", address) else tr("remote_peer_bans.disconnect", "Disconnect {address}…", address))
    }
    if (!asking) return
    Text(tr("remote_peer_bans.disconnect_and_keep_it_out_of_this",
        "Disconnect {address} and keep it out of this transfer? Other transfers are not affected. {clientLabel} keeps no list of " +
        "these, so this cannot be undone here. It ends when {clientLabel} restarts.",
        address, clientLabel), style = MaterialTheme.typography.bodyMedium)
    OutlinedButton(onClick = { asking = false; drop() }, enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.dropConfirm")) {
        Text(tr("remote_peer_bans.disconnect_from_this_transfer", "Disconnect from this transfer"))
    }
}

/** The one address field for Local and remote transfers. */
@Composable
internal fun ExactPeerAdd(clientLabel: String, tag: String, enabled: Boolean, add: (String, Int) -> Unit) {
    var text by remember { mutableStateOf("") }
    val exact = LocalPeerAddress.split(text)?.let { (address, port) -> port?.let { address to it } }
    OutlinedTextField(text, { text = it.take(64) }, label = { Text(tr("remote_peer_bans.add_a_peer_by_ip_address_and",
        "Add a peer by IP address and port")) }, singleLine = true,
        supportingText = { Text(tr("remote_peer_bans.for_example_203_0_113_9_51413",
            "For example 203.0.113.9:51413 or [2001:db8::9]:51413. {clientLabel} connects to it for this transfer only. Private " +
            "torrents are refused.",
            clientLabel)) },
        modifier = Modifier.fillMaxWidth().testTag("$tag.address"))
    OutlinedButton(onClick = { exact?.let { add(it.first, it.second) } }, enabled = enabled && exact != null,
        modifier = Modifier.heightIn(min = 48.dp).testTag("$tag.add")) { Text(tr("remote_peer_bans.add_this_peer", "Add this peer")) }
}

private const val MAX_REMOTE_SHOWN = 50

private fun remoteRate(bytesPerSecond: Long): String = when {
    bytesPerSecond < 1024 -> tr("remote_peer_bans.b_s", "{bytesPerSecond} B/s", bytesPerSecond)
    bytesPerSecond < 1024 * 1024 -> tr("remote_peer_bans.kib_s", "{bytesPerSecond} KiB/s", bytesPerSecond / 1024)
    else -> String.format(java.util.Locale.ROOT, "%.1f MiB/s", bytesPerSecond / 1048576.0)
}
