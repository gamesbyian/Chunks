package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientNetworkEditor
import io.github.gamesbyian.chunks.rpc.NativeNetwork
import io.github.gamesbyian.chunks.rpc.NetworkField
import io.github.gamesbyian.chunks.rpc.NetworkTarget
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The client's network and peer settings; switches and peer limits change one reviewed field at a time. */
@Composable
internal fun NativeNetworkSettings(
    label: String, kind: String, editor: ClientNetworkEditor, restartNote: String? = null,
    /** The caller's exact-client authority (selected profile, account), re-checked up to the wire. */
    ownerCurrent: () -> Boolean = { true },
    load: suspend () -> NativeNetwork?
) {
    var refresh by remember(editor) { mutableIntStateOf(0) }
    var loading by remember(editor) { mutableStateOf(true) }
    var network by remember(editor) { mutableStateOf<NativeNetwork?>(null) }
    var editing by remember(editor) { mutableStateOf<NetworkField?>(null) }
    var applying by remember(editor) { mutableStateOf(false) }
    var result by remember(editor) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val guard = rememberGuardedSettingApply(editor, ownerCurrent)
    // The authority this reading was taken under; Apply needs both to be current.
    var reviewedAuthority by remember(editor) { mutableStateOf<GuardedSettingApply.Witness?>(null) }
    LaunchedEffect(editor, refresh) {
        loading = true
        network = null
        reviewedAuthority = null
        try {
            val witness = guard.capture()
            network = withTimeoutOrNull(45_000) { load() }
            reviewedAuthority = witness
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            network = null // The reply may contain private account information.
        } finally {
            loading = false
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("$kind · Network & peers", style = MaterialTheme.typography.titleMedium)
        Text(when {
            applying -> "Changing this client's network setting…"
            loading -> "Reading this client's network settings…"
            network != null -> "Network settings confirmed by this client."
            else -> "Could not confirm network settings for this client."
        }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val current = network
        current?.let {
            CopyableClientSettingValues(editor, networkLines(it), "Copy network settings") {
                network === current && !loading && !applying
            }
        }
        if (current != null) restartNote?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        result?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        val field = editing
        if (current != null && !loading && !applying) {
            if (field == null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NetworkField.entries.filter { ClientNetworkEditor.present(current, it) }.forEach { candidate ->
                        OutlinedButton(onClick = { result = null; editing = candidate },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Change ${networkFieldName(candidate)}") }
                    }
                }
            } else {
                NetworkEditReview(label, current, field, restartNote, onCancel = { editing = null }) { target ->
                    guard.start(scope, reviewedAuthority, stillReviewed = { editing == field && network === current },
                        begin = { applying = true }, edit = { editor.apply(current, field, target) },
                        settle = { outcome ->
                            result = networkOutcomeText(networkFieldName(field), outcome)
                            editing = null
                            refresh++ // Every outcome is followed by a fresh read; nothing is re-sent.
                        },
                        release = { applying = false })
                }
            }
        }
        OutlinedButton(onClick = { loading = true; refresh++ }, enabled = !loading && !applying,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh network settings") }
    }
}

/** qBittorrent's daemon-level status, independent of the configured port and peer-direction reads. */
@Composable
internal fun QBittorrentPeerConnectionCheck(client: QBittorrentClient) {
    var request by remember(client) { mutableIntStateOf(0) }
    var checking by remember(client) { mutableStateOf(false) }
    var report by remember(client) { mutableStateOf<String?>(null) }
    LaunchedEffect(client, request) {
        if (request == 0) return@LaunchedEffect
        report = when (withTimeoutOrNull(15_000) { client.peerConnectionStatus() }) {
            QBittorrentClient.PeerConnectionStatus.CONNECTED -> "qBittorrent reports Connected."
            QBittorrentClient.PeerConnectionStatus.FIREWALLED -> "qBittorrent reports Firewalled."
            QBittorrentClient.PeerConnectionStatus.DISCONNECTED -> "qBittorrent reports Disconnected."
            null -> "qBittorrent's peer connection status could not be confirmed."
        }
        checking = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = {
            checking = true
            report = null
            request++
        }, enabled = !checking, modifier = Modifier.heightIn(min = 48.dp)) { Text("Check peer connection status") }
        val message = if (checking) "Reading peer connection status…" else report
        message?.let {
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(it)
                if (!checking) Text("External port reachability remains unverified.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun NetworkEditReview(
    label: String, reviewed: NativeNetwork, field: NetworkField, restartNote: String?,
    onCancel: () -> Unit, onApply: (NetworkTarget) -> Unit
) {
    var draft by remember(field) { mutableStateOf("") }
    var target by remember(field) { mutableStateOf<NetworkTarget?>(null) }
    val chosen = target
    val switch = ClientNetworkEditor.switchOf(reviewed, field)
    if (chosen == null) {
        if (switch != null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { target = NetworkTarget.Switch(!switch) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (switch) "Review turning off" else "Review turning on")
                }
                OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            }
        } else {
            val count = draft.toLongOrNull()
            val valid = count != null && ClientNetworkEditor.representable(reviewed, field, NetworkTarget.Count(count)) == null
            OutlinedTextField(value = draft, onValueChange = { value -> draft = value.filter(Char::isDigit).take(5) },
                label = { Text("New ${networkFieldName(field)} (${networkCountUnit(field)})") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { target = NetworkTarget.Count(requireNotNull(count)) }, enabled = valid,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Review limit") }
                if (reviewed.unlimitedPeersExpressible) OutlinedButton(onClick = { target = NetworkTarget.Unlimited },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Review unlimited") }
                OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            }
        }
    } else {
        val value = when (chosen) {
            is NetworkTarget.Switch -> if (chosen.on) "on" else "off"
            NetworkTarget.Unlimited -> "unlimited"
            is NetworkTarget.Count -> "${chosen.count} ${networkCountUnit(field)}"
        }
        val discovery = if (chosen is NetworkTarget.Switch && chosen.on &&
            field in setOf(NetworkField.DHT, NetworkField.PEX, NetworkField.LSD))
            " The client will find and announce to more peers; clients still keep this off for private torrents." else ""
        Text("Set ${networkFieldName(field)} on $label to $value? This changes the client itself and applies to every " +
            "transfer on it, not only those added with Chunks.$discovery" + restartNote?.let { " $it" }.orEmpty())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApply(chosen) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply change") }
            OutlinedButton(onClick = { target = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
            OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    }
}

/** F08.07: the client's peer port is not how Chunks reaches the client, and is not a reachability result. */
internal const val PEER_PORT_DISTINCTION = "The client reports its configured BitTorrent peer port. " +
    "Its bound listener and whether peers can reach it are unverified. Chunks connects through the management endpoint."

internal fun networkLines(network: NativeNetwork): List<String> = buildList {
    network.listenPort?.let {
        add("Configured peer port · $it (read-only here)")
        add(PEER_PORT_DISTINCTION)
    }
    network.randomPortOnRestart?.let {
        add(if (it) "Choose a random peer port on restart · on" else "Choose a random peer port on restart · off")
    }
    network.encryption?.let {
        add("Encryption · " + when (it) {
            NativeNetwork.Encryption.REQUIRED -> "required"
            NativeNetwork.Encryption.PREFERRED -> "preferred"
            NativeNetwork.Encryption.ALLOWED -> "allowed"
            NativeNetwork.Encryption.DISABLED -> "off"
            NativeNetwork.Encryption.UNKNOWN -> "not recognised"
        } + " (read-only here)")
    }
    for (field in NetworkField.entries) {
        ClientNetworkEditor.switchOf(network, field)?.let { add("${networkFieldTitle(field)} · ${if (it) "on" else "off"}") }
        ClientNetworkEditor.limitOf(network, field)?.let {
            add("${networkFieldTitle(field)} · ${if (it.limited) it.count.toString() else "unlimited"}")
        }
    }
}

private fun networkFieldTitle(field: NetworkField) = when (field) {
    NetworkField.DHT -> "DHT"
    NetworkField.PEX -> "Peer exchange"
    NetworkField.LSD -> "Local peer discovery"
    NetworkField.PORT_FORWARDING -> "Automatic port forwarding"
    NetworkField.PEERS_GLOBAL -> "Peer connections, all transfers"
    NetworkField.PEERS_PER_TORRENT -> "Peer connections per transfer"
    NetworkField.UPLOAD_SLOTS_GLOBAL -> "Upload slots, all transfers"
    NetworkField.UPLOAD_SLOTS_PER_TORRENT -> "Upload slots per transfer"
}

private fun networkCountUnit(field: NetworkField) = if (ClientNetworkEditor.isUploadSlots(field)) "upload slots" else "peers"

private fun networkFieldName(field: NetworkField) = when (field) {
    NetworkField.DHT -> "DHT"
    NetworkField.PEX -> "peer exchange"
    NetworkField.LSD -> "local peer discovery"
    NetworkField.PORT_FORWARDING -> "automatic port forwarding"
    NetworkField.PEERS_GLOBAL -> "overall peer limit"
    NetworkField.PEERS_PER_TORRENT -> "per-transfer peer limit"
    NetworkField.UPLOAD_SLOTS_GLOBAL -> "overall upload-slot limit"
    NetworkField.UPLOAD_SLOTS_PER_TORRENT -> "per-transfer upload-slot limit"
}

private fun networkOutcomeText(name: String, outcome: SettingEditOutcome<NativeNetwork>): String = when (outcome) {
    is SettingEditOutcome.Verified -> "Changed: the client now reports the new $name setting."
    is SettingEditOutcome.Unchanged -> "No change sent: the client already reports that $name setting."
    is SettingEditOutcome.ChangedSinceReview ->
        "No change sent: the client's network settings changed since you reviewed them. Check the current values."
    is SettingEditOutcome.Refused -> "No change sent: ${outcome.reason.removeSuffix(".")}."
    is SettingEditOutcome.Pending ->
        "The client accepted the request but does not yet report exactly the new $name setting. Check before trying again."
    is SettingEditOutcome.Uncertain ->
        "Not confirmed: the client may have changed the $name setting. Check the current values before trying again."
}
