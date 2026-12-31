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
import io.github.gamesbyian.chunks.rpc.RemotePeerAddress
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RemotePeerSource
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O181: one remote client fills the gaps in another's copy of the same torrent. Chunks tells one of them the other's
 * exact peer address; the pieces then travel between the two clients and never through this device. The receiving
 * client asks only for what it lacks and checks every piece itself. No job, file or setting is changed.
 *
 * It is the same peer request as [LocalToClientFill], with a client in place of this device.
 */
internal object ServerToServerFill {
    /** One client's registration of the torrent. [hash] is that client's own name for the job. */
    class Job(val label: String, val client: TorrentClient, val hash: String, private val host: String?,
              private val read: suspend () -> ClientTorrent?, private val privacy: suspend () -> Boolean?) {
        suspend fun transfer() = read()
        suspend fun isPrivate() = privacy()

        /** Where this client itself takes peers. */
        suspend fun listener(): RemotePeerSource? {
            if (client is RTorrentClientAdapter) return client.peerSource(hash)
            val port = client.nativeNetwork()?.listenPort?.takeIf { it in 1L..65_535L } ?: return null
            return RemotePeerSource(host ?: return null, null, port, isPrivate = true, isActive = true, client = label)
        }
    }

    /** The job this client holds for [identity], or null when it holds none it can name exactly. */
    suspend fun find(client: TorrentClient, label: String, host: String?, identity: TorrentIdentity): Job? {
        if (client is QBittorrentClient) {
            val full = client.torrents().mapNotNull { it.reportedBep52 }.singleOrNull {
                if (identity.v2 != null) it.identity == identity else it.identity.v1 == identity.v1 }
            if (full != null) return Job(label, client, full.locator, host, { client.reportedTransfer(full) },
                { client.reportedSeedingFacts(full)?.takeIf { it.metadataPending != true }?.isPrivate })
        }
        // The v1 hash alone names the same info dictionary, so a client that lists only it holds the same pieces.
        val v1 = identity.v1 ?: return null
        if (client.torrent(v1) == null) return null
        return Job(label, client, v1, host, { client.torrent(v1) }, { client.privateTorrent(v1) })
    }

    /** One connection request: [asked] is told to connect to [other] at [address] and [port]. */
    class Dial(val asked: Job, val other: Job, val address: String, val port: Int, val from: String)

    sealed interface Plan { val donor: String }
    class Ready(val receiver: Job, val source: Job, val dials: List<Dial>, val receiverBytes: Long, val receiverTotal: Long,
                val sourceBytes: Long, val sourceTotal: Long) : Plan { override val donor get() = source.label }
    class Refused(override val donor: String, val reason: String, val addressOf: String? = null) : Plan

    private val ClientTorrent.running get() = runState == ClientRunState.DOWNLOADING || runState == ClientRunState.SEEDING

    /** Privacy is part of the info dictionary both jobs share, so one client's plain answer speaks for both. */
    private suspend fun private(a: Job, b: Job): Boolean? {
        val said = listOf(a.isPrivate(), b.isPrivate())
        return if (true in said) true else if (false in said) false else null
    }

    /** Read-only. [entered] is an address the person gave for the client that is asked for its address. */
    suspend fun plan(receiver: Job, source: Job, entered: String?, resolve: (String) -> List<InetAddress>): Plan {
        fun refused(reason: String, addressOf: String? = null) = Refused(source.label, reason, addressOf)
        val lacking = receiver.transfer() ?: return refused(tr("server_to_server_fill.no_longer_lists_this_transfer",
            "{receiverLabel} no longer lists this transfer.",
            receiver.label))
        val holding = source.transfer() ?: return refused(tr("server_to_server_fill.no_longer_lists_this_transfer_2",
            "{sourceLabel} no longer lists this transfer.",
            source.label))
        val held = lacking.completedBytes
        val wanted = lacking.totalBytes
        if (held == null || wanted == null || wanted <= 0) return refused(tr("server_to_server_fill.did_not_report_how_much_of_this",
            "{receiverLabel} did not report how much of this transfer it has.",
            receiver.label))
        if (held >= wanted) return refused(tr("server_to_server_fill.already_has_everything_it_asked_for",
            "{receiverLabel} already has everything it asked for.",
            receiver.label))
        val offered = holding.completedBytes
        val total = holding.totalBytes
        if (offered == null || total == null || total <= 0) return refused(tr("server_to_server_fill.did_not_report_how_much_of_this_2",
            "{sourceLabel} did not report how much of this transfer it has.",
            source.label))
        if (offered <= 0) return refused(tr("server_to_server_fill.has_none_of_this_transfer_yet",
            "{sourceLabel} has none of this transfer yet.",
            source.label))
        if (!lacking.running) return refused(tr("server_to_server_fill.is_not_running_this_torrent_so_it",
            "{receiverLabel} is not running this torrent, so it cannot receive. Start it there first.",
            receiver.label))
        if (!holding.running) return refused(tr("server_to_server_fill.is_not_running_this_torrent_so_it_2",
            "{sourceLabel} is not running this torrent, so it cannot send. Start it there first.",
            source.label))
        when (private(receiver, source)) {
            true -> return refused(tr("common.this_is_a_private_torrent_its_peers",
                "This is a private torrent. Its peers may come only from its own tracker."))
            null -> return refused(tr("server_to_server_fill.neither_nor_said_whether_this_torrent_is",
                "Neither {receiverLabel} nor {sourceLabel} said whether this torrent is private, so nothing was sent.",
                receiver.label, source.label))
            false -> Unit
        }
        if (!receiver.client.supportsPeerAdd && !source.client.supportsPeerAdd)
            return refused(tr("server_to_server_fill.neither_nor_takes_a_peer_address_from",
                "Neither {receiverLabel} nor {sourceLabel} takes a peer address from Chunks. Copy the files from {sourceLabel} to " +
                "this device, then send this device's pieces.",
                receiver.label, source.label))
        var problem: Refused? = null
        // The receiver asks first. The other way round can still work when only the receiver is reachable.
        val dials = listOf(receiver to source, source to receiver).filter { it.first.client.supportsPeerAdd }.mapNotNull { (asked, other) ->
            fun drop(reason: String, address: Boolean) {
                if (problem == null) problem = refused(reason, other.label.takeIf { address })
            }
            val listener = other.listener()
            if (listener == null) { drop(tr("server_to_server_fill.did_not_report_one_exact_bittorrent_listening",
                "{otherLabel} did not report one exact BitTorrent listening port.",
                other.label), false); return@mapNotNull null }
            // An address the person entered belongs to the first client asked for one.
            val at = RemotePeerAddress.resolve(listener, resolve, entered.takeIf { asked === receiver || !receiver.client.supportsPeerAdd })
            when (at) {
                is RemotePeerAddress.Refused -> { drop(at.reason, at.addressProblem); null }
                is RemotePeerAddress.At -> if (at.address.isLoopbackAddress && asked.listener()?.rpcHost !in LOOPBACK) {
                    drop(tr("server_to_server_fill.s_address_is_only_reachable_on_its",
                        "{otherLabel}'s address is only reachable on its own machine. Enter the address {askedLabel} can reach it at.",
                        other.label, asked.label), true)
                    null
                } else Dial(asked, other, at.literal, listener.listenPort.toInt(), at.source.label)
            }
        }
        if (dials.isEmpty()) return problem ?: refused(tr("server_to_server_fill.chunks_could_not_find_an_address_for",
            "Chunks could not find an address for {sourceLabel}.",
            source.label))
        return Ready(receiver, source, dials, held, wanted, offered, total)
    }

    /** At most one connection request per direction, then only what the receiving client itself reports. */
    suspend fun send(plan: Ready, stillCurrent: () -> Boolean = { true }, waitMs: Long = 1_000, idleRounds: Int = 45,
                     onProgress: (Long) -> Unit = {}): String {
        val to = plan.receiver
        val from = plan.source
        var best = plan.receiverBytes
        var asked = 0
        for (dial in plan.dials) {
            if (!stillCurrent()) return if (asked == 0) tr("server_to_server_fill.a_client_changed_check_again",
                "A client changed. Check again.") else tr("server_to_server_fill.stopped_has",
                "Stopped. {toLabel} has {best}.",
                to.label, Units.bytes(best))
            // Read again right before the request: a private answer or a missing job must stop it.
            if (private(to, from) != false || to.transfer() == null || from.transfer() == null)
                return tr("server_to_server_fill.this_transfer_changed_on_a_client_check",
                    "This transfer changed on a client. Check again before continuing.")
            if (!stillCurrent()) return tr("server_to_server_fill.a_client_changed_check_again", "A client changed. Check again.")
            try { dial.asked.client.addPeer(dial.asked.hash, dial.address, dial.port) } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: ClientRefusedException) { continue } catch (_: Exception) {
                // The reply may be lost after the client took the address, so what it reports next still counts.
            }
            asked++
            var idle = 0
            while (idle < idleRounds) {
                delay(waitMs)
                val now = try { to.transfer() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
                val has = now?.completedBytes
                val wanted = now?.totalBytes
                if (has != null && wanted != null && wanted > 0 && has >= wanted)
                    return tr("server_to_server_fill.now_has_everything_it_asked_for_checked",
                        "{toLabel} now has everything it asked for: {wanted}, checked by {toLabel} itself.",
                        to.label, Units.bytes(wanted))
                if (has != null && has > best) { best = has; idle = 0; onProgress(best) } else idle++
                if (!stillCurrent()) return tr("server_to_server_fill.stopped_watching_has_a_connection_already_made",
                    "Stopped watching. {toLabel} has {best}. A connection already made can continue.",
                    to.label, Units.bytes(best))
            }
            // Gaining something shows the two are connected. Asking the other way would not add pieces.
            if (best > plan.receiverBytes) break
        }
        if (asked == 0) return tr("server_to_server_fill.no_client_took_the_peer_address_nothing",
            "No client took the peer address. Nothing changed.")
        val gained = best - plan.receiverBytes
        return if (gained > 0) tr("server_to_server_fill.gained_and_then_stopped_gaining_it_has",
            "{toLabel} gained {gained} and then stopped gaining. It has {best} of {receiverTotal}. {fromLabel} may not hold the rest.",
            to.label, Units.bytes(gained), Units.bytes(best), Units.bytes(plan.receiverTotal), from.label)
        else tr("server_to_server_fill.gained_nothing_from_it_may_already_hold",
            "{toLabel} gained nothing from {fromLabel}. It may already hold every piece {fromLabel} has, or neither client can reach " +
            "the other's peer port.",
            to.label, from.label)
    }

    private val LOOPBACK = setOf("localhost", "127.0.0.1", "::1")
}

/** On an unfinished remote job: looks for the same torrent in the other connected clients, only when asked. */
@Composable
internal fun ServerToServerFillControl(
    identity: TorrentIdentity, clientLabel: String, host: String?, generation: Any, current: Boolean, complete: Boolean,
    others: List<ProtocolMoveTarget>, createClient: () -> TorrentClient,
    resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }, isOwnerCurrent: () -> Boolean
) {
    if (complete || others.isEmpty()) return
    val scope = rememberCoroutineScope()
    val owner = listOf(generation, identity, others.map { it.connectionWitness })
    var busy by remember(owner) { mutableStateOf(false) }
    var plans by remember(owner) { mutableStateOf<List<Pair<ProtocolMoveTarget, ServerToServerFill.Plan>>>(emptyList()) }
    var message by remember(owner) { mutableStateOf<String?>(null) }
    var addressOf by remember(owner) { mutableStateOf<String?>(null) }
    var address by remember(owner) { mutableStateOf("") }
    fun run(work: suspend () -> Unit) {
        busy = true
        scope.launch {
            try { work() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) {
                message = tr("common.could_not_be_read_refresh_then_check",
                    "{clientLabel} could not be read. Refresh, then check again.",
                    clientLabel)
            } finally { busy = false }
        }
    }
    fun check() = run {
        message = null
        plans = emptyList()
        val typed = address.takeIf { it.isNotBlank() }
        val typedFor = addressOf
        val found = withContext(Dispatchers.IO) {
            val here = ServerToServerFill.find(createClient(), clientLabel, host, identity)
                ?: return@withContext null
            coroutineScope {
                others.filter { it.ownerCurrent() }.map { other -> async {
                    try {
                        ServerToServerFill.find(other.createOperations().client, other.label, other.host, identity)
                            ?.let {
                                // An address belongs to the one client it was asked for, never to the next candidate.
                                other to ServerToServerFill.plan(here, it, typed?.takeIf { typedFor == other.label || typedFor == clientLabel }, resolve)
                            }
                    } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) {
                        other to ServerToServerFill.Refused(other.label, tr("server_to_server_fill.could_not_be_read",
                            "{otherLabel} could not be read.",
                            other.label))
                    }
                } }.awaitAll().filterNotNull()
            }
        }
        if (!isOwnerCurrent()) return@run
        plans = found.orEmpty()
        addressOf = found.orEmpty().firstNotNullOfOrNull { (it.second as? ServerToServerFill.Refused)?.addressOf } ?: addressOf
        message = when {
            found == null -> tr("server_to_server_fill.did_not_confirm_this_transfer_refresh_then",
                "{clientLabel} did not confirm this transfer. Refresh, then check again.",
                clientLabel)
            found.isEmpty() -> tr("server_to_server_fill.no_other_connected_client_holds_this_torrent",
                "No other connected client holds this torrent.")
            else -> null
        }
    }
    fun send(other: ProtocolMoveTarget, ready: ServerToServerFill.Ready) = run {
        plans = emptyList()
        message = tr("server_to_server_fill.connecting_and", "Connecting {clientLabel} and {otherLabel}…", clientLabel, other.label)
        message = withContext(Dispatchers.IO) {
            ServerToServerFill.send(ready, { isOwnerCurrent() && other.ownerCurrent() }) { has ->
                scope.launch { if (busy) message = tr("server_to_server_fill.has_of",
                    "{clientLabel} has {has} of {receiverTotal}…",
                    clientLabel, Units.bytes(has), Units.bytes(ready.receiverTotal)) }
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(::check, enabled = current && !busy, modifier = Modifier.heightIn(min = 48.dp).testTag(SERVER_FILL_TAG)) {
            Text(tr("server_to_server_fill.get_missing_pieces_from_another_client", "Get missing pieces from another client"))
        }
        plans.forEach { (other, plan) ->
            when (plan) {
                is ServerToServerFill.Ready -> ServerToServerFillReview(plan, current && !busy) { send(other, plan) }
                is ServerToServerFill.Refused -> Text("${plan.donor}: ${plan.reason}", style = MaterialTheme.typography.bodyMedium)
            }
        }
        addressOf?.let { label ->
            OutlinedTextField(address, { address = it.take(253) }, label = { Text(tr("server_to_server_fill.peer_address_of",
                "Peer address of {label}",
                label)) }, singleLine = true,
                supportingText = { Text(tr("server_to_server_fill.enter_the_address_listens_on_then_check",
                    "Enter the address {label} listens on, then check again.",
                    label)) })
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("$SERVER_FILL_TAG.message").semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun ServerToServerFillReview(ready: ServerToServerFill.Ready, enabled: Boolean, send: () -> Unit) {
    val to = ready.receiver.label
    val from = ready.source.label
    val first = ready.dials.first()
    Text(tr("server_to_server_fill.has_of_has_of_chunks_asks_to",
        "{from} has {sourceBytes} of {sourceTotal}. {to} has {receiverBytes} of {receiverTotal}. Chunks asks {askedLabel} to connect " +
        "to {otherLabel} at {address}:{port} ({from2}){getOrNull}. {to} takes only the pieces it lacks and checks each one. The data " +
        "travels between the two clients, not through this device, and uses {from}'s upload. Other peers may also contribute.",
        from, Units.bytes(ready.sourceBytes), Units.bytes(ready.sourceTotal), to, Units.bytes(ready.receiverBytes), Units.bytes(ready.receiverTotal), first.asked.label, first.other.label, first.address, first.port, first.from, (ready.dials.getOrNull(1)?.let { tr("server_to_server_fill.if_nothing_arrives_it_asks_to_connect",
            ". If nothing arrives, it asks {askedLabel} to connect to {address}:{port} instead",
            it.asked.label, it.address, it.port) }.orEmpty())), style = MaterialTheme.typography.bodyMedium)
    OutlinedButton(send, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag("$SERVER_FILL_TAG.confirm")) {
        Text(tr("server_to_server_fill.get_pieces_from", "Get pieces from {from}", from))
    }
}

internal const val SERVER_FILL_TAG = "chunks.fillFromClient"
