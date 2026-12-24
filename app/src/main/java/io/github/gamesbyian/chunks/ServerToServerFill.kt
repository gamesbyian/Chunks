package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import io.github.gamesbyian.chunks.model.ServerToLocalCopy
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
        val lacking = receiver.transfer() ?: return refused("${receiver.label} no longer lists this transfer.")
        val holding = source.transfer() ?: return refused("${source.label} no longer lists this transfer.")
        val held = lacking.completedBytes
        val wanted = lacking.totalBytes
        if (held == null || wanted == null || wanted <= 0) return refused("${receiver.label} did not report how much of this transfer it has.")
        if (held >= wanted) return refused("${receiver.label} already has everything it asked for.")
        val offered = holding.completedBytes
        val total = holding.totalBytes
        if (offered == null || total == null || total <= 0) return refused("${source.label} did not report how much of this transfer it has.")
        if (offered <= 0) return refused("${source.label} has none of this transfer yet.")
        if (!lacking.running) return refused("${receiver.label} is not running this torrent, so it cannot receive. Start it there first.")
        if (!holding.running) return refused("${source.label} is not running this torrent, so it cannot send. Start it there first.")
        when (private(receiver, source)) {
            true -> return refused("This is a private torrent. Its peers may come only from its own tracker.")
            null -> return refused("Neither ${receiver.label} nor ${source.label} said whether this torrent is private, so nothing was sent.")
            false -> Unit
        }
        if (!receiver.client.supportsPeerAdd && !source.client.supportsPeerAdd)
            return refused("Neither ${receiver.label} nor ${source.label} takes a peer address from Chunks. Copy the files " +
                "from ${source.label} to this device, then send this device's pieces.")
        var problem: Refused? = null
        // The receiver asks first. The other way round can still work when only the receiver is reachable.
        val dials = listOf(receiver to source, source to receiver).filter { it.first.client.supportsPeerAdd }.mapNotNull { (asked, other) ->
            fun drop(reason: String, address: Boolean) {
                if (problem == null) problem = refused(reason, other.label.takeIf { address })
            }
            val listener = other.listener()
            if (listener == null) { drop("${other.label} did not report one exact BitTorrent listening port.", false); return@mapNotNull null }
            // An address the person entered belongs to the first client asked for one.
            val at = ServerToLocalCopy.peerAddress(listener, resolve, entered.takeIf { asked === receiver || !receiver.client.supportsPeerAdd })
            when (at) {
                is ServerToLocalCopy.PeerAddress.Refused -> { drop(at.reason, at.addressProblem); null }
                is ServerToLocalCopy.PeerAddress.At -> if (resolve(at.literal).any { it.isLoopbackAddress } && asked.listener()?.rpcHost !in LOOPBACK) {
                    drop("${other.label}'s address is only reachable on its own machine. Enter the address ${asked.label} can reach it at.", true)
                    null
                } else Dial(asked, other, at.literal, listener.listenPort.toInt(), at.source.label)
            }
        }
        if (dials.isEmpty()) return problem ?: refused("Chunks could not find an address for ${source.label}.")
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
            if (!stillCurrent()) return if (asked == 0) "A client changed. Check again." else "Stopped. ${to.label} has ${Units.bytes(best)}."
            // Read again right before the request: a private answer or a missing job must stop it.
            if (private(to, from) != false || to.transfer() == null || from.transfer() == null)
                return "This transfer changed on a client. Check again before continuing."
            if (!stillCurrent()) return "A client changed. Check again."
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
                    return "${to.label} now has everything it asked for: ${Units.bytes(wanted)}, checked by ${to.label} itself."
                if (has != null && has > best) { best = has; idle = 0; onProgress(best) } else idle++
                if (!stillCurrent()) return "Stopped watching. ${to.label} has ${Units.bytes(best)}. A connection already made can continue."
            }
            // Gaining something shows the two are connected. Asking the other way would not add pieces.
            if (best > plan.receiverBytes) break
        }
        if (asked == 0) return "No client took the peer address. Nothing changed."
        val gained = best - plan.receiverBytes
        return if (gained > 0) "${to.label} gained ${Units.bytes(gained)} and then stopped gaining. It has ${Units.bytes(best)} of " +
            "${Units.bytes(plan.receiverTotal)}. ${from.label} may not hold the rest."
        else "${to.label} gained nothing from ${from.label}. It may already hold every piece ${from.label} has, or neither " +
            "client can reach the other's peer port."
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
                message = "$clientLabel could not be read. Refresh, then check again."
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
                        other to ServerToServerFill.Refused(other.label, "${other.label} could not be read.")
                    }
                } }.awaitAll().filterNotNull()
            }
        }
        if (!isOwnerCurrent()) return@run
        plans = found.orEmpty()
        addressOf = found.orEmpty().firstNotNullOfOrNull { (it.second as? ServerToServerFill.Refused)?.addressOf } ?: addressOf
        message = when {
            found == null -> "$clientLabel did not confirm this transfer. Refresh, then check again."
            found.isEmpty() -> "No other connected client holds this torrent."
            else -> null
        }
    }
    fun send(other: ProtocolMoveTarget, ready: ServerToServerFill.Ready) = run {
        plans = emptyList()
        message = "Connecting $clientLabel and ${other.label}…"
        message = withContext(Dispatchers.IO) {
            ServerToServerFill.send(ready, { isOwnerCurrent() && other.ownerCurrent() }) { has ->
                scope.launch { if (busy) message = "$clientLabel has ${Units.bytes(has)} of ${Units.bytes(ready.receiverTotal)}…" }
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(::check, enabled = current && !busy, modifier = Modifier.heightIn(min = 48.dp).testTag(SERVER_FILL_TAG)) {
            Text("Get missing pieces from another client")
        }
        plans.forEach { (other, plan) ->
            when (plan) {
                is ServerToServerFill.Ready -> ServerToServerFillReview(plan, current && !busy) { send(other, plan) }
                is ServerToServerFill.Refused -> Text("${plan.donor}: ${plan.reason}", style = MaterialTheme.typography.bodyMedium)
            }
        }
        addressOf?.let { label ->
            OutlinedTextField(address, { address = it.take(253) }, label = { Text("Peer address of $label") }, singleLine = true,
                supportingText = { Text("Enter the address $label listens on, then check again.") })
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
    Text("$from has ${Units.bytes(ready.sourceBytes)} of ${Units.bytes(ready.sourceTotal)}. $to has " +
        "${Units.bytes(ready.receiverBytes)} of ${Units.bytes(ready.receiverTotal)}. Chunks asks ${first.asked.label} to connect to " +
        "${first.other.label} at ${first.address}:${first.port} (${first.from})" +
        (ready.dials.getOrNull(1)?.let { ". If nothing arrives, it asks ${it.asked.label} to connect to ${it.address}:${it.port} instead" }.orEmpty()) +
        ". $to takes only the pieces it lacks and checks each one. The data travels between the two clients, not through " +
        "this device, and uses $from's upload. Other peers may also contribute.", style = MaterialTheme.typography.bodyMedium)
    OutlinedButton(send, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag("$SERVER_FILL_TAG.confirm")) {
        Text("Get pieces from $from")
    }
}

internal const val SERVER_FILL_TAG = "chunks.fillFromClient"
