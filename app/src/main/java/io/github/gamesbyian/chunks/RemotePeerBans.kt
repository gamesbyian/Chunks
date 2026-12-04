package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalPeerAddress
import io.github.gamesbyian.chunks.model.RemoteConnectedPeer
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * F04.11 on a remote client: ban or unban one exact peer address. A ban is verified only by a fresh read of the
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

    suspend fun ban(client: TorrentClient, address: String): Result {
        val exact = LocalPeerAddress.canonical(address) ?: return Result.Refused("Only one exact IP address can be banned.")
        if (!client.supportsPeerBans) return Result.Refused("This remote client cannot ban peers from Chunks.")
        val lost = write { client.banPeerAddress(exact) } ?: return Result.Refused("The remote client refused the ban.")
        val after = read(client) ?: return Result.Uncertain
        return when {
            exact in after -> Result.Verified
            lost -> Result.Uncertain
            else -> Result.NotConfirmed("The remote client answered, but its banned list does not include $exact.")
        }
    }

    suspend fun unban(client: TorrentClient, address: String): Result {
        val exact = LocalPeerAddress.canonical(address) ?: return Result.Refused("Only one exact IP address can be unbanned.")
        if (!client.supportsPeerBans) return Result.Refused("This remote client cannot change bans from Chunks.")
        val before = read(client) ?: return Result.Refused("The banned list could not be read, so nothing was changed.")
        if (exact !in before) return Result.Verified
        val lost = write { client.unbanPeerAddress(exact) } ?: return Result.Refused("The remote client refused the change.")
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

    /** True when the reply was lost after sending, false when answered, null when refused before any change. */
    private suspend fun write(block: suspend () -> Unit): Boolean? = try {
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

    private suspend fun read(client: TorrentClient): Set<String>? = try {
        client.bannedPeerAddresses()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    fun describe(result: Result, address: String, clientLabel: String, banning: Boolean): String = when (result) {
        Result.Verified -> if (banning) "$clientLabel now bans $address." else "$clientLabel no longer bans $address."
        is Result.NotConfirmed -> result.reason
        Result.Uncertain -> "The reply from $clientLabel was lost, so it is not known whether the change was made. " +
            "Check again before trying anything else."
        is Result.Refused -> result.reason
    }
}

/** Details on a typed remote client that bans peers: its connected peers, with an exact-address ban, on request. */
@Composable
internal fun RemoteDetailsPeers(hash: String, clientLabel: String, current: Boolean, client: TorrentClient) {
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
            val b = try { client.bannedPeerAddresses() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
            p to b
        }
        peers = read.first; bans = read.second
        if (read.first == null) message = "Connected peers could not be read from $clientLabel."
        else if (read.second == null) message = "The banned list could not be read from $clientLabel, so banning is not offered."
        reading = false
    }
    fun change(address: String, banning: Boolean) {
        busy = true
        scope.launch {
            val result = if (banning) RemotePeerBans.ban(client, address) else RemotePeerBans.unban(client, address)
            message = RemotePeerBans.describe(result, address, clientLabel, banning)
            confirm = null
            busy = false
            request++
        }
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
                if (address != null && confirm == address) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Ban $address on $clientLabel? $clientLabel will disconnect it and refuse this exact address " +
                        "for every transfer it runs, until it is unbanned. Other addresses, including others on the same " +
                        "network, are not affected.", style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { heading() })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { change(address, banning = true) }, enabled = current && !busy,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.confirm")) {
                            Text("Ban on $clientLabel")
                        }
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
            }
            if (banned.size > MAX_REMOTE_SHOWN) Text("and ${banned.size - MAX_REMOTE_SHOWN} more, managed on $clientLabel",
                style = MaterialTheme.typography.bodySmall)
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("${ChunksSemantics.PROTOCOL_PEER_BANS}.message")) }
    }
}

private const val MAX_REMOTE_SHOWN = 50

private fun remoteRate(bytesPerSecond: Long): String = when {
    bytesPerSecond < 1024 -> "$bytesPerSecond B/s"
    bytesPerSecond < 1024 * 1024 -> "${bytesPerSecond / 1024} KiB/s"
    else -> String.format(java.util.Locale.ROOT, "%.1f MiB/s", bytesPerSecond / 1048576.0)
}
