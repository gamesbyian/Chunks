package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.l10n.tr
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.swig.resume_data_flags_t
import org.libtorrent4j.swig.torrent_handle

/**
 * The durable record of each running transfer, from asking libtorrent for a snapshot to knowing that it is stored:
 * which request is waiting for its alert, what a late or foreign alert may not confirm, which saves follow by
 * themselves, and what happens while storage refuses. The engine decides what a record says and does the rest of a
 * transfer's work.
 *
 * Lock order is engine monitor, then [handles], then the store. Alerts arrive on libtorrent's own thread, and the engine
 * joins that thread while it holds its monitor, so nothing reached from [settle] may ever want the monitor. This class
 * has no reference to the engine for that reason; [Jobs] says for each call which locks it may take.
 *
 * [handles] is the fence: a transfer is saved only while its exact handle is in there, and removing a transfer takes the
 * same lock before its record is retired.
 */
internal class LocalResumeCheckpoints(
    private val handles: Map<String, TorrentHandle>,
    private val layouts: LocalFileLayouts,
    /** False for an engine without a state folder: nothing is kept, and nothing is asked for. */
    private val keepsRecords: Boolean,
    private val snapshotLimitBytes: Int,
    private val jobs: Jobs
) {
    interface Jobs {
        /** The engine accepts work. Read without any lock. */
        val running: Boolean

        /** Under [handles]: the transfer waits for a file selection, which no snapshot can express yet. */
        fun awaitsSelection(key: String): Boolean

        /** Under [handles]: what to store for [key], or null when this snapshot no longer describes the transfer. */
        fun record(key: String, handle: TorrentHandle, params: AddTorrentParams, info: TorrentInfo, native: ByteArray,
            layout: LocalRetainedFileMap.Record?): Checkpoint?

        /**
         * With no lock held: settle removals and registrations that storage never confirmed, and call [reopened] before
         * another command can run. False when the engine has moved on or storage failed again.
         */
        fun settleUnfinished(store: LocalResumeStore, reopened: () -> Unit): Boolean
    }

    /** [bytes] to store, and what to do under [handles] once they are durable. */
    class Checkpoint(val bytes: ByteArray, val stored: () -> Unit)

    @Volatile var store: LocalResumeStore? = null
        private set
    private val requests = LocalResumeSaveRequests<TorrentHandle>()
    private val recovery = LocalResumeRecovery()
    @Volatile private var timer: ScheduledExecutorService? = null

    /** Set while this device's transfer records are not being saved. */
    val problem: LocalSavingProblem? get() {
        val (needRestart, canCheckLayout) = synchronized(handles) {
            layouts.indeterminateCount to layouts.pendingReadbacks().isNotEmpty()
        }
        return recovery.problem?.copy(needRestart = needRestart, canCheckLayout = canCheckLayout)
            ?: if (needRestart > 0) LocalSavingProblem(null, retrying = false, needRestart, canCheckLayout) else null
    }

    /** Snapshots refused because they stay above the store limit without leaf hashes. */
    private val oversized = AtomicInteger()
    val oversizedRefusals: Int get() = oversized.get()
    /** Snapshots that were saved without their v2 Merkle leaf hashes to fit the store. */
    private val trimmed = AtomicInteger()
    val trimmedSaves: Int get() = trimmed.get()

    // ---- the engine's start and stop, under its monitor

    fun open(opened: LocalResumeStore?) {
        store = opened
        recovery.clear()
        // Under the store's lock, possibly on the alert thread: only schedule.
        opened?.onUncertain { scheduleRecovery(recovery.interrupted()) }
    }

    /** Save by themselves, every [intervalMs], the transfers that changed. */
    fun repeat(intervalMs: Long) {
        timer = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "chunks-resume-checkpoint").apply { isDaemon = true }
        }.also {
            it.scheduleWithFixedDelay({
                try {
                    if (recovery.due()) recover()
                    requestChanged()
                } catch (_: Throwable) { }
            }, intervalMs, intervalMs, TimeUnit.MILLISECONDS)
        }
    }

    /** Never joins: a run that waits for [handles] finds the engine stopped or no handles. */
    fun stopRepeating() {
        timer?.shutdownNow()
        timer = null
    }

    fun cancelAll() = requests.cancelAll()

    /** After the native session stopped. */
    fun close() {
        store?.close()
        store = null
        recovery.clear()
    }

    // ---- asking for snapshots

    private fun mayAsk(key: String) = !layouts.isStaged(key) && !jobs.awaitsSelection(key)

    private fun ask(key: String, handle: TorrentHandle) =
        requests.acquire(key, handle) { handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT) }

    // libtorrent's documented cache-flush flag prevents a fast-resume snapshot from racing disk writes and retaining
    // inconsistent payload modification times.
    private fun askFlushed(key: String, handle: TorrentHandle, promotion: LocalRetainedFileMap.Record?) =
        requests.acquire(key, handle, promotion) {
            val flags: resume_data_flags_t = TorrentHandle.SAVE_INFO_DICT.or_(TorrentHandle.FLUSH_DISK_CACHE)
            try { handle.saveResumeData(flags) } finally { flags.delete() }
        }

    /** The request still waiting for its alert, which a save that must be newer has to let settle first. */
    fun pending(key: String, handle: TorrentHandle) = requests.pendingFor(key, handle)

    /** Everything that can be saved now. The caller waits for the requests without holding any lock. */
    fun requestAll(): List<LocalResumeSaveRequests.Request<TorrentHandle>> =
        synchronized(handles) { handles.toList().filter { mayAsk(it.first) } }.map { (key, handle) -> ask(key, handle) }

    /**
     * Under [handles]: a fresh snapshot of exactly [promotion]'s layout, or of the committed one when that is null.
     * Null when the transfer has another layout in hand, or one that only a restart can settle.
     */
    fun requestFresh(key: String, handle: TorrentHandle, promotion: LocalRetainedFileMap.Record?) =
        if (layouts.staged(key) !== promotion || layouts.isIndeterminate(key) || jobs.awaitsSelection(key)) null
        else askFlushed(key, handle, promotion)

    /**
     * A snapshot as soon as a magnet has its metadata. Adding and the metadata alert both ask, in either order; the
     * second request joins the first. Like [requestFinished], it waits for nothing and is safe on the alert thread.
     */
    fun requestMetadata(key: String, candidate: TorrentHandle) {
        if (!keepsRecords) return
        synchronized(handles) {
            val handle = ownHandle(key, candidate) ?: return
            if (!layouts.isStaged(key)) ask(key, handle)
        }
    }

    /** A snapshot of a finished download; one already on its way may be older, so another follows it. */
    fun requestFinished(key: String, alertHandle: TorrentHandle) {
        if (!keepsRecords) return
        synchronized(handles) {
            val handle = ownHandle(key, alertHandle) ?: return
            if (!mayAsk(key)) return
            requests.pendingFor(key, handle)?.let {
                it.saveAgainAfterCompletion = true
                return
            }
            askFlushed(key, handle, null)
        }
    }

    /**
     * An alert's handle wraps native memory that is freed with its alert batch. A pending request that kept it could
     * never match its completion later, and would stay in the way of every following save (#5). So it only names the
     * transfer, and the request holds the session's own handle.
     */
    private fun ownHandle(key: String, alertHandle: TorrentHandle): TorrentHandle? =
        handles[key]?.takeIf { jobs.running && it == alertHandle && it.isValid }

    /**
     * Ask (never wait) for a save of each transfer whose durable state changed since its last one, excluding mere
     * transfer counters. Upstream libtorrent and qBittorrent checkpoint the same way; otherwise the newest record of a
     * background download killed before any Stop or screen save is its zero-piece Add snapshot, which libtorrent trusts
     * without recheck, discarding every downloaded piece.
     */
    fun requestChanged(): Int {
        if (!keepsRecords) return 0
        var requested = 0
        synchronized(handles) {
            // While storage refuses every save, asking would only discard what libtorrent counts as unsaved.
            if (!jobs.running || store?.uncertain == true) return 0
            val owed = recovery.owed(handles.keys)
            for ((key, handle) in handles.entries.toList()) {
                val due = try {
                    handle.isValid && (key in owed || handle.swig().need_save_resume_data(CHANGES))
                } catch (_: Exception) { false }
                if (!due || !mayAsk(key) || requests.pendingFor(key, handle) != null) continue
                ask(key, handle)
                requested++
            }
        }
        return requested
    }

    /** The transfer left the session, or another handle takes its place: no alert may confirm its request any more. */
    fun forget(key: String, handle: TorrentHandle) = requests.cancel(key, handle)

    // ---- storing what libtorrent answers

    /** On the alert thread. [alert] is null when libtorrent had nothing to save, and is borrowed only for this call. */
    fun settle(key: String, handle: TorrentHandle, alert: SaveResumeDataAlert?) {
        val request = requests.pendingFor(key, handle) ?: return
        var persisted = false
        try {
            val params = alert?.params() ?: return
            // A magnet still waiting for its metadata has no restorable resume data.
            val info = params.torrentInfo?.takeIf { it.isValid } ?: return
            val native = persistable(params)
            if (native == null) {
                oversized.incrementAndGet()
                return
            }
            // Remove uses the same handle fence before recording retirement.
            LocalResumeWriteFence.writeIfCurrent(handles, key, handle) {
                if (layouts.isIndeterminate(key) || requests.pendingFor(key, handle) !== request ||
                    layouts.staged(key) !== request.promotion) return@writeIfCurrent
                val checkpoint = jobs.record(key, handle, params, info, native, request.promotion ?: layouts[key])
                    ?: return@writeIfCurrent
                write(key, checkpoint.bytes)
                persisted = true
                recovery.confirmed()
                checkpoint.stored()
            }
        } catch (_: Exception) {
            // A failed durable transaction cannot confirm a new resume record.
        } finally {
            if (store?.uncertain == false) recovery.answered(key)
            if (requests.completeRequest(key, request, persisted) && request.saveAgainAfterCompletion)
                requestFinished(key, handle)
        }
    }

    fun write(key: String, bytes: ByteArray) {
        // The durable record may already hold a different layout than this handle's.
        if (!keepsRecords || layouts.isIndeterminate(key)) return
        checkNotNull(store) { tr("engine.local_torrent_engine.resume_store_is_not_initialized", "Resume store is not initialized") }.save(key, bytes)
    }

    /**
     * libtorrent#8012: libtorrent persists every verified 16 KiB block hash of a v2 or hybrid
     * torrent (about 2 KiB of resume data per MiB of payload), so a fully verified torrent of
     * roughly 8 GiB or more exceeds the resume store's snapshot limit and could not be saved.
     * When, and only when, a snapshot is over [LocalEngineConfig.resumeSnapshotLimitBytes], drop
     * the stored Merkle hashes of files whose every piece is already verified. Their piece-level
     * verification ("pieces") stays; incomplete files keep theirs, so pieces still to download
     * are verified exactly as before. A restored seed is not rechecked and still serves v2 peers
     * (proven by LocalLargeV2ResumeTest). Returns null when the snapshot still does not fit; the
     * caller then keeps the previous verified snapshot.
     */
    fun persistable(params: AddTorrentParams): ByteArray? {
        params.nativeResumeBytes(snapshotLimitBytes)?.let { return it }
        if (!params.trimVerifiedResumeTrees()) return null
        return params.nativeResumeBytes(snapshotLimitBytes)?.also { trimmed.incrementAndGet() }
    }

    // ---- when storage refuses

    private fun scheduleRecovery(waitMs: Long) {
        try {
            timer?.schedule({ try { if (recovery.due()) recover() } catch (_: Throwable) { } }, waitMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // The engine is stopping; its next start reads the records again.
        }
    }

    /**
     * Reopen interrupted resume storage without restarting the engine or touching a running transfer. Storage is read
     * outside every lock but its own. Nothing is written until every record is accounted for; then the engine settles
     * what was left unfinished from what storage really holds, and each live transfer is asked for a new checkpoint. A
     * refused snapshot is never replayed. Blocking: never call it on the main thread. False while saving still does not
     * work.
     */
    fun recover(): Boolean {
        val opened = store ?: return false
        if (opened.uncertain && !opened.recover()) {
            if (store === opened) scheduleRecovery(recovery.failed())
            return false
        }
        if (recovery.problem?.retrying != true) return true
        if (!jobs.settleUnfinished(opened) { recovery.reopened(savable()) }) return false
        // Another save can have been interrupted meanwhile; its retry must not be lost to this attempt's success.
        if (opened.uncertain) {
            scheduleRecovery(recovery.failed())
            return false
        }
        requestChanged()
        return true
    }

    private fun savable(): List<String> = synchronized(handles) { handles.toList() }.mapNotNull { (key, handle) ->
        key.takeIf { !layouts.isUnsettled(key) && !jobs.awaitsSelection(key) &&
            runCatching { handle.status(TorrentHandle.QUERY_NAME).hasMetadata() }.getOrDefault(false) }
    }

    private companion object {
        /** Durable changes only; upload/download counters alone never wear storage. */
        val CHANGES: resume_data_flags_t = torrent_handle.if_download_progress.or_(torrent_handle.if_state_changed)
            .or_(torrent_handle.if_config_changed).or_(torrent_handle.if_metadata_changed)
    }
}
