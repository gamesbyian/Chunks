package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.engine.deviceCommand
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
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
import io.github.gamesbyian.chunks.engine.LocalConnectedPeer
import io.github.gamesbyian.chunks.engine.LocalPeerAddress
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Exact-address peer blocks for This device (F04.11). Each entry is one literal IP address
 * the person chose from a connected peer, with an expiry or none. It applies to every
 * transfer on this device. Nothing is blocked automatically, by range, by list or by name.
 */
internal interface LocalPeerBlockJournal {
    /** Address → expiry in epoch millis, or [LocalPeerBlockStore.FOREVER]. */
    fun read(): Map<String, Long>
    fun active(now: Long): Map<String, Long> = read().withoutExpiredPeerBlocks(now)
    /** Durable before returning true. */
    fun write(blocks: Map<String, Long>): Boolean
}

private fun Map<String, Long>.withoutExpiredPeerBlocks(now: Long): Map<String, Long> {
    fun active(expiry: Long) = expiry == LocalPeerBlockStore.FOREVER || expiry > now
    return if (values.all(::active)) this else filterValues(::active)
}

internal class LocalPeerBlockStore(context: Context) : LocalPeerBlockJournal {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private data class Decoded(val source: String, val addresses: Map<String, Long>)
    @Volatile private var decoded: Decoded? = null

    override fun read(): Map<String, Long> {
        return try {
            val source = prefs.getString(K_BLOCKS, null) ?: return emptyMap()
            decoded?.takeIf { it.source == source }?.let { return it.addresses }
            val json = JSONObject(source)
            val addresses = json.keys().asSequence().mapNotNull { k ->
                LocalPeerAddress.canonical(k)?.let { it to json.getLong(k) }
            }.toMap()
            decoded = Decoded(source, addresses)
            addresses
        } catch (_: Exception) { emptyMap() }
    }

    override fun write(blocks: Map<String, Long>): Boolean {
        val json = JSONObject(); blocks.forEach { (k, v) -> json.put(k, v) }
        return prefs.edit().putString(K_BLOCKS, json.toString()).commit()
    }

    companion object {
        const val PREFS = "chunks_local_peer_blocks_v1"
        const val FOREVER = 0L
        const val MAX = 500
        private const val K_BLOCKS = "blocks"
    }
}

internal object LocalPeerBlocks {
    sealed interface Result {
        /** Saved and read back from libtorrent's filter. */
        object Applied : Result
        /** Saved, but the running engine did not confirm it; it is applied at the next engine start. */
        object SavedNotConfirmed : Result
        data class Refused(val reason: String) : Result
    }

    const val DAY = 24 * 60 * 60_000L

    /** Reapply only when an entry expired or the engine's filter differs from the saved list. */
    fun refresh(engine: LocalTorrentEngine, store: LocalPeerBlockJournal, now: Long): Unit = synchronized(LocalPeerFilterSettings.updates) {
        val all = store.read()
        val active = all.withoutExpiredPeerBlocks(now)
        if (active !== all) store.write(active)
        if (engine.blockedPeerAddresses() != active.keys) engine.setBlockedPeerAddresses(active.keys)
    }

    fun blockReviewed(engine: LocalTorrentEngine, owner: LocalFolderOwner, store: LocalPeerBlockJournal,
                      address: String, expiresAt: Long, now: Long, current: () -> Boolean): Result = synchronized(LocalPeerFilterSettings.updates) {
        synchronized(engine) {
            if (engine.reviewedPeers(owner)?.any { it.address == address } != true || !current())
                return Result.Refused(tr("local_peer_blocks.this_transfer_or_connection_changed_refresh_the",
                    "This transfer or connection changed. Refresh the peer list before blocking."))
            deviceCommand(TransferActionKind.PEER_BAN, ::recorded) { blockNow(engine, store, address, expiresAt, now) }
        }
    }

    /** Saved first (a block errs on the side of blocking), then applied with readback. */
    fun block(engine: LocalTorrentEngine?, store: LocalPeerBlockJournal, address: String, expiresAt: Long, now: Long): Result =
        deviceCommand(TransferActionKind.PEER_BAN, ::recorded) {
            synchronized(LocalPeerFilterSettings.updates) { blockNow(engine, store, address, expiresAt, now) }
        }

    internal fun recorded(result: Result) = when (result) {
        Result.Applied -> TransferActionResult.VERIFIED
        Result.SavedNotConfirmed -> TransferActionResult.UNCERTAIN
        is Result.Refused -> TransferActionResult.REFUSED
    }

    private fun blockNow(engine: LocalTorrentEngine?, store: LocalPeerBlockJournal, address: String, expiresAt: Long, now: Long): Result {
        val exact = LocalPeerAddress.canonical(address) ?: return Result.Refused(tr("local_peer_blocks.only_one_exact_address_can_be_blocked",
            "Only one exact address can be blocked."))
        val next = store.active(now) + (exact to expiresAt)
        if (next.size > LocalPeerBlockStore.MAX) return Result.Refused(tr("local_peer_blocks.the_block_list_is_full",
            "The block list is full."))
        if (!store.write(next)) return Result.Refused(tr("local_peer_blocks.the_block_could_not_be_saved_so",
            "The block could not be saved, so nothing was blocked."))
        return if (engine != null && engine.setBlockedPeerAddresses(next.keys)) Result.Applied else Result.SavedNotConfirmed
    }

    fun unblock(engine: LocalTorrentEngine?, store: LocalPeerBlockJournal, address: String, now: Long): Result =
        deviceCommand(TransferActionKind.PEER_BAN, ::recorded) {
            synchronized(LocalPeerFilterSettings.updates) { unblockNow(engine, store, address, now) }
        }

    private fun unblockNow(engine: LocalTorrentEngine?, store: LocalPeerBlockJournal, address: String, now: Long): Result {
        val next = store.active(now) - address
        if (!store.write(next)) return Result.Refused(tr("local_peer_blocks.the_change_could_not_be_saved_so",
            "The change could not be saved, so the address is still blocked."))
        return if (engine != null && engine.setBlockedPeerAddresses(next.keys)) Result.Applied else Result.SavedNotConfirmed
    }
}

/** The person-facing operations, so the panel can be tested without a native engine. */
internal interface LocalPeerBlockPort {
    fun connectedPeers(infoHash: String): List<LocalConnectedPeer>?
    fun reviewedPeers(owner: LocalFolderOwner): List<LocalConnectedPeer>? = null
    fun blockReviewed(owner: LocalFolderOwner, address: String, expiresAt: Long, now: Long): LocalPeerBlocks.Result =
        LocalPeerBlocks.Result.Refused(tr("local_peer_blocks.the_transfer_could_not_be_verified", "The transfer could not be verified."))
    /** One request to connect this exact transfer to one exact peer; the message says what the engine then showed. */
    suspend fun addReviewed(owner: LocalFolderOwner, address: String, port: Int): String = tr("local_peer_blocks.the_transfer_could_not_be_verified",
        "The transfer could not be verified.")
    fun blocks(now: Long): Map<String, Long>
    fun block(address: String, expiresAt: Long, now: Long): LocalPeerBlocks.Result
    fun unblock(address: String, now: Long): LocalPeerBlocks.Result
}

internal class EngineLocalPeerBlockPort(private val context: Context) : LocalPeerBlockPort {
    private val store get() = LocalPeerBlockStore(context)
    override fun connectedPeers(infoHash: String) = LocalEngineHolder.current()?.connectedPeers(infoHash)
    override fun reviewedPeers(owner: LocalFolderOwner) = LocalEngineHolder.current()?.let { engine ->
        engine.reviewedPeers(owner)?.takeIf { LocalEngineHolder.current() === engine }
    }
    override fun blockReviewed(owner: LocalFolderOwner, address: String, expiresAt: Long, now: Long): LocalPeerBlocks.Result {
        val engine = LocalEngineHolder.current() ?: return LocalPeerBlocks.Result.Refused(tr("local_peer_blocks.local_engine_unavailable",
            "Local engine unavailable."))
        return LocalPeerBlocks.blockReviewed(engine, owner, store, address, expiresAt, now) {
            LocalEngineHolder.current() === engine
        }
    }
    override suspend fun addReviewed(owner: LocalFolderOwner, address: String, port: Int): String {
        val engine = LocalEngineHolder.current() ?: return tr("local_peer_blocks.local_engine_unavailable", "Local engine unavailable.")
        if (address in blocks(System.currentTimeMillis())) return tr("local_peer_blocks.is_blocked_on_this_device_unblock_it",
            "{address} is blocked on this device. Unblock it first.",
            address)
        return addLocalPeer(engine, owner, address, port) { LocalEngineHolder.current() === engine }
    }
    override fun blocks(now: Long) = store.active(now)
    override fun block(address: String, expiresAt: Long, now: Long) =
        LocalPeerBlocks.block(LocalEngineHolder.current(), store, address, expiresAt, now)
    override fun unblock(address: String, now: Long) = LocalPeerBlocks.unblock(LocalEngineHolder.current(), store, address, now)
}

/** F04.11: one request, then the engine's own fresh peer list decides what is said. */
internal suspend fun addLocalPeer(engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine, owner: LocalFolderOwner,
    address: String, port: Int, waitMs: Long = 1_000, current: () -> Boolean = { true }): String {
    fun connected() = engine.reviewedPeers(owner)?.any { it.address == address && it.port == port }
    if (connected() == true) return tr("local_peer_blocks.chunks_is_already_connected_to_for_this",
        "Chunks is already connected to {address} for this transfer.",
        address)
    when (engine.addReviewedPeer(owner, address, port)) {
        null -> return tr("local_peer_blocks.this_transfer_changed_refresh_it_then_try",
            "This transfer changed. Refresh it, then try again.")
        false -> return tr("common.this_torrent_is_private_so_its_peers",
            "This torrent is private, so its peers may come only from its own tracker.")
        true -> Unit
    }
    repeat(12) {
        kotlinx.coroutines.delay(waitMs)
        if (!current()) return tr("local_peer_blocks.the_local_engine_restarted_so_the_result",
            "The local engine restarted, so the result is not known.")
        if (connected() == true) return tr("local_peer_blocks.chunks_is_connected_to_for_this_transfer",
            "Chunks is connected to {address} for this transfer.",
            address)
    }
    return tr("local_peer_blocks.chunks_tried_but_it_has_not_connected",
        "Chunks tried {address}, but it has not connected. The peer may be offline, unreachable or not have this torrent, or this " +
        "transfer may be paused.",
        address)
}

/**
 * F04.11 in Local Details: connected peers on request, and a confirmed block of one exact
 * address. All reads and writes run off the main thread.
 */
@Composable
internal fun LocalDetailsPeers(
    infoHash: String,
    portFactory: (Context) -> LocalPeerBlockPort = ::EngineLocalPeerBlockPort,
    clock: () -> Long = System::currentTimeMillis,
    reviewed: LocalFolderOwner? = null
) {
    val context = LocalContext.current.applicationContext
    val port = remember(context) { portFactory(context) }
    val scope = rememberCoroutineScope()
    var request by remember(infoHash) { mutableIntStateOf(0) }
    var page by remember(infoHash, request) { mutableIntStateOf(0) }
    var reading by remember(infoHash) { mutableStateOf(false) }
    var peers by remember(infoHash) { mutableStateOf<List<LocalConnectedPeer>?>(null) }
    var blocks by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var confirm by remember(infoHash) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember(infoHash) { mutableStateOf<String?>(null) }
    LaunchedEffect(infoHash, request) {
        if (request == 0) return@LaunchedEffect
        reading = true
        val now = clock()
        val read = withContext(Dispatchers.IO) {
            try {
                val observed = if (reviewed == null) port.connectedPeers(infoHash) else port.reviewedPeers(reviewed)
                observed to port.blocks(now)
            }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null to emptyMap() }
        }
        peers = read.first; blocks = read.second
        // A change's own result stays visible across the re-read that follows it.
        if (read.first == null) message = tr("local_peer_blocks.connected_peers_could_not_be_read_the",
            "Connected peers could not be read. The local engine may not be running.")
        reading = false
    }
    fun change(work: (Long) -> LocalPeerBlocks.Result, done: (LocalPeerBlocks.Result) -> String) {
        busy = true
        scope.launch {
            val now = clock()
            val result = withContext(Dispatchers.IO) {
                try { work(now) }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { LocalPeerBlocks.Result.Refused(tr("common.the_change_could_not_be_made",
                    "The change could not be made.")) }
            }
            val previous = blocks
            blocks = withContext(Dispatchers.IO) {
                try { port.blocks(now) }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { previous }
            }
            message = done(result)
            confirm = null
            busy = false
            request++
        }
    }
    fun add(owner: LocalFolderOwner, address: String, peerPort: Int) {
        busy = true
        scope.launch {
            message = withContext(Dispatchers.IO) {
                try { port.addReviewed(owner, address, peerPort) }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { tr("local_peer_blocks.the_peer_could_not_be_added", "The peer could not be added.") }
            }
            busy = false
            request++
        }
    }
    ReadWhenShown(infoHash) { if (request == 0) request++ }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PartRead(tr("common.connected_peers", "Connected peers"), if (peers == null) tr("common.show_connected_peers", "Show connected peers") else tr("common.show_connected_peers_again",
            "Show connected peers again"), !reading && !busy, ChunksSemantics.DETAILS_LOCAL_PEERS) { message = null; confirm = null; peers = null; request++ }
        if (reading) Text(tr("local_peer_blocks.reading_this_transfers_peers", "Reading this transfer's peers…"), style = MaterialTheme.typography.bodyMedium)
        val current = peers
        if (!reading && current != null) {
            Text(if (current.isEmpty()) tr("local_peer_blocks.no_peers_are_connected_to_this_transfer",
                "No peers are connected to this transfer now.") else
                tr("local_peer_blocks.connections_at_last_refresh_client_names_are",
                    "{currentCount} connections at last refresh. Client names are self-reported.",
                    current.size),
                style = MaterialTheme.typography.bodyMedium)
            if (current.isNotEmpty()) {
                val totals = current.groupingBy { it.socket.label }.eachCount().toSortedMap()
                val ipv6 = current.count { ':' in it.address }
                Text(tr("local_peer_blocks.peer_protocol_flags_at_last_refresh_message",
                    "Peer protocol flags at last refresh. Message Stream Encryption (MSE) is obfuscation. These flags do not verify " +
                    "peer identity or tracker TLS."), style = MaterialTheme.typography.bodySmall)
                val protection = current.groupingBy { it.protection.label }.eachCount().toSortedMap()
                val summary = listOf(totals.entries.joinToString(" · ") { "${it.key} ${it.value}" },
                    "IPv4 ${current.size - ipv6} · IPv6 $ipv6",
                    protection.entries.joinToString(" · ") { "${it.key} ${it.value}" })
                CopyableClientSettingValues(infoHash to request, summary, tr("local_peer_blocks.copy_connection_counts",
                    "Copy connection counts")) {
                    peers === current && !reading && !busy
                }
            }
            val first = page * MAX_SHOWN
            val end = minOf(first + MAX_SHOWN, current.size)
            if (current.size > MAX_SHOWN) {
                Text(tr("local_peer_blocks.connections_of", "Connections {first}–{end} of {currentCount}", first + 1, end, current.size))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ confirm = null; page = (page - 1).coerceAtLeast(0) }, enabled = page > 0 && !busy,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_peer_blocks.previous_peers", "Previous peers")) }
                    OutlinedButton({ confirm = null; page = (page + 1).coerceAtMost(current.lastIndex / MAX_SHOWN) }, enabled = end < current.size && !busy,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_peer_blocks.next_peers", "Next peers")) }
                }
            }
            current.subList(first, end).forEach { peer ->
                Text(tr("local_peer_blocks.chunks_connected_to_it",
                    "{address} · {ifBlank} · {outgoing, select, yes {Chunks connected to it} other {it connected to Chunks}} · ↓ " +
                    "{downBytesPerSecond} ↑ {upBytesPerSecond}",
                    peer.address, peer.client.ifBlank { tr("common.unnamed_client", "unnamed client") }, peer.outgoing, rate(peer.downBytesPerSecond), rate(peer.upBytesPerSecond)),
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("${ChunksSemantics.DETAILS_LOCAL_PEERS}.row"))
                Text(peer.socket.label + if (':' in peer.address) tr("local_peer_blocks.ipv6", " · IPv6") else tr("local_peer_blocks.ipv4", " · IPv4"),
                    style = MaterialTheme.typography.bodySmall)
                Text(peer.protection.label, style = MaterialTheme.typography.bodySmall)
                if (peer.address !in blocks) OutlinedButton(onClick = { confirm = peer.address; message = null }, enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("${ChunksSemantics.DETAILS_LOCAL_PEERS}.block")) {
                    Text(tr("local_peer_blocks.block", "Block {address}…", peer.address))
                }
                if (confirm == peer.address) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(tr("local_peer_blocks.block_chunks_will_disconnect_it_and_refuse",
                        "Block {address}? Chunks will disconnect it and refuse connections to and from this exact address for every " +
                        "transfer on this device. Other addresses, including others on the same network, are not affected.",
                        peer.address), style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { heading() })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("For 1 day" to LocalPeerBlocks.DAY, "For 7 days" to 7 * LocalPeerBlocks.DAY,
                            tr("local_peer_blocks.until_i_unblock_it", "Until I unblock it") to LocalPeerBlockStore.FOREVER).forEach { (label, span) ->
                            OutlinedButton(onClick = {
                                change({ now ->
                                    val until = if (span == 0L) 0L else now + span
                                    if (reviewed == null) port.block(peer.address, until, now)
                                    else port.blockReviewed(reviewed, peer.address, until, now)
                                }) { r -> when (r) {
                                    LocalPeerBlocks.Result.Applied -> tr("local_peer_blocks.is_blocked",
                                        "{address} is blocked.",
                                        peer.address)
                                    LocalPeerBlocks.Result.SavedNotConfirmed -> tr("local_peer_blocks.was_saved_as_blocked_but_the_engine",
                                        "{address} was saved as blocked, but the engine did not confirm it. It is applied the next " +
                                        "time the engine starts.",
                                        peer.address)
                                    is LocalPeerBlocks.Result.Refused -> r.reason
                                } }
                            }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)
                                .testTag("${ChunksSemantics.DETAILS_LOCAL_PEERS}.confirm")) { Text(label) }
                        }
                        OutlinedButton(onClick = { confirm = null }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(tr("common.cancel", "Cancel"))
                        }
                    }
                }
            }
        }
        if (!reading && peers != null && blocks.isNotEmpty()) {
            Text(tr("local_peer_blocks.blocked_on_this_device", "Blocked on this device ({blocksCount})", blocks.size), style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() })
            blocks.entries.sortedBy { it.key }.forEach { (address, expires) ->
                Text(address + if (expires == LocalPeerBlockStore.FOREVER) tr("local_peer_blocks.until_you_unblock_it",
                    " · until you unblock it") else
                    tr("local_peer_blocks.until",
                        " · until {mediumFormat}",
                        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(expires))),
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = {
                    change({ now -> port.unblock(address, now) }) { r -> when (r) {
                        LocalPeerBlocks.Result.Applied -> tr("local_peer_blocks.is_no_longer_blocked",
                            "{address} is no longer blocked.",
                            address)
                        LocalPeerBlocks.Result.SavedNotConfirmed -> tr("local_peer_blocks.was_removed_from_the_list_but_the",
                            "{address} was removed from the list, but the engine did not confirm it. It stays blocked until the " +
                            "engine restarts.",
                            address)
                        is LocalPeerBlocks.Result.Refused -> r.reason
                    } }
                }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)
                    .testTag("${ChunksSemantics.DETAILS_LOCAL_PEERS}.unblock")) { Text(tr("local_peer_blocks.unblock",
                        "Unblock {address}",
                        address)) }
            }
        }
        if (!reading && peers != null && reviewed != null)
            ExactPeerAdd("Chunks", ChunksSemantics.DETAILS_LOCAL_PEERS, !busy) { address, peerPort -> add(reviewed, address, peerPort) }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("${ChunksSemantics.DETAILS_LOCAL_PEERS}.message")) }
    }
}

private const val MAX_SHOWN = 50

private fun rate(bytesPerSecond: Int): String = when {
    bytesPerSecond < 1024 -> "$bytesPerSecond B/s"
    bytesPerSecond < 1024 * 1024 -> "${bytesPerSecond / 1024} KiB/s"
    else -> String.format(java.util.Locale.ROOT, "%.1f MiB/s", bytesPerSecond / 1048576.0)
}

/** Never route a BEP 52 observation to the v1-only read. A block remains a separately
 * confirmed, device-wide address choice independent of the source transfer. */
@Composable
internal fun VerifiedLocalPeers(expected: UnifiedTransferObservation) {
    val token = expected.localRegistration?.takeIf { it.isNotBlank() } ?: return
    val place = expected.reportedSaveFolder?.takeIf { it.isNotBlank() } ?: return
    if (expected.localIdentityUnresolved || expected.metadataPending == true ||
        expected.key.environment != io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL) return
    val owner = LocalFolderOwner(expected.key.identity, token, place)
    androidx.compose.runtime.key(owner) {
        LocalDetailsPeers(expected.key.storedIdentity(), reviewed = owner)
    }
}
