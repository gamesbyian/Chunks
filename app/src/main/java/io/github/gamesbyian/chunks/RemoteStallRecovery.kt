package io.github.gamesbyian.chunks

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionRule
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.RpcFault
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.rpc.asClientTorrent
import io.github.gamesbyian.chunks.rpc.lifecycleState
import io.github.gamesbyian.chunks.rpc.stoppedByError
import io.github.gamesbyian.chunks.rpc.receiptHash
import io.github.gamesbyian.chunks.rpc.recordedRule
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** What the person allowed Chunks to do to one stalled remote download, and how often. */
internal enum class RemoteStallAction(private val labelMessage: Message, val runs: Int, private val explanationMessage: Message, private val doneMessage: Message) {
    ANNOUNCE(message("common.ask_trackers_for_peers", "Ask trackers for peers"), 3, message("remote_stall_recovery.asks_the_remote_client_to_contact_its",
        "Asks the remote client to contact its trackers again, up to 3 times, waiting longer after each time. Also used for a magnet " +
        "that is still looking for metadata."), message("common.trackers_asked_for_peers",
            "Trackers asked for peers")),
    STOP(message("remote_stall_recovery.stop_once", "Stop once"), 1, message("remote_stall_recovery.stops_it_on_the_remote_client_so",
        "Stops it on the remote client, so another download can use its place. Start it again yourself."),
        message("remote_stall_recovery.stop_confirmed", "Stop confirmed")),
    RESTART(message("remote_stall_recovery.start_again_after_an_error", "Start again after an error"), 3, message("remote_stall_recovery.if_the_remote_client_stops_this_download",
        "If the remote client stops this download because of an error, such as a full or disconnected disk, starts it again after 10 " +
        "minutes, up to 3 times, waiting longer after each time. It never starts a download that you stopped, or one whose files " +
        "qBittorrent reports missing."), message("remote_stall_recovery.started_again",
            "Started again"));
    val label: String get() = labelMessage.text
    val explanation: String get() = explanationMessage.text
    val done: String get() = doneMessage.text

    /** What this client needs besides, before the person agrees. */
    fun conditionOn(client: TorrentClient) = when {
        client.kind != TorrentClientKind.BIGLYBT -> ""
        this == STOP -> tr("remote_stall_recovery.biglybt_can_then_start_a_waiting_one", " BiglyBT can then start a waiting one.")
        this == RESTART -> tr("remote_stall_recovery.chunks_starts_it_again_only_while_no",
            " Chunks starts it again only while no other transfer runs in BiglyBT, so it takes no other transfer's place.")
        else -> ""
    }

    fun offeredBy(client: TorrentClient) = when (this) {
        ANNOUNCE -> client.supportsAnnounce
        STOP -> true
        // aria2 does not stop a job in a way that a plain Start retries. rTorrent does after a file check that could not finish.
        RESTART -> client !is QBittorrentReportedClient && client.kind in
            setOf(TorrentClientKind.TRANSMISSION, TorrentClientKind.QBITTORRENT, TorrentClientKind.DELUGE, TorrentClientKind.RTORRENT,
                TorrentClientKind.BIGLYBT)
    }
}

/**
 * O035/O044 for one download on one exact saved client. Consent and used runs are saved. While Chunks is open the evidence
 * of a stall is not, so after a restart it observes a whole new window before it acts. Background checks compare two reads.
 */
internal data class RemoteStallWatch(
    val profileId: String,
    /** The saved server and account at consent ([io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding]). */
    val binding: String,
    val hash: String, val action: RemoteStallAction,
    val runs: Int = 0, val actedAt: Long = 0, val state: State = State.WATCHING,
    /** The person also allowed this in background checks, which the client's own background automation must allow too. */
    val background: Boolean = false,
    /** Both digests of a v2 or hybrid job, whose [hash] is only the short name its client lists it by. */
    val full: String? = null,
    val consent: UUID? = null
) {
    enum class State { WATCHING, SENDING, DONE, REFUSED, UNCONFIRMED }
    init {
        require(profileId.isNotBlank() && binding.isNotBlank() && hash.matches(HASH) && runs in 0..action.runs && actedAt >= 0)
        require((runs == 0) == (actedAt == 0L))
    }
    val finished get() = state != State.WATCHING

    /** 20, 40 and 80 minutes after each run. */
    val readyAt: Long get() = if (runs == 0) 0 else actedAt + (RemoteStallRecovery.COOLDOWN_MS shl (runs - 1))

    private companion object { val HASH = Regex("[0-9a-f]{40}") }
}

internal class RemoteStallStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("chunks_remote_stall_v1", Context.MODE_PRIVATE)

    /** Null when the saved watches cannot be read: then none may act. */
    fun read(): List<RemoteStallWatch>? = synchronized(LOCK) {
        try {
            val array = JSONArray(prefs.getString(K_WATCHES, null) ?: return@synchronized emptyList())
            require(array.length() <= MAX)
            List(array.length()) { decode(array.getJSONObject(it)) }.also { watches ->
                require(watches.distinctBy { it.profileId to it.hash }.size == watches.size)
                val tokens = watches.mapNotNull { it.consent }
                require(tokens.toSet().size == tokens.size)
            }
        } catch (_: Exception) { null }
    }

    fun find(profileId: String, hash: String) = read()?.singleOrNull { it.profileId == profileId && it.hash == hash.lowercase() }

    /** A finished watch may be started again only after its last cooldown, so re-arming cannot defeat the limit. */
    fun arm(watch: RemoteStallWatch, now: Long): Boolean = change { rows ->
        val old = rows.singleOrNull { it.profileId == watch.profileId && it.hash == watch.hash }
        if (old != null && (!old.finished || old.binding == watch.binding && now < old.readyAt) ||
            old == null && rows.count { !it.finished } >= MAX) null
        else rows.filterNot { it === old }.let { kept ->
            val oldest = if (kept.size < MAX) null else kept.filter { it.finished }.minByOrNull { it.actedAt }
            kept.filterNot { it === oldest }
        } + watch.copy(consent = UUID.randomUUID())
    }

    fun replace(expected: RemoteStallWatch, next: RemoteStallWatch): Boolean = change { rows ->
        if (rows.none { it == expected }) null else rows.map { if (it == expected) next else it }
    }

    /** Stops watching. A run that was already sent keeps its record, so its wait still counts. */
    fun cancel(watch: RemoteStallWatch): Boolean = change { rows ->
        if (rows.none { it == watch } || watch.finished) null
        else if (watch.runs == 0) rows - watch else rows.map { if (it == watch) watch.copy(state = RemoteStallWatch.State.DONE) else it }
    }

    /** What the last background check saw of a watched download. An unreadable record only starts a new window. */
    fun backgroundEvidence(watch: RemoteStallWatch): RemoteStallRecovery.Evidence? = synchronized(LOCK) {
        try {
            seen().optJSONObject(key(watch))?.let { o ->
                fun size(name: String) = if (o.has(name)) o.getLong(name) else null
                RemoteStallRecovery.Evidence(RemoteStallRecovery.Progress(ClientRunState.valueOf(o.getString("s")), size("d"), size("t")),
                    o.getLong("since"), o.getLong("last"))
            }
        } catch (_: Exception) { null }
    }

    /** Null forgets it. Records of watches that ended go with the next write. */
    fun keepBackgroundEvidence(watch: RemoteStallWatch, evidence: RemoteStallRecovery.Evidence?): Unit = synchronized(LOCK) {
        val old = seen()
        val live = read()?.filter { !it.finished && it.background } ?: return@synchronized
        val watchKey = key(watch)
        val progress = evidence?.progress.takeIf { watch in live }
        if (progress == null && !old.has(watchKey)) return@synchronized
        val next = JSONObject()
        for (record in live) {
            val entry = key(record)
            if (entry != watchKey) old.optJSONObject(entry)?.let { next.put(entry, it) }
        }
        if (progress != null && evidence != null) next.put(watchKey, JSONObject().put("s", progress.state.name).put("since", evidence.since)
            .put("last", evidence.last).apply { progress.done?.let { put("d", it) }; progress.total?.let { put("t", it) } })
        prefs.edit().putString(K_SEEN, next.toString()).commit()
    }

    private fun seen() = try { JSONObject(prefs.getString(K_SEEN, null) ?: "{}") } catch (_: Exception) { JSONObject() }
    // The prior schema can retain its consent, but its unscoped clock evidence starts fresh.
    private fun key(watch: RemoteStallWatch) = watch.consent?.toString() ?: "legacy:${watch.profileId} ${watch.hash}"

    fun forget(watch: RemoteStallWatch): Boolean = change { rows -> (rows - watch).takeIf { it.size != rows.size } }

    private fun change(edit: (List<RemoteStallWatch>) -> List<RemoteStallWatch>?): Boolean = synchronized(LOCK) {
        val next = edit(read() ?: return@synchronized false) ?: return@synchronized false
        val before = prefs.getString(K_WATCHES, null)
        val saved = try {
            prefs.edit().putString(K_WATCHES, JSONArray().apply { next.forEach { put(encode(it)) } }.toString()).commit()
        } catch (_: RuntimeException) { false }
        if (!saved) prefs.edit().putString(K_WATCHES, before).commit()
        revision.value++
        saved
    }

    companion object {
        private val LOCK = Any()
        private const val K_WATCHES = "watches"
        private const val K_SEEN = "background_seen"
        const val MAX = 64
        val revision = MutableStateFlow(0L)

        private fun encode(w: RemoteStallWatch) = JSONObject().put("p", w.profileId).put("b", w.binding).put("h", w.hash)
            .put("a", w.action.name).put("n", w.runs).put("t", w.actedAt).put("s", w.state.name).put("g", w.background).putOpt("f", w.full).putOpt("c", w.consent?.toString())

        private fun decode(o: JSONObject) = RemoteStallWatch(o.getString("p"), o.getString("b"), o.getString("h"),
            RemoteStallAction.valueOf(o.getString("a")), o.getInt("n"), o.getLong("t"), RemoteStallWatch.State.valueOf(o.getString("s")),
            o.optBoolean("g"), o.opt("f") as? String,
            if (o.has("c")) UUID.fromString(o.get("c") as String) else null)
    }
}

internal object RemoteStallRecovery {
    const val WINDOW_MS = 10 * 60_000L
    const val COOLDOWN_MS = 20 * 60_000L
    /** The policy loop reads about every 30 seconds. A longer gap proves nothing about the time between. */
    const val MAX_GAP_MS = 2 * 60_000L
    /**
     * Background checks run about every half hour, and Android may delay them. An unchanged completed size at both ends
     * still shows that nothing was received between them.
     */
    const val MAX_BACKGROUND_GAP_MS = 2 * 60 * 60_000L

    internal data class Progress(val state: ClientRunState, val done: Long?, val total: Long?)
    data class Evidence internal constructor(internal val progress: Progress?, val since: Long, val last: Long)

    private data class LiveEvidence(val watch: RemoteStallWatch, val reading: Evidence)

    private val seen = ConcurrentHashMap<Pair<String, String>, LiveEvidence>()
    fun evidence(watch: RemoteStallWatch): Evidence? =
        seen[watch.profileId to watch.hash]?.takeIf { it.watch == watch }?.reading?.takeIf { it.progress != null }

    /** Null unless the client itself shows a running download that receives nothing or, for [RemoteStallAction.RESTART], an error. */
    private fun stalled(row: ClientTorrent, action: RemoteStallAction): Progress? {
        if (action == RemoteStallAction.RESTART) return if (!row.stoppedByError || row.reportedBep52 != null) null
            else Progress(ClientRunState.ERROR, row.completedBytes, row.totalBytes)
        if ((row.downloadBytesPerSecond ?: return null) != 0L) return null
        val done = row.completedBytes
        val total = row.totalBytes
        return when (row.runState) {
            ClientRunState.DOWNLOADING -> if (done == null || total == null || done !in 0 until total) null
                else Progress(row.runState, done, total)
            ClientRunState.METADATA -> if (action == RemoteStallAction.ANNOUNCE) Progress(row.runState, null, null) else null
            else -> null
        }
    }

    /**
     * One pass for one exact saved client; it reads nothing unless a download there is being watched.
     * [background] judges only the watches allowed there, from what the previous checks saved.
     * True when a command was sent, or may have been. [reserve] keeps other commands for this transfer away meanwhile.
     */
    suspend fun tick(
        context: Context, profileId: String, binding: String, ownerCurrent: () -> Boolean,
        store: RemoteStallStore = RemoteStallStore(context),
        receipts: ProtocolOperationReceiptOwner = ProtocolOperationReceipts.owner,
        elapsed: () -> Long = SystemClock::elapsedRealtime, clock: () -> Long = System::currentTimeMillis,
        reserve: (String) -> AutoCloseable? = { receipts.reservePolicy(profileId, it, ProtocolOperationKind.STALL_RECOVERY) },
        background: Boolean = false,
        operations: () -> ClientOperations
    ): Boolean = withContext(Dispatchers.IO + RemoteWriteOwnerFence(ownerCurrent) + TransferActionRule(TransferActionOrigin.STALL)) {
        val watches = store.read().orEmpty().filter { it.profileId == profileId && !it.finished && (it.background || !background) }
        if (watches.isEmpty() || !ownerCurrent()) return@withContext false
        var sent = false
        ProtocolOperationReceipts.install(context)
        val ops = operations()
        val watched = watches.mapTo(HashSet()) { it.hash }
        val rows = HashMap<String, ClientTorrent?>()
        for (row in ops.client.torrents()) {
            val hash = row.hash.lowercase()
            if (hash in watched) rows[hash] = if (hash in rows) null else row
        }
        // The time since boot means nothing to a check that may run in another process or after a restart.
        val now = if (background) clock() else elapsed()
        val maximumGap = if (background) MAX_BACKGROUND_GAP_MS else MAX_GAP_MS
        for (watch in watches) {
            if (!ownerCurrent()) return@withContext sent
            val key = profileId to watch.hash
            val row = rows[watch.hash]
            if (row == null && watch.hash in rows) {
                seen.remove(key)
                if (background) store.keepBackgroundEvidence(watch, null)
                continue
            }
            // Another account, or a job that is gone or finished: this consent no longer has a subject.
            if (watch.binding != binding || row == null ||
                row.reportedBep52?.identity?.storedIdentity() != watch.full ||
                row.totalBytes?.let { it > 0 && row.completedBytes == it } == true) {
                seen.remove(key)
                store.forget(watch)
                continue
            }
            val progress = stalled(row, watch.action)
            val before = if (background) store.backgroundEvidence(watch)
                else seen[key]?.takeIf { it.watch == watch }?.reading
            val since = if (before == null || before.progress != progress || now - before.last !in 0..maximumGap) now else before.since
            val observed = Evidence(progress, since, now)
            if (background) store.keepBackgroundEvidence(watch, observed) else seen[key] = LiveEvidence(watch, observed)
            if (progress == null || now - since < WINDOW_MS || clock() < watch.readyAt) continue
            val job = row.reportedBep52
            val exact = if (job == null) ops else ClientOperations(QBittorrentReportedClient(ops.client as? QBittorrentClient ?: continue, job))
            val lease = reserve(job?.receiptHash ?: watch.hash) ?: continue
            if (lease.use { act(store, exact, watch, progress, ownerCurrent, elapsed, clock) }) sent = true
            seen.remove(key)
            store.keepBackgroundEvidence(watch, null)
        }
        sent
    }

    private suspend fun act(store: RemoteStallStore, ops: ClientOperations, watch: RemoteStallWatch, progress: Progress,
                            ownerCurrent: () -> Boolean, elapsed: () -> Long, clock: () -> Long): Boolean {
        val fresh = ops.client.torrent(watch.hash) ?: return false
        if (stalled(fresh, watch.action) != progress || !ownerCurrent()) return false
        // Saved before anything is sent: a lost reply or a stopped app spends this run instead of repeating it.
        val sending = watch.copy(runs = watch.runs + 1, actedAt = clock().coerceAtLeast(1), state = RemoteStallWatch.State.SENDING)
        if (!store.replace(watch, sending)) return false
        val state = try {
            when (watch.action) {
                RemoteStallAction.ANNOUNCE -> when (RemoteAnnounce.ask(ops.client, watch.profileId, watch.hash, ownerCurrent,
                    fresh.reportedBep52?.receiptHash ?: watch.hash, elapsed)) {
                    RemoteAnnounce.Result.Accepted -> RemoteStallWatch.State.DONE
                    // Nothing was sent, so the run is not spent.
                    is RemoteAnnounce.Result.TooSoon, RemoteAnnounce.Result.Stopped -> null
                    is RemoteAnnounce.Result.Refused -> RemoteStallWatch.State.REFUSED
                    RemoteAnnounce.Result.Uncertain -> RemoteStallWatch.State.UNCONFIRMED
                }
                RemoteStallAction.STOP, RemoteStallAction.RESTART -> when (recordedRule(watch.profileId, watch.hash,
                    if (watch.action == RemoteStallAction.STOP) TransferActionKind.STOP else TransferActionKind.START,
                    TransferActionOrigin.STALL) { ops.setStarted(watch.hash, watch.action == RemoteStallAction.RESTART) }) {
                    is ClientOperationOutcome.Verified -> RemoteStallWatch.State.DONE
                    is ClientOperationOutcome.Refused -> RemoteStallWatch.State.REFUSED
                    // A disk that is still full stops it again at once, and a full queue holds it. Both were read back.
                    else -> if (watch.action == RemoteStallAction.RESTART && ops.client.torrent(watch.hash)?.let {
                            it.stoppedByError || it.runState in setOf(ClientRunState.QUEUED, ClientRunState.CHECKING, ClientRunState.METADATA)
                        } == true) RemoteStallWatch.State.DONE else RemoteStallWatch.State.UNCONFIRMED
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { RemoteStallWatch.State.UNCONFIRMED }
        store.replace(sending, when {
            state == null -> watch
            state == RemoteStallWatch.State.DONE && sending.runs < watch.action.runs -> sending.copy(state = RemoteStallWatch.State.WATCHING)
            else -> sending.copy(state = state)
        })
        return state != null
    }
}

internal fun remoteStallStatus(watch: RemoteStallWatch?, evidence: RemoteStallRecovery.Evidence?, now: Long): String {
    if (watch == null) return tr("common.off", "Off")
    val used = if (watch.action.runs > 1 && watch.runs > 0) tr("common.used_of_times",
        " Used {runs} of {runs2} times.",
        watch.runs, watch.action.runs) else ""
    return when (watch.state) {
        RemoteStallWatch.State.SENDING, RemoteStallWatch.State.UNCONFIRMED ->
            tr("remote_stall_recovery.was_sent_but_not_confirmed_check_the",
                "{actionLabel} was sent but not confirmed. Check the transfer. Nothing is sent again.{used}",
                watch.action.label, used)
        RemoteStallWatch.State.REFUSED -> tr("remote_stall_recovery.was_refused",
            "{actionLabel} was refused.{used}",
            watch.action.label, used)
        RemoteStallWatch.State.DONE -> tr("remote_stall_recovery.no_longer_watching",
            "{done}. No longer watching.{used}",
            watch.action.done, used)
        RemoteStallWatch.State.WATCHING -> when {
            now < watch.readyAt -> tr("common.watching_again_in_minutes",
                "{done}. Watching again in {readyAt} minutes.{used}",
                watch.action.done, (watch.readyAt - now + 59_999) / 60_000, used)
            watch.action == RemoteStallAction.RESTART -> if (evidence == null) tr("remote_stall_recovery.watching_for_an_error",
                "Watching for an error.{used}",
                used)
                else tr("remote_stall_recovery.watching_stopped_by_an_error_for_minutes",
                    "Watching. Stopped by an error for {evidenceLast} minutes.{used}",
                    (evidence.last - evidence.since) / 60_000, used)
            evidence == null -> tr("common.watching_waiting_for_a_download_without_progress",
                "Watching. Waiting for a download without progress.{used}",
                used)
            else -> tr("remote_stall_recovery.watching_no_progress_for_minutes",
                "Watching. No progress for {evidenceLast} minutes.{used}",
                (evidence.last - evidence.since) / 60_000, used)
        }
    }
}

/**
 * The rTorrent rows a stall watch judges. rTorrent's list keeps "started" for a job that is paused or being checked, so
 * the exact read before a command also needs the job active and not hashing; otherwise its state is unknown.
 */
internal class RTorrentStallClient(private val remote: RTorrentRemote,
                                   private val adapter: RTorrentClientAdapter = RTorrentClientAdapter(remote)) : TorrentClient by adapter {
    override suspend fun torrents() = remote.listCompleteSessionTransfers(withMetadata = true).map(adapter::torrentOf)

    override suspend fun torrent(hash: String): ClientTorrent? {
        val row = adapter.torrent(hash) ?: return null
        if (row.runState.started != true || row.runState == ClientRunState.SEEDING) return row
        val metadata = remote.readMetadataPending(row.hash)
        val failed = try { remote.call("d.hashing_failed", listOf(row.hash)) == 1L } catch (_: RpcFault) { false }
        val working = remote.readActivity(row.hash).active == true && remote.call("d.hashing", listOf(row.hash)) == 0L
        return when {
            // The exact row has no such flag; the list that starts the ten minutes does.
            failed -> row.copy(runState = ClientRunState.ERROR, stoppedByError = true)
            !working || metadata == null -> row.copy(runState = ClientRunState.UNKNOWN)
            metadata -> row.copy(runState = ClientRunState.METADATA, totalBytes = null, completedBytes = null)
            else -> row
        }
    }

    companion object {
        /** The saved rTorrent client with this exact address and account. Its ID already names both. */
        fun saved(context: Context, id: String): TimedSwitchTarget? =
            RememberedRemoteProfileRoster(context).list().singleOrNull { it.id == id }?.let { TimedSwitchTarget(it.id, it.id) }

        fun idOf(remote: RTorrentRemote): String? = EnvironmentSnapshots.serverIdOfAliasScope(remote.addAccountScope())?.value
    }
}

/** One v2 or hybrid job, read, announced and stopped only while qBittorrent still reports this complete registration. */
internal class QBittorrentReportedClient(private val client: QBittorrentClient,
                                         private val registration: QBittorrentReportedIdentity) : TorrentClient by client {
    val storedIdentity: String get() = registration.identity.storedIdentity()

    override suspend fun torrent(hash: String): ClientTorrent? =
        if (hash == registration.locator) client.reportedTransfer(registration) else null

    override suspend fun reannounce(hash: String) {
        if (torrent(hash) == null) throw ClientRefusedException(tr("common.the_qbittorrent_registration_changed",
            "The qBittorrent registration changed"))
        client.reannounce(registration.locator)
    }

    /** The same verified Stop as in its details. The shared workflow then reads the result back again. */
    override suspend fun setStarted(hash: String, started: Boolean) {
        if (started || hash != registration.locator) throw ClientRefusedException(tr("remote_stall_recovery.only_stop_is_available_here",
            "Only Stop is available here"))
        when (val done = withContext(ClientOperationWriteBoundary {}) { client.setReportedStarted(registration, start = false) }) {
            is ClientOperationOutcome.Verified -> Unit
            is ClientOperationOutcome.Refused -> throw ClientRefusedException(done.reason)
            is ClientOperationOutcome.Pending -> throw io.github.gamesbyian.chunks.rpc.ClientPostWritePendingException(done.reason)
            is ClientOperationOutcome.Uncertain -> throw java.io.IOException(done.reason)
        }
    }
}

/**
 * The aria2 rows a stall watch judges. aria2 has no announce command, so only Stop is offered. Each exact read binds the
 * job's own registration again; the stop is sent to that registration only.
 */
internal class AriaStallClient(private val inspect: suspend () -> Aria2Rpc.RegistrationRead?) : TorrentClient by
    io.github.gamesbyian.chunks.media.InventoryReadClient(TorrentClientKind.ARIA2, read = { emptyList() }) {
    private var bound: Pair<String, TorrentClient>? = null
    private suspend fun registration() =
        inspect() ?: throw java.io.IOException(tr("remote_stall_recovery.the_aria2_jobs_could_not_be_read",
            "The aria2 jobs could not be read"))

    override suspend fun torrents() = registration().snapshot.torrents.filter { !it.metadataPending }.map { it.asClientTorrent() }

    override suspend fun torrent(hash: String): ClientTorrent? {
        bound?.takeIf { it.first == hash }?.let { return it.second.torrent(hash) }
        val read = registration()
        val row = read.snapshot.torrents.singleOrNull { it.infoHash == hash } ?: return null
        bound = hash to read.operations(hash, othersMayStart = true).client
        return row.asClientTorrent()
    }

    private fun owned(hash: String) = bound?.takeIf { it.first == hash }?.second
        ?: throw ClientRefusedException(tr("remote_stall_recovery.read_this_aria2_registration_first", "Read this aria2 registration first"))
    override suspend fun session() = requireNotNull(bound) { tr("remote_stall_recovery.no_aria2_registration_was_read",
        "No aria2 registration was read") }.second.session()
    override suspend fun setStarted(hash: String, started: Boolean) =
        if (started) throw ClientRefusedException(tr("remote_stall_recovery.only_stop_is_available_here", "Only Stop is available here")) else owned(hash).setStarted(hash, false)

    companion object {
        /** Also for BiglyBT: both are saved clients without typed background commands. */
        fun saved(context: Context, id: String): TimedSwitchTarget? =
            RememberedRemoteProtocolProfiles(context).list().singleOrNull { it.id == id &&
                AdditionalClientFeedIntake.serves(it) && RemoteBackgroundMonitor.eligible(it) }
                ?.let { TimedSwitchTarget(it.id, io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(it)) }
    }
}

/**
 * The BiglyBT rows a stall watch judges. Each exact read binds the job's own registration again.
 */
internal class BiglyStallClient(private val rpc: BiglyBtRpc) : TorrentClient by
    io.github.gamesbyian.chunks.media.InventoryReadClient(TorrentClientKind.BIGLYBT, read = { emptyList() }) {
    private var bound: Pair<String, TorrentClient>? = null

    override suspend fun torrents() = rpc.transfers().jobs.map { job ->
        // A job without a proven identity could be the watched one. Missing it would end the person's consent.
        val hash = job.catalogIdentity?.v1 ?: throw java.io.IOException(tr("remote_stall_recovery.biglybt_did_not_identify_every_job",
            "BiglyBT did not identify every job"))
        ClientTorrent(hash, job.name, job.lifecycleState, job.totalBytes,
            job.selectedCompletedBytes.takeIf { job.selectedBytes == job.totalBytes },
            job.downloadBytesPerSecond, job.uploadBytesPerSecond, job.reportedDirectory, stoppedByError = job.stoppedByError)
    }

    override suspend fun torrent(hash: String): ClientTorrent? {
        bound?.takeIf { it.first == hash }?.let { return it.second.torrent(hash) }
        val snapshot = rpc.transfers()
        val job = snapshot.jobs.singleOrNull { it.catalogIdentity?.v1 == hash } ?: return null
        val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), job)
        bound = hash to client
        return client.torrent(hash)
    }

    private fun owned(hash: String) = bound?.takeIf { it.first == hash }?.second
        ?: throw ClientRefusedException(tr("remote_stall_recovery.read_this_biglybt_registration_first",
            "Read this BiglyBT registration first"))
    override suspend fun session() = requireNotNull(bound) { tr("remote_stall_recovery.no_biglybt_registration_was_read",
        "No BiglyBT registration was read") }.second.session()
    override suspend fun setStarted(hash: String, started: Boolean) = owned(hash).setStarted(hash, started)
    override val supportsAnnounce get() = true
    override suspend fun reannounce(hash: String) = owned(hash).reannounce(hash)
}

/** Remote Details: consent to one bounded response if this exact download stalls. Only for a saved client. */
@Composable
internal fun RemoteStallControl(hash: String, clientLabel: String, sourceClientId: String, running: Boolean, current: Boolean,
                                client: TorrentClient, ownerCurrent: () -> Boolean,
                                /** Not running, but not finished either: it may have stopped over an error. */
                                unfinished: Boolean = false,
                                saved: (Context) -> TimedSwitchTarget? = {
                                    if (client.kind == TorrentClientKind.ARIA2 || client.kind == TorrentClientKind.BIGLYBT) AriaStallClient.saved(it, sourceClientId)
                                    else TimedSwitchTarget.saved(it, sourceClientId)
                                }) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { RemoteStallStore(context) }
    val revision by RemoteStallStore.revision.collectAsState()
    val scope = rememberCoroutineScope()
    var loaded by remember(hash, sourceClientId) { mutableStateOf<Pair<TimedSwitchTarget, RemoteStallWatch?>?>(null) }
    var readable by remember(hash, sourceClientId) { mutableStateOf(true) }
    var tick by remember { mutableStateOf(0) }
    var alsoBackground by rememberSaveable(hash, sourceClientId) { mutableStateOf(false) }
    var backgroundReady by remember(hash, sourceClientId) { mutableStateOf(false) }
    var savedEvidence by remember(hash, sourceClientId) { mutableStateOf<RemoteStallRecovery.Evidence?>(null) }
    LaunchedEffect(hash, sourceClientId, revision, tick) {
        val next = withContext(Dispatchers.IO) {
            val all = store.read()
            readable = all != null
            saved(context)?.let { target ->
                target to all?.singleOrNull { it.profileId == target.profileId && it.hash == hash.lowercase() }
            }
        }
        next?.let { (target, watch) ->
            withContext(Dispatchers.IO) {
                RemoteBackgroundMonitor.automationOn(context, target.profileId) to watch?.takeIf { it.background }?.let(store::backgroundEvidence)
            }.let { (ready, evidence) -> backgroundReady = ready; savedEvidence = evidence }
        }
        loaded = next
        if (next?.second != null) {
            kotlinx.coroutines.delay(30_000)
            tick++
        }
    }
    val (target, watch) = loaded ?: return
    val actions = RemoteStallAction.entries.filter { it.offeredBy(client) && (running || unfinished && it == RemoteStallAction.RESTART) }
    if (actions.isEmpty() && watch == null) return
    var picked by rememberSaveable(hash, sourceClientId) { mutableStateOf<RemoteStallAction?>(null) }
    val chosen = picked?.takeIf { it in actions } ?: actions.firstOrNull() ?: requireNotNull(watch).action
    val active = watch != null && !watch.finished
    val now = System.currentTimeMillis()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("remote_stall_recovery.if_this_download_stalls_or_fails", "If this download stalls or fails"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text(tr("remote_stall_recovery.optional_a_stall_is_10_minutes_in",
            "Optional. A stall is 10 minutes in which {clientLabel} shows this download running without receiving anything. Chunks " +
            "then does only what you choose here, while it is open and connected{active, select, yes { or during background checks.} " +
            "other {.}}",
            clientLabel, active && watch?.background == true), style = MaterialTheme.typography.bodySmall)
        if (!readable) {
            Text(tr("remote_stall_recovery.saved_stall_watches_could_not_be_read",
                "Saved stall watches could not be read, so none will act."))
            return@Column
        }
        if (!active) actions.forEach { action ->
            FilterChip(selected = chosen == action, onClick = { picked = action }, label = { Text(action.label) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("$REMOTE_STALL_TAG.${action.name}"))
        }
        Text((if (active) requireNotNull(watch).action else chosen).let { it.explanation + it.conditionOn(client) }, style = MaterialTheme.typography.bodySmall)
        Text(remoteStallStatus(watch, watch?.let { RemoteStallRecovery.evidence(it) ?: savedEvidence }, now),
            Modifier.testTag("$REMOTE_STALL_TAG.state").semantics { liveRegion = LiveRegionMode.Polite })
        if (!active) FilterChip(selected = alsoBackground, onClick = { alsoBackground = !alsoBackground },
            label = { Text(tr("common.also_during_background_checks", "Also during background checks")) }, modifier = Modifier.heightIn(min = 48.dp).testTag("$REMOTE_STALL_TAG.background"))
        if (if (active) watch?.background == true else alsoBackground) Text(
            tr("remote_stall_recovery.acts_when_two_checks_at_least_10",
                "Acts when two checks at least 10 minutes apart show it unchanged, so it can take an hour or longer.{detail}",
                if (backgroundReady) "" else tr("remote_stall_recovery.background_automation_for_is_off_so_turn",
                    " Background automation for {clientLabel} is off, so turn it on in Connections first.",
                    clientLabel)),
            Modifier.testTag("$REMOTE_STALL_TAG.background.note"), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(enabled = active || actions.isNotEmpty() && current && (watch == null || now >= watch.readyAt),
            modifier = Modifier.heightIn(min = 48.dp).testTag(REMOTE_STALL_TAG), onClick = {
                val action = chosen
                if (active || ownerCurrent()) scope.launch(Dispatchers.IO) {
                    if (active) store.cancel(requireNotNull(watch))
                    else store.arm(RemoteStallWatch(target.profileId, target.binding, hash.lowercase(), action,
                        background = alsoBackground, full = (client as? QBittorrentReportedClient)?.storedIdentity), System.currentTimeMillis())
                }
            }) { Text(if (active) tr("common.stop_watching", "Stop watching") else tr("remote_stall_recovery.watch_this_download", "Watch this download")) }
    }
}

internal const val REMOTE_STALL_TAG = "chunks.details.remote.stall"
