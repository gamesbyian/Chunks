package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.ServerToLocalCopy
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.ClientPeerCopy
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * "Copy files to this device" for a completed server transfer. Checking only
 * reads from the server; confirming opens the local device's own magnet Add review,
 * where the Place and Start are chosen and confirmed as usual. The server
 * transfer is never changed (Copy, not Move).
 */
@Composable
internal fun ServerToLocalCopyControl(
    remote: RTorrentRemote,
    transfer: RemoteTransfer,
    stale: Boolean,
    onReviewLocalAdd: (String) -> Unit
) {
    if (transfer.sizeBytes <= 0 || transfer.completedBytes != transfer.sizeBytes) return
    PeerCopyPanel(listOf(remote, transfer.hash, transfer.name, transfer.sizeBytes, transfer.directory), stale, onReviewLocalAdd) { entered ->
        val source = remote.peerSource(transfer.hash)
        withContext(Dispatchers.IO) {
            ServerToLocalCopy.plan(transfer, source, { InetAddress.getAllByName(it).toList() }, entered)
        }
    }
}

/**
 * Opens the reviewed Local Add for a magnet, under the privacy scope of the client it came from. Provided once by
 * the app; the Transfers screen, already at the compiler's register limit, does not carry it as a parameter.
 */
internal val LocalCopyToDevice = staticCompositionLocalOf<((magnet: String, privacyScope: String) -> Unit)?> { null }

@Composable
internal fun ClientToLocalCopyControl(
    hash: String, profile: CombinedReadOnlyProtocolProfile, details: UnifiedTransferDetail,
    createClient: () -> TorrentClient, isOwnerCurrent: () -> Boolean
) {
    val open = LocalCopyToDevice.current ?: return
    val scope = CombinedReadOnlyProtocolAdmission.privacyScope(profile) ?: return
    ClientToLocalCopyControl(hash, profile.label, profile.host, profile.identityWitness,
        current = details.readState == TransferDetailReadState.CURRENT,
        complete = details.observation?.progressPpm == 1_000_000, createClient, isOwnerCurrent) { open(it, scope) }
}

/** The same copy for a finished BiglyBT job. The inventory holds public jobs only, and every read checks that again. */
@Composable
internal fun BiglyToLocalCopyControl(
    hash: String, profile: CombinedReadOnlyProtocolProfile, details: UnifiedTransferDetail,
    createClient: () -> TorrentClient, isOwnerCurrent: () -> Boolean
) {
    val open = LocalCopyToDevice.current ?: return
    val scope = CombinedReadOnlyProtocolAdmission.privacyScope(profile) ?: return
    val host = profile.host ?: return
    if (details.observation?.progressPpm != 1_000_000) return
    PeerCopyPanel(listOf(profile.identityWitness, hash), details.readState != TransferDetailReadState.CURRENT,
        { if (isOwnerCurrent()) open(it, scope) }) { entered ->
        withContext(Dispatchers.IO) {
            val client = createClient()
            ClientPeerCopy.plan(client, hash, profile.label, host, entered, privacy = { client.privateTorrent(hash) }) {
                InetAddress.getAllByName(it).toList() }
        }
    }
}

/** The same copy for a finished job of Transmission, qBittorrent or Deluge, read again when asked. */
@Composable
internal fun ClientToLocalCopyControl(
    hash: String, clientLabel: String, host: String?, generation: String, current: Boolean, complete: Boolean,
    createClient: () -> TorrentClient, isOwnerCurrent: () -> Boolean, onReviewLocalAdd: (String) -> Unit
) {
    if (!complete || host == null) return
    PeerCopyPanel(listOf(generation, hash), !current, { if (isOwnerCurrent()) onReviewLocalAdd(it) }) { entered ->
        withContext(Dispatchers.IO) {
            ClientPeerCopy.plan(createClient(), hash, clientLabel, host, entered) { InetAddress.getAllByName(it).toList() }
        }
    }
}

/** The same copy for a finished qBittorrent v2 or hybrid job, bound to its exact registration. */
@Composable
internal fun ReportedToLocalCopyControl(
    profile: CombinedReadOnlyProtocolProfile, registration: QBittorrentReportedIdentity, isOwnerCurrent: () -> Boolean
) {
    val open = LocalCopyToDevice.current ?: return
    val scope = CombinedReadOnlyProtocolAdmission.privacyScope(profile) ?: return
    val host = profile.host ?: return
    val create = profile.operations ?: return
    PeerCopyPanel(listOf(profile.identityWitness, registration), !isOwnerCurrent(), { if (isOwnerCurrent()) open(it, scope) }) { entered ->
        withContext(Dispatchers.IO) {
            ClientPeerCopy.reportedPlan(create().client as QBittorrentClient, registration, profile.label, host, entered) {
                InetAddress.getAllByName(it).toList() }
        }
    }
}

@Composable
private fun PeerCopyPanel(
    /** A shared infohash can exist on different authenticated profiles. A saved peer-copy draft is authority for this
     * exact remote session and source, never for whichever client happens to display the same torrent next. */
    owner: List<Any>, stale: Boolean, onReviewLocalAdd: (String) -> Unit,
    read: suspend (String?) -> ServerToLocalCopy.Plan
) {
    val scope = key(owner) { rememberCoroutineScope() }
    var checking by remember(owner) { mutableStateOf(false) }
    var plan by remember(owner) { mutableStateOf<ServerToLocalCopy.Plan?>(null) }
    var addressDraft by remember(owner) { mutableStateOf("") }
    var editingAddress by remember(owner) { mutableStateOf(false) }

    fun check(addressOverride: String?) {
        checking = true
        plan = null
        scope.launch {
            plan = try { read(addressOverride) } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                ServerToLocalCopy.Refused(tr("server_to_local_copy_control.chunks_could_not_read_the_remote_clients",
                    "Chunks could not read the remote client's peer details. Nothing changed."))
            } finally {
                checking = false
            }
        }
    }

    ActionTile(if (checking) tr("server_to_local_copy_control.checking_the_remote_client", "Checking the remote client…") else tr("common.copy_files_to_this_device", "Copy files to this device"), ChunksColors.Yellow,
        onClick = { editingAddress = false; check(null) },
        enabled = !stale && !checking,
        modifier = Modifier.fillMaxWidth(),
        icon = R.drawable.chunks_glyph_folder, stacked = false, identity = tr("common.copy_files_to_this_device",
            "Copy files to this device"))

    when (val current = plan) {
        is ServerToLocalCopy.Ready -> {
            Text(tr("server_to_local_copy_control.chunks_will_download_all_onto_this_device",
                "Chunks will download all {currentBytes} onto this device, directly from your remote client at {peer} " +
                "({addressSourceLabel}), and verify every piece against the torrent's own hashes. The remote transfer stays exactly " +
                "as it is and keeps seeding; it uploads this data to the local device. This uses the local device's storage and " +
                "network data, and other public peers may also contribute pieces.",
                Units.bytes(current.bytes), current.peer, current.addressSource.label),
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    // Consume this exact-session review *before* navigation may
                    // dispose the current composition. The magnet is captured
                    // first; the callback still receives the exact reviewed plan.
                    val reviewedMagnet = current.magnet
                    plan = null
                    onReviewLocalAdd(reviewedMagnet)
                }, enabled = !stale,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.review_local_add", "Review local Add")) }
                OutlinedButton(onClick = { plan = null },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
            }
        }
        is ServerToLocalCopy.Refused -> {
            Text(current.reason, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
            LaunchedEffect(current) { if (current.addressProblem) editingAddress = true }
            OutlinedButton(onClick = { plan = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("common.close", "Close"))
            }
        }
        null -> Unit
    }
    if (plan is ServerToLocalCopy.Ready && !editingAddress) {
        TextButton(onClick = { editingAddress = true }, enabled = !checking,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("server_to_local_copy_control.use_a_different_host_address",
                "Use a different host address…")) }
    }
    if (editingAddress) {
        Text(tr("server_to_local_copy_control.enter_the_ip_address_or_hostname_your",
            "Enter the IP address or hostname your remote client listens on (your provider's dashboard may list it). Only this peer " +
            "hint changes; nothing is sent to the remote client."), style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(value = addressDraft, onValueChange = { addressDraft = it.take(253) },
            label = { Text(tr("common.remote_peer_address", "Remote peer address")) }, singleLine = true,
            modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { check(addressDraft) },
                enabled = !stale && !checking && addressDraft.isNotBlank(),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("server_to_local_copy_control.check_with_this_address",
                    "Check with this address")) }
            OutlinedButton(onClick = { editingAddress = false; addressDraft = "" },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
        }
    }
}
