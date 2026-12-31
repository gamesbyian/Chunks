package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.rpc.RemotePeerAddress
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.ClientPeerCopy
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.RemotePeerSource
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Remote swarm merging (F19): no remote client Chunks supports can take verified bytes from another torrent on request.
 * This device can: Local merges matching pieces into the same torrent here, then connects to the remote client as an
 * ordinary peer. The remote client asks for the pieces it lacks and checks each one itself. Its job is never changed.
 *
 * A job the client lists with a v2 hash is named by its full [registered] identity and read through [transfer];
 * [hash] is then this device's own name for the same torrent, never the client's shortened one.
 */
internal object LocalToClientFill {
    sealed interface Plan
    data class Ready(val owner: LocalFolderOwner, val address: String, val port: Int, val from: String,
        val localBytes: Long, val localTotal: Long, val remoteBytes: Long, val remoteTotal: Long) : Plan
    data class Refused(val reason: String, val addressProblem: Boolean = false) : Plan

    suspend fun plan(
        engine: LocalTorrentEngine?, client: TorrentClient, hash: String, label: String, entered: String?,
        resolve: (String) -> List<InetAddress>, registered: TorrentIdentity? = null,
        transfer: suspend () -> ClientTorrent? = { client.torrent(hash) }, source: suspend () -> RemotePeerSource
    ): Plan {
        val job = transfer() ?: return Refused(tr("common.no_longer_lists_this_transfer_2", "{label} no longer lists this transfer.", label))
        val held = job.completedBytes
        val wanted = job.totalBytes
        if (held == null || wanted == null || wanted <= 0) return Refused(tr("local_to_client_fill.did_not_report_how_much_of_this",
            "{label} did not report how much of this transfer it has.",
            label))
        if (held >= wanted) return Refused(tr("local_to_client_fill.already_has_everything_it_asked_for",
            "{label} already has everything it asked for.",
            label))
        val local = engine?.status(hash)?.takeIf { it.metadataKnown && !it.identityUnresolved && it.nativeReviewToken.isNotBlank() }
            ?: return Refused(tr("local_to_client_fill.this_device_does_not_have_this_torrent",
                "This device does not have this torrent. Add it here first. If you hold the same files from another torrent, merge " +
                "them into it, then come back."))
        if (local.doneBytes <= 0) return Refused(tr("local_to_client_fill.this_device_has_no_finished_pieces_of",
            "This device has no finished pieces of this torrent yet."))
        if (local.stopped || local.state !in setOf(LocalTransferState.DOWNLOADING, LocalTransferState.FINISHED, LocalTransferState.SEEDING))
            return Refused(tr("local_to_client_fill.this_torrent_is_not_running_on_this",
                "This torrent is not running on this device, so it cannot send. Start it here first."))
        val identity = engine.readVerifiedInfohashes(hash)?.takeIf { it.nativeRegistration == local.nativeReviewToken }?.identity
            ?.takeIf { registered == null || it == registered }
            ?: return Refused(tr("local_to_client_fill.this_device_could_not_confirm_its_copy",
                "This device could not confirm its copy of this torrent. Refresh, then try again."))
        val peer = source()
        if (peer.isPrivate) return Refused(tr("common.this_is_a_private_torrent_its_peers",
            "This is a private torrent. Its peers may come only from its own tracker."))
        if (!peer.isActive) return Refused(tr("local_to_client_fill.is_not_running_this_torrent_so_it",
            "{label} is not running this torrent, so it cannot receive. Start it there first.",
            label))
        return when (val at = RemotePeerAddress.resolve(peer, resolve, entered)) {
            is RemotePeerAddress.Refused -> Refused(at.reason, at.addressProblem)
            is RemotePeerAddress.At -> Ready(LocalFolderOwner(identity, local.nativeReviewToken, local.savePath),
                at.literal, peer.listenPort.toInt(), at.source.label, local.doneBytes, local.wantedBytes, held, wanted)
        }
    }

    suspend fun reportedSource(
        client: QBittorrentClient, registration: QBittorrentReportedIdentity, label: String, host: String,
        engine: LocalTorrentEngine?
    ): RemotePeerSource {
        val job = client.reportedTransfer(registration)
            ?: throw ClientRefusedException(tr("common.no_longer_lists_this_transfer_2", "{label} no longer lists this transfer.", label))
        val private = engine?.comparisonMetainfo(registration.identity.legacyLocator())
            ?.let(TorrentMetainfoReader::reviewLocalFile)?.takeIf { it.identity == registration.identity }?.isPrivate
            ?: throw ClientRefusedException(tr("local_to_client_fill.this_device_could_not_read_its_own",
                "This device could not read its own definition of this torrent."))
        val port = client.nativeNetwork()?.listenPort?.takeIf { it in 1L..65_535L }
            ?: throw ClientRefusedException(tr("common.did_not_report_one_exact_bittorrent_listening",
                "{label} did not report one exact BitTorrent listening port.",
                label))
        return RemotePeerSource(host, null, port, private,
            isActive = job.runState == ClientRunState.DOWNLOADING || job.runState == ClientRunState.SEEDING, client = label)
    }

    /** One connection request, then only what the remote client itself reports. */
    suspend fun send(
        engine: LocalTorrentEngine, client: TorrentClient, hash: String, label: String, plan: Ready,
        waitMs: Long = 1_000, idleRounds: Int = 45, transfer: suspend () -> ClientTorrent? = { client.torrent(hash) },
        onProgress: (Long) -> Unit = {}
    ): String {
        when (engine.addReviewedPeer(plan.owner, plan.address, plan.port)) {
            null -> return tr("local_to_client_fill.this_devices_copy_changed_check_again_before",
                "This device's copy changed. Check again before sending.")
            false -> return tr("common.this_is_a_private_torrent_its_peers",
                "This is a private torrent. Its peers may come only from its own tracker.")
            true -> Unit
        }
        var best = plan.remoteBytes
        var idle = 0
        while (idle < idleRounds) {
            delay(waitMs)
            val now = try { transfer() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
            val has = now?.completedBytes
            val wanted = now?.totalBytes
            if (has != null && wanted != null && wanted > 0 && has >= wanted)
                return tr("local_to_client_fill.now_has_everything_it_asked_for_checked",
                    "{label} now has everything it asked for: {wanted}, checked by {label} itself.",
                    label, Units.bytes(wanted))
            if (has != null && has > best) { best = has; idle = 0; onProgress(best) } else idle++
            if (engine.reviewedPeers(plan.owner) == null) return tr("local_to_client_fill.this_devices_copy_changed_while_sending_has",
                "This device's copy changed while sending. {label} has {best}.",
                label, Units.bytes(best))
        }
        val gained = best - plan.remoteBytes
        return if (gained > 0) tr("local_to_client_fill.gained_and_then_stopped_gaining_it_has",
            "{label} gained {gained} and then stopped gaining. It has {best} of {remoteTotal}. This device may not hold the rest.",
            label, Units.bytes(gained), Units.bytes(best), Units.bytes(plan.remoteTotal))
        else tr("local_to_client_fill.gained_nothing_from_it_may_already_hold",
            "{label} gained nothing from {address}:{port}. It may already hold every piece this device has, or its peer port may not " +
            "be reachable from here.",
            label, plan.address, plan.port)
    }
}

/** On an unfinished remote job: offers the pieces this device has verified for the same torrent. */
@Composable
internal fun LocalToClientFillControl(
    hash: String, clientLabel: String, generation: Any, current: Boolean, complete: Boolean,
    createClient: () -> TorrentClient, isOwnerCurrent: () -> Boolean,
    engine: () -> LocalTorrentEngine? = LocalEngineHolder::current,
    registered: TorrentIdentity? = null,
    transfer: suspend (TorrentClient) -> ClientTorrent? = { it.torrent(hash) },
    source: suspend (TorrentClient) -> RemotePeerSource
) {
    if (complete) return
    val scope = rememberCoroutineScope()
    var busy by remember(generation, hash) { mutableStateOf(false) }
    var plan by remember(generation, hash) { mutableStateOf<LocalToClientFill.Ready?>(null) }
    var message by remember(generation, hash) { mutableStateOf<String?>(null) }
    var askAddress by remember(generation, hash) { mutableStateOf(false) }
    var address by remember(generation, hash) { mutableStateOf("") }
    fun run(work: suspend () -> Unit) {
        busy = true
        scope.launch {
            try { work() } catch (cancel: CancellationException) { throw cancel } catch (refused: ClientRefusedException) {
                message = refused.message
            } catch (_: Exception) {
                message = tr("common.could_not_be_read_refresh_then_check",
                    "{clientLabel} could not be read. Refresh, then check again.",
                    clientLabel)
            } finally { busy = false }
        }
    }
    fun check() = run {
        message = null
        plan = null
        when (val read = withContext(Dispatchers.IO) {
            val client = createClient()
            LocalToClientFill.plan(engine(), client, hash, clientLabel, address.takeIf { askAddress && it.isNotBlank() },
                { InetAddress.getAllByName(it).toList() }, registered, { transfer(client) }) { source(client) }
        }) {
            is LocalToClientFill.Ready -> plan = read
            is LocalToClientFill.Refused -> { message = read.reason; if (read.addressProblem) askAddress = true }
        }
    }
    fun send(ready: LocalToClientFill.Ready) = run {
        plan = null
        if (!isOwnerCurrent()) { message = tr("local_to_client_fill.this_client_changed_check_again", "This client changed. Check again."); return@run }
        message = tr("local_to_client_fill.connecting_to", "Connecting to {clientLabel}…", clientLabel)
        message = withContext(Dispatchers.IO) {
            val here = engine() ?: return@withContext tr("local_to_client_fill.the_local_engine_is_not_running",
                "The local engine is not running.")
            val client = createClient()
            LocalToClientFill.send(here, client, hash, clientLabel, ready, transfer = { transfer(client) }) { has ->
                scope.launch { if (busy) message = tr("local_to_client_fill.has_of",
                    "{clientLabel} has {has} of {remoteTotal}…",
                    clientLabel, Units.bytes(has), Units.bytes(ready.remoteTotal)) }
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(::check, enabled = current && !busy, modifier = Modifier.heightIn(min = 48.dp).testTag(FILL_TAG)) {
            Text(tr("local_to_client_fill.send_this_devices_pieces_to_this_job", "Send this device's pieces to this job"))
        }
        plan?.let { ready -> LocalToClientFillReview(ready, clientLabel, current && !busy, { send(ready) }) { plan = null } }
        if (askAddress) OutlinedTextField(address, { address = it.take(253) }, label = { Text(tr("common.remote_peer_address",
            "Remote peer address")) }, singleLine = true,
            supportingText = { Text(tr("local_to_client_fill.enter_the_address_listens_on_then_check",
                "Enter the address {clientLabel} listens on, then check again.",
                clientLabel)) })
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("$FILL_TAG.message").semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun LocalToClientFillReview(ready: LocalToClientFill.Ready, clientLabel: String, enabled: Boolean, send: () -> Unit, cancel: () -> Unit) {
    Text(tr("local_to_client_fill.this_device_has_of_has_of_chunks",
        "This device has {localBytes} of {localTotal}. {clientLabel} has {remoteBytes} of {remoteTotal}. Chunks connects to " +
        "{address}:{port} ({from}) as a peer. {clientLabel} takes only the pieces it lacks and checks each one. This uses this " +
        "device's upload data and follows its limits. Other peers may also contribute.",
        Units.bytes(ready.localBytes), Units.bytes(ready.localTotal), clientLabel, Units.bytes(ready.remoteBytes), Units.bytes(ready.remoteTotal), ready.address, ready.port, ready.from), style = MaterialTheme.typography.bodyMedium)
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(send, enabled = enabled, modifier = place.testTag("$FILL_TAG.confirm")) { Text(tr("local_to_client_fill.send_pieces",
            "Send pieces")) }
        OutlinedButton(cancel, modifier = place) { Text(tr("common.cancel", "Cancel")) }
    }
}

@Composable
internal fun LocalToClientFillControl(
    hash: String, profile: CombinedReadOnlyProtocolProfile, details: io.github.gamesbyian.chunks.model.UnifiedTransferDetail,
    createClient: () -> TorrentClient, isOwnerCurrent: () -> Boolean
) {
    val host = profile.host ?: return
    LocalToClientFillControl(hash, profile.label, profile.identityWitness,
        current = details.readState == io.github.gamesbyian.chunks.model.TransferDetailReadState.CURRENT,
        complete = details.observation?.progressPpm == 1_000_000, createClient, isOwnerCurrent) {
        ClientPeerCopy.source(it, hash, profile.label, host)
    }
}

/**
 * The same offer for a qBittorrent job listed with a v2 hash. The full identity names both copies, so whether the
 * torrent is private is read from this device's own proven definition: it is part of the hashed info dictionary.
 */
@Composable
internal fun LocalToClientFillControl(
    profile: CombinedReadOnlyProtocolProfile, registration: QBittorrentReportedIdentity, isOwnerCurrent: () -> Boolean,
    engine: () -> LocalTorrentEngine? = LocalEngineHolder::current
) {
    val host = profile.host ?: return
    val create = profile.operations ?: return
    val key = registration.identity.legacyLocator()
    LocalToClientFillControl(key, profile.label, registration, current = isOwnerCurrent(), complete = false,
        createClient = { create().client }, isOwnerCurrent = isOwnerCurrent, engine = engine,
        registered = registration.identity,
        transfer = { (it as QBittorrentClient).reportedTransfer(registration) }) { client ->
        LocalToClientFill.reportedSource(client as QBittorrentClient, registration, profile.label, host, engine())
    }
}

internal const val FILL_TAG = "chunks.fillRemoteJob"
