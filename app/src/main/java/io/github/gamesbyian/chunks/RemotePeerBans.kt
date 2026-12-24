package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
        val exact = LocalPeerAddress.canonical(address) ?: return Result.Refused("Only one exact IP address can be banned.")
        if (!client.supportsPeerBans) return Result.Refused("This remote client cannot ban peers from Chunks.")
        val lost = write(sent) { client.banPeerAddress(exact) } ?: return Result.Refused("The remote client refused the ban.")
        val after = read(client) ?: return Result.Uncertain
        return when {
            exact in after -> Result.Verified
            lost -> Result.Uncertain
            else -> Result.NotConfirmed("The remote client answered, but its banned list does not include $exact.")
        }
    }

    /** [beforeWrite] runs once, right before the request; it may stop the change by throwing. */
    suspend fun unban(client: TorrentClient, address: String, beforeWrite: () -> Unit = {}): Result =
        recorded(client, ClientSettingRecord.WHOLE_CLIENT, TransferActionKind.PEER_BAN) { sent -> unbanNow(client, address, beforeWrite, sent) }

    private suspend fun unbanNow(client: TorrentClient, address: String, beforeWrite: () -> Unit, sent: () -> Unit): Result {
        val exact = LocalPeerAddress.canonical(address) ?: return Result.Refused("Only one exact IP address can be unbanned.")
        if (!client.supportsPeerBans) return Result.Refused("This remote client cannot change bans from Chunks.")
        val before = read(client) ?: return Result.Refused("The banned list could not be read, so nothing was changed.")
        if (exact !in before) return Result.Verified
        val lost = run { beforeWrite(); write(sent) { client.unbanPeerAddress(exact) } } ?: return Result.Refused("The remote client refused the change.")
        val after = read(client) ?: return Result.Uncertain
        val othersLost = (before - exact) - after
        return when {
            exact in after && lost -> Result.Uncertain
            exact in after -> Result.NotConfirmed("The remote client answered, but $exact is still banned.")
            othersLost.isNotEmpty() -> Result.NotConfirmed("$exact is no longer banned, but ${othersLost.size} other " +
                (if (othersLost.size == 1) "ban" else "bans") + " also disappeared from the list. Check the remote client.")
            else -> Result.Verified
        }
    }

    /** Private torrents are refused: their peers may come only from the torrent's own tracker. */
    suspend fun add(client: TorrentClient, hash: String, address: String, port: Int, waitMs: Long = 1_500): Result =
        recorded(client, hash, TransferActionKind.PEERS) { sent -> addNow(client, hash, address, port, waitMs, sent) }

    private suspend fun addNow(client: TorrentClient, hash: String, address: String, port: Int, waitMs: Long, sent: () -> Unit): Result {
        val exact = LocalPeerAddress.canonical(address) ?: return Result.Refused("Enter one exact IP address and port.")
        if (port !in 1..65535) return Result.Refused("Enter one exact IP address and port.")
        if (!client.supportsPeerAdd) return Result.Refused("This remote client does not take peers from Chunks.")
        when (try { client.privateTorrent(hash) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }) {
            true -> return Result.Refused("This torrent is private, so its peers may come only from its own tracker.")
            null -> return Result.Refused("The remote client did not say whether this torrent is private, so nothing was sent.")
            false -> Unit
        }
        if (connected(client, hash, exact, port) == true) return Result.Verified
        val lost = write(sent) { client.addPeer(hash, exact, port) } ?: return Result.Refused("The remote client refused the peer.")
        repeat(8) {
            delay(waitMs)
            if (connected(client, hash, exact, port) == true) return Result.Verified
        }
        return if (lost) Result.Uncertain else Result.NotConfirmed("The remote client took the address, but $exact has not " +
            "connected yet. The peer may be offline, unreachable or not have this torrent.")
    }

    suspend fun drop(client: TorrentClient, hash: String, address: String, port: Int, waitMs: Long = 500): Result =
        recorded(client, hash, TransferActionKind.PEERS) { sent -> dropNow(client, hash, address, port, waitMs, sent) }

    private suspend fun dropNow(client: TorrentClient, hash: String, address: String, port: Int, waitMs: Long, sent: () -> Unit): Result {
        if (!client.supportsPeerDrop) return Result.Refused("This remote client cannot disconnect one peer.")
        val lost = write(sent) { client.dropPeer(hash, address, port) }
            ?: return Result.Refused("The remote client did not disconnect that peer. It may have left already.")
        repeat(6) {
            if (connected(client, hash, address, port) == false) return Result.Verified
            delay(waitMs)
        }
        return if (lost) Result.Uncertain else Result.NotConfirmed("The remote client answered, but $address is still connected.")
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
        describe(result, clientLabel, if (banning) "$clientLabel now bans $address." else "$clientLabel no longer bans $address.")

    fun describe(result: Result, clientLabel: String, verified: String): String = when (result) {
        Result.Verified -> verified
        is Result.NotConfirmed -> result.reason
        Result.Uncertain -> "The reply from $clientLabel was lost, so it is not known whether the change was made. " +
            "Check again before trying anything else."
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
        if (read.first == null) message = "Connected peers could not be read from $clientLabel."
        else if (read.second == null && client.supportsPeerBans) message = "The banned list could not be read from $clientLabel, so banning is not offered."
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
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { message = null; request++ }, enabled = current && !reading && !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.PROTOCOL_PEER_BANS)) {
            Text(if (peers == null) "Show connected peers" else "Show connected peers again")
        }
        if (reading) Text("Reading this transfer's peers on $clientLabel…", style = MaterialTheme.typography.bodyMedium)
        val shown = peers
        val banned = bans
        if (!reading && shown != null) {
            Text(if (shown.isEmpty()) "No peers are connected to this transfer on $clientLabel now." else
                "${shown.size} connected on $clientLabel now. Client names are what each peer reports about itself.",
                style = MaterialTheme.typography.bodyMedium)
            shown.take(MAX_REMOTE_SHOWN).forEach { peer ->
                val address = peer.address
                Text("${address ?: "address not readable"} · ${peer.client.ifBlank { "unnamed client" }} · " +
                    when (peer.incoming) { true -> "it connected to $clientLabel"; false -> "$clientLabel connected to it"
                        null -> "direction not reported" } +
                    " · ↓ ${remoteRate(peer.downBytesPerSecond)} ↑ ${remoteRate(peer.upBytesPerSecond)}",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.row"))
                if (address != null && banned != null && address !in banned)
                    OutlinedButton(onClick = { confirm = address; message = null }, enabled = current && !busy,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.ban")) {
                        Text("Ban $address…")
                    }
                val port = peer.port
                if (address != null && port != null && client.supportsPeerDrop) RemotePeerDrop(address, port, clientLabel, current && !busy) {
                    run { RemotePeerBans.describe(RemotePeerBans.drop(client, hash, address, port), clientLabel,
                        "$clientLabel disconnected $address from this transfer.") }
                }
                if (address != null && confirm == address) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Ban $address on $clientLabel? $clientLabel will disconnect it and refuse this exact address " +
                        "for every transfer it runs, until it is unbanned. Other addresses, including others on the same " +
                        "network, are not affected.", style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { heading() })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { change(address, banning = true) }, enabled = current && !busy,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.confirm")) {
                            Text(if (ends?.target == null) "Ban on $clientLabel" else "Until I unban it")
                        }
                        ends?.target?.let { target -> TimedBanChoices(current && !busy) { span ->
                            run { withContext(Dispatchers.IO) { TimedPeerBans.ban(context, client, target, address, span, clientLabel) } }
                        } }
                        OutlinedButton(onClick = { confirm = null }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("Cancel")
                        }
                    }
                }
            }
            if (shown.size > MAX_REMOTE_SHOWN) Text("and ${shown.size - MAX_REMOTE_SHOWN} more", style = MaterialTheme.typography.bodySmall)
        }
        if (!reading && banned != null && banned.isNotEmpty()) {
            Text("Banned on $clientLabel (${banned.size})", style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() })
            banned.sorted().take(MAX_REMOTE_SHOWN).forEach { address ->
                Text(address, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { change(address, banning = false) }, enabled = current && !busy,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.unban")) {
                    Text("Unban $address")
                }
                ends?.let { TimedBanEnd(it, address, current && !busy) { target ->
                    run { if (keepBanned(context, target, address)) "$address stays banned on $clientLabel until you unban it."
                        else "The end of this ban could not be removed." }
                } }
            }
            if (banned.size > MAX_REMOTE_SHOWN) Text("and ${banned.size - MAX_REMOTE_SHOWN} more, managed on $clientLabel",
                style = MaterialTheme.typography.bodySmall)
        }
        if (!reading) ends?.let { state -> TimedBanNotes(state) { run {
            withContext(Dispatchers.IO) { TimedPeerBans.Store(context).reset(); TemporarySpeedMode.sync(context) }
            "The saved ends were cleared. No ban was changed."
        } } }
        if (!reading && shown != null && client.supportsPeerAdd) ExactPeerAdd(clientLabel, ChunksSemantics.PROTOCOL_PEER_BANS, current && !busy) { address, port ->
            run { RemotePeerBans.describe(RemotePeerBans.add(client, hash, address, port), clientLabel,
                "$clientLabel is connected to $address for this transfer.") }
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
    Text("Chunks lifts a timed ban itself, while it is open or in a background check Android may delay.",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun TimedBanEnd(state: TimedBanState, address: String, enabled: Boolean, keep: (TimedSwitchTarget) -> Unit) {
    val ban = state.ends[address] ?: return
    val target = state.target ?: return
    Text(if (ban.sent) "Ending this ban; waiting to confirm it." else "Until " + banTime(ban.endsAtMillis),
        style = MaterialTheme.typography.bodySmall)
    if (!ban.sent) OutlinedButton(onClick = { keep(target) }, enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.keep")) { Text("Keep $address banned") }
}

@Composable
private fun TimedBanNotes(state: TimedBanState, reset: () -> Unit) {
    if (!state.readable) {
        Text("Saved ends of timed bans could not be read, so none will be lifted. Clearing them changes no client.",
            style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = reset, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear timed bans") }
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
        Text(if (asking) "Keep $address" else "Disconnect $address…")
    }
    if (!asking) return
    Text("Disconnect $address and keep it out of this transfer? Other transfers are not affected. $clientLabel keeps no list " +
        "of these, so this cannot be undone here. It ends when $clientLabel restarts.", style = MaterialTheme.typography.bodyMedium)
    OutlinedButton(onClick = { asking = false; drop() }, enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.dropConfirm")) {
        Text("Disconnect from this transfer")
    }
}

/** The one address field for Local and remote transfers. */
@Composable
internal fun ExactPeerAdd(clientLabel: String, tag: String, enabled: Boolean, add: (String, Int) -> Unit) {
    var text by remember { mutableStateOf("") }
    val exact = LocalPeerAddress.split(text)?.let { (address, port) -> port?.let { address to it } }
    OutlinedTextField(text, { text = it.take(64) }, label = { Text("Add a peer by IP address and port") }, singleLine = true,
        supportingText = { Text("For example 203.0.113.9:51413 or [2001:db8::9]:51413. $clientLabel connects to it for this " +
            "transfer only. Private torrents are refused.") },
        modifier = Modifier.fillMaxWidth().testTag("$tag.address"))
    OutlinedButton(onClick = { exact?.let { add(it.first, it.second) } }, enabled = enabled && exact != null,
        modifier = Modifier.heightIn(min = 48.dp).testTag("$tag.add")) { Text("Add this peer") }
}

private const val MAX_REMOTE_SHOWN = 50

private fun remoteRate(bytesPerSecond: Long): String = when {
    bytesPerSecond < 1024 -> "$bytesPerSecond B/s"
    bytesPerSecond < 1024 * 1024 -> "${bytesPerSecond / 1024} KiB/s"
    else -> String.format(java.util.Locale.ROOT, "%.1f MiB/s", bytesPerSecond / 1048576.0)
}
