package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import io.github.gamesbyian.chunks.engine.LocalQueueDeletion
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.conflictsWithLocal
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.recorded

/** Fixed, credential-free descriptions; no arbitrary labels, paths or client responses are retained. */
internal enum class ProtocolOperationKind(val label: String) {
    ARIA_PAYLOAD_START("Start payload"), ARIA_PAYLOAD_STOP("Stop payload"),
    ARIA_MAGNET_LIMIT("Magnet transfer limit"),
    ARIA_METADATA_STOP("Pause metadata"), ARIA_METADATA("Fetch metadata"), ARIA_SELECTION("Magnet file selection"),
    QBITTORRENT_CAP("Upload limit"), QBITTORRENT_DOWNLOAD_CAP("Download limit"),
    QBITTORRENT_RECOVERY("Check existing data"), QBITTORRENT_METADATA_STOP("Stop metadata lookup"),
    QBITTORRENT_RENAME("Rename files"), QBITTORRENT_MOVE("Move files"), QBITTORRENT_PIECE_ORDER("Piece order"), QBITTORRENT_PRIORITY("File priority"), QBITTORRENT_START("Start"), QBITTORRENT_STOP("Stop"),
    QBITTORRENT_QUEUE_ORDER("Change queue order"), START("Start"), STOP("Stop"), RECHECK("Recheck"), FILE_PRIORITIES("File priorities"),
    SET_LOCATION("Change folder"), MOVE_FILES("Move files"), RENAME_FILES("Rename files"), REMOVE("Remove"),
    REMOVE_DATA("Remove and delete files"), COPY_TARGET("Copy job"), RETIRE_SOURCE("Finish move"),
    FINISH_IN_ORDER("Finish in Order"), SMART_SEEDING("Smart Seeding"), STALL_RECOVERY("Stall watch"), QUEUE_ORDER("Change queue order"),
    RETURN_TO_QUEUE("Return to queue"), TRANSFER_LIMIT("Transfer limit"),
    TRANSFER_SEQUENTIAL("Sequential download"), BIGLY_SEQUENTIAL("Sequential download"),
    FIRST_LAST_PRIORITY("First and last piece priority"),
    FULL_COPY_TARGET("Copy job"), FULL_RETIRE_SOURCE("Finish move"), FULL_REMOVE_JOB("Remove job"),
    FULL_REMOVE_DATA("Remove and delete files")
}

internal val ProtocolOperationKind.action: TransferActionKind
    get() = when (this) {
        ProtocolOperationKind.ARIA_PAYLOAD_START, ProtocolOperationKind.QBITTORRENT_START,
        ProtocolOperationKind.START -> TransferActionKind.START
        ProtocolOperationKind.ARIA_PAYLOAD_STOP, ProtocolOperationKind.ARIA_METADATA_STOP,
        ProtocolOperationKind.QBITTORRENT_METADATA_STOP, ProtocolOperationKind.QBITTORRENT_STOP,
        ProtocolOperationKind.STOP -> TransferActionKind.STOP
        ProtocolOperationKind.ARIA_METADATA -> TransferActionKind.METADATA
        ProtocolOperationKind.ARIA_MAGNET_LIMIT, ProtocolOperationKind.QBITTORRENT_CAP,
        ProtocolOperationKind.QBITTORRENT_DOWNLOAD_CAP, ProtocolOperationKind.TRANSFER_LIMIT -> TransferActionKind.LIMIT
        ProtocolOperationKind.QBITTORRENT_RECOVERY, ProtocolOperationKind.RECHECK -> TransferActionKind.RECHECK
        ProtocolOperationKind.ARIA_SELECTION, ProtocolOperationKind.QBITTORRENT_PRIORITY,
        ProtocolOperationKind.FILE_PRIORITIES, ProtocolOperationKind.FIRST_LAST_PRIORITY -> TransferActionKind.FILE_PRIORITY
        ProtocolOperationKind.SET_LOCATION -> TransferActionKind.LOCATION
        ProtocolOperationKind.MOVE_FILES, ProtocolOperationKind.QBITTORRENT_MOVE -> TransferActionKind.MOVE_FILES
        ProtocolOperationKind.RENAME_FILES, ProtocolOperationKind.QBITTORRENT_RENAME -> TransferActionKind.RENAME_FILE
        ProtocolOperationKind.REMOVE, ProtocolOperationKind.FULL_REMOVE_JOB -> TransferActionKind.REMOVE
        ProtocolOperationKind.REMOVE_DATA, ProtocolOperationKind.FULL_REMOVE_DATA -> TransferActionKind.REMOVE_DATA
        ProtocolOperationKind.COPY_TARGET, ProtocolOperationKind.FULL_COPY_TARGET -> TransferActionKind.COPY_JOB
        ProtocolOperationKind.RETIRE_SOURCE, ProtocolOperationKind.FULL_RETIRE_SOURCE -> TransferActionKind.RETIRE_SOURCE
        ProtocolOperationKind.QUEUE_ORDER, ProtocolOperationKind.QBITTORRENT_QUEUE_ORDER, ProtocolOperationKind.RETURN_TO_QUEUE -> TransferActionKind.QUEUE
        ProtocolOperationKind.TRANSFER_SEQUENTIAL, ProtocolOperationKind.BIGLY_SEQUENTIAL,
        ProtocolOperationKind.QBITTORRENT_PIECE_ORDER -> TransferActionKind.OPTION
        ProtocolOperationKind.FINISH_IN_ORDER -> TransferActionKind.FINISH_IN_ORDER
        ProtocolOperationKind.SMART_SEEDING -> TransferActionKind.SMART_SEEDING
        ProtocolOperationKind.STALL_RECOVERY -> TransferActionKind.OPTION
    }

internal val ProtocolOperationKind.ariaMagnet: Boolean
    get() = this == ProtocolOperationKind.ARIA_METADATA_STOP ||
        this == ProtocolOperationKind.ARIA_MAGNET_LIMIT || this == ProtocolOperationKind.ARIA_METADATA || this == ProtocolOperationKind.ARIA_SELECTION ||
        this == ProtocolOperationKind.ARIA_PAYLOAD_START || this == ProtocolOperationKind.ARIA_PAYLOAD_STOP

internal val ProtocolOperationKind.reportedQBittorrent: Boolean
    get() = this == ProtocolOperationKind.QBITTORRENT_RECOVERY ||
        this == ProtocolOperationKind.QBITTORRENT_METADATA_STOP || this == ProtocolOperationKind.QBITTORRENT_DOWNLOAD_CAP ||
        this == ProtocolOperationKind.QBITTORRENT_CAP || this == ProtocolOperationKind.QBITTORRENT_PRIORITY ||
        this == ProtocolOperationKind.QBITTORRENT_QUEUE_ORDER || this == ProtocolOperationKind.QBITTORRENT_RENAME ||
        this == ProtocolOperationKind.QBITTORRENT_MOVE || this == ProtocolOperationKind.QBITTORRENT_PIECE_ORDER ||
        this == ProtocolOperationKind.QBITTORRENT_START || this == ProtocolOperationKind.QBITTORRENT_STOP

/** One client has one queue, so one unconfirmed move holds back every other one there. */
private val ProtocolOperationKind.queueOrder: Boolean
    get() = this == ProtocolOperationKind.QUEUE_ORDER || this == ProtocolOperationKind.QBITTORRENT_QUEUE_ORDER

/** Job Copy/Move of a v2 or hybrid job, journaled under its complete identity on either side. */
internal val ProtocolOperationKind.fullJob: Boolean
    get() = this == ProtocolOperationKind.FULL_COPY_TARGET || this == ProtocolOperationKind.FULL_RETIRE_SOURCE ||
        this == ProtocolOperationKind.FULL_REMOVE_JOB || this == ProtocolOperationKind.FULL_REMOVE_DATA

internal val ProtocolOperationKind.localQueueReadback: Boolean
    get() = this == ProtocolOperationKind.START || this == ProtocolOperationKind.STOP ||
        this == ProtocolOperationKind.RETURN_TO_QUEUE || this == ProtocolOperationKind.REMOVE ||
        this == ProtocolOperationKind.QUEUE_ORDER || this == ProtocolOperationKind.REMOVE_DATA ||
        this == ProtocolOperationKind.FILE_PRIORITIES

/** A listed device job's own Details can check these against its exact registration. */
internal val ProtocolOperationKind.checkedInLocalDetails: Boolean
    get() = localQueueReadback || this == ProtocolOperationKind.FULL_REMOVE_JOB ||
        this == ProtocolOperationKind.FULL_REMOVE_DATA

/**
 * Process-owned receipts for typed remote commands and leases for per-transfer policies.
 * A key identifies the canonical principal and hash; the ticket also freezes its
 * authenticated generation. A same-principal reconnect does not erase the old
 * unresolved receipt, but only its own fresh read may reconcile it. No
 * credentials, callbacks, adapters, transfer names, paths or raw errors retained.
 * The live map is RAM. An attached [Journal] additionally records only the unresolved
 * phases (profile id, hash, fixed command kind, phase) so a process death cannot erase
 * a possible write: the journal is saved BEFORE a write is allowed to start, and a
 * restored in-flight request becomes UNKNOWN. Not a new write executor.
 */
internal class ProtocolOperationReceiptOwner(private val capacity: Int = 256) {
    data class Key(val profileId: String, val hash: String)
    class Ticket internal constructor(val key: Key, val generation: String?,
        val kind: ProtocolOperationKind, internal val sequence: Long) {
        /** The action history's row for this command. Information only; null for a restored receipt. */
        internal var action: TransferActionLog.Pending? = null
        /** The rule that asked, when it was not the person's own command. Information only. */
        internal var rule: io.github.gamesbyian.chunks.model.TransferActionOrigin? = null
    }

    enum class Phase { POLICY_RUNNING, PREFLIGHT, POSSIBLE_WRITE, UNKNOWN, ACK_PENDING, REGISTRATION_ABSENT,
        RECONCILED_PRESENT, RECONCILED_ABSENT }

    data class Receipt(val ticket: Ticket, val phase: Phase, val clearancePending: Boolean = false) {
        val blocksWrites get() = phase != Phase.RECONCILED_PRESENT && phase != Phase.RECONCILED_ABSENT
        val canReconcile get() = phase == Phase.UNKNOWN || phase == Phase.ACK_PENDING ||
            phase == Phase.REGISTRATION_ABSENT

        fun description(): String {
            val action = ticket.kind.label
            if (clearancePending) return "$action. $RECEIPT_SAVE_FAILURE"
            return when (phase) {
                Phase.POLICY_RUNNING -> "$action is checking this transfer."
                Phase.PREFLIGHT -> "$action: checking the client before a request."
                Phase.POSSIBLE_WRITE -> "$action: request in progress."
                Phase.UNKNOWN -> "$action: the previous request may have reached this client. Its result is unknown."
                Phase.ACK_PENDING -> "$action: acknowledged, but the requested effect was not confirmed."
                Phase.REGISTRATION_ABSENT -> "Transfer removed. Downloaded-file deletion was requested but could not be independently verified. Check the files on the remote client."
                Phase.RECONCILED_PRESENT, Phase.RECONCILED_ABSENT -> {
                    val registration = if (phase == Phase.RECONCILED_PRESENT) "still registered" else "not registered"
                    val payload = if (ticket.kind.action == TransferActionKind.REMOVE_DATA)
                        " Downloaded-file deletion is still not independently verified." else ""
                    "$action: read-only check found the transfer $registration. Earlier effects may remain unverified. Nothing was retried.$payload"
                }
            }
        }
    }

    /** Credential-free durable record of one unresolved receipt. No generation, name, path or reply. */
    data class Persisted(val profileId: String, val hash: String, val kind: String, val phase: String)

    interface Journal {
        fun load(): List<Persisted>
        /** Must be durable on return; false means the record may be lost. */
        fun save(entries: List<Persisted>): Boolean
    }

    private val entries = mutableStateMapOf<Key, Receipt>()
    private var sequence = 0L
    private var journal: Journal? = null
    private val unavailable = mutableStateOf(false)
    val restoreBlocked: Boolean get() = unavailable.value
    private var lastSaved: List<Persisted>? = null
    private val v1Hash = Regex("[0-9a-f]{40}")

    private val remoteId = Regex("[0-9a-f]{64}")
    private fun Key.fullIdentity(): TorrentIdentity? {
        if (profileId != EnvironmentSnapshots.LOCAL.value && !remoteId.matches(profileId)) return null
        if (hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) return TorrentIdentity(null, hash)
        return TorrentIdentity.decode(hash)?.takeIf { it.v1 != null && it.v2 != null }
    }

    private fun valid(key: Key, kind: ProtocolOperationKind) = when {
        kind.reportedQBittorrent ->
            remoteId.matches(key.profileId) && key.fullIdentity() != null
        kind == ProtocolOperationKind.FULL_REMOVE_DATA -> key.fullIdentity()?.let {
            remoteId.matches(key.profileId) || key.profileId == EnvironmentSnapshots.LOCAL.value && it.v1 == null
        } == true
        kind.fullJob -> key.fullIdentity() != null
        v1Hash.matches(key.hash) -> true
        // The existing Local hybrid receipt retains its format. Pure v2 uses the guarded full-identity receipt.
        kind == ProtocolOperationKind.REMOVE_DATA ->
            key.profileId == EnvironmentSnapshots.LOCAL.value && key.fullIdentity()?.v1 != null
        else -> key.profileId == EnvironmentSnapshots.LOCAL.value && key.fullIdentity() != null && kind.localQueueReadback
    }

    /** A shared locator can veto another write, never identify or settle its receipt. */
    @Synchronized fun blocksWrite(key: Key): Boolean {
        if (restoreBlocked || entries[key]?.blocksWrites == true) return true
        if (key.profileId != EnvironmentSnapshots.LOCAL.value && !remoteId.matches(key.profileId)) return false
        fun Key.candidate() = fullIdentity() ?: hash.takeIf(v1Hash::matches)?.let { TorrentIdentity(it, null) }
        val identity = key.candidate() ?: return false
        return entries.any { (other, receipt) ->
            receipt.blocksWrites && other.profileId == key.profileId &&
                other.candidate()?.conflictsWithLocal(identity) == true
        }
    }

    @Synchronized fun receipt(key: Key): Receipt? = entries[key]

    /** Unresolved receipts of one exact profile that only a read-only check may release, oldest first. */
    @Synchronized fun checkable(profileId: String): List<Receipt> =
        entries.values.filter { it.ticket.key.profileId == profileId && it.canReconcile }
            .sortedBy { it.ticket.sequence }

    /** Restores unresolved receipts once per process; a request in flight at death becomes UNKNOWN. */
    @Synchronized fun attach(journal: Journal) {
        if (this.journal != null) return
        this.journal = journal
        unavailable.value = true
        retryRestore()
    }

    /** Never publish a prefix or overwrite an unreadable journal. The same store is the only retry source. */
    @Synchronized fun retryRestore(): Boolean {
        if (!restoreBlocked) return true
        val store = journal ?: return false
        val restored = try {
            val rows = store.load()
            // A command that began before the journal was attached keeps its receipt beside the restored ones.
            // The same key in both would lose one of them, so that stays blocked.
            require(rows.size + entries.size <= capacity)
            val seen = entries.keys.toMutableSet()
            rows.map { item ->
                val kind = ProtocolOperationKind.valueOf(item.kind)
                val key = Key(item.profileId, item.hash)
                require(item.profileId.isNotBlank() && valid(key, kind) && seen.add(key))
                val phase = when (val saved = Phase.valueOf(item.phase)) {
                    Phase.POSSIBLE_WRITE -> Phase.UNKNOWN
                    Phase.UNKNOWN, Phase.ACK_PENDING, Phase.REGISTRATION_ABSENT -> saved
                    else -> error("Unexpected receipt phase")
                }
                Triple(key, kind, phase)
            }
        } catch (_: Exception) {
            return false
        }
        for ((key, kind, phase) in restored) {
            entries[key] = Receipt(Ticket(key, null, kind, ++sequence), phase)
        }
        unavailable.value = false
        // Only normalize in-flight requests after the whole journal was understood.
        lastSaved = null
        saveJournal()
        return true
    }

    private fun saveJournal(releasing: Ticket? = null): Boolean {
        if (restoreBlocked) return false
        val target = journal ?: return true
        val unresolved = entries.values.filter {
            it.ticket !== releasing && (it.phase == Phase.POSSIBLE_WRITE || it.canReconcile)
        }.map { Persisted(it.ticket.key.profileId, it.ticket.key.hash, it.ticket.kind.name, it.phase.name) }
        // Policy leases and preflight come and go constantly; only a changed durable set costs a disk commit.
        if (unresolved == lastSaved) return true
        val saved = runCatching { target.save(unresolved) }.getOrDefault(false)
        // A failed commit may already have changed the backing store. Never trust the old snapshot.
        lastSaved = if (saved) unresolved else null
        return saved
    }

    @Synchronized fun begin(key: Key, generation: String, kind: ProtocolOperationKind): Ticket? {
        require(generation.isNotBlank() && key.profileId.isNotBlank() && valid(key, kind))
        require(key.profileId != EnvironmentSnapshots.LOCAL.value || kind != ProtocolOperationKind.FULL_REMOVE_DATA)
        return acquire(key, generation, kind, Phase.PREFLIGHT)
    }

    /** Only a reviewed Local pure-v2 queue scope can open this full-identity receipt. */
    @Synchronized fun beginReviewedLocalQueueDelete(key: Key, generation: String, scope: LocalQueueDeletion.Scope): Ticket? {
        val identity = key.fullIdentity() ?: return null
        if (key.profileId != EnvironmentSnapshots.LOCAL.value || identity.v1 != null ||
            scope.owner != identity || scope.registration != generation || generation.isBlank() || scope.files.isEmpty())
            return null
        return acquire(key, generation, ProtocolOperationKind.FULL_REMOVE_DATA, Phase.PREFLIGHT)
    }

    /** Policies keep uncertainty in their own durable journals. This lease only prevents overlapping commands. */
    @Synchronized fun reservePolicy(profileId: String, hash: String, kind: ProtocolOperationKind): AutoCloseable? {
        val key = Key(profileId, hash.lowercase(java.util.Locale.ROOT))
        // Smart Seeding, Finish in Order and stall recovery also manage v2 and hybrid jobs, under their complete identity.
        if (profileId.isBlank() || !v1Hash.matches(key.hash) &&
            !(key.fullIdentity() != null &&
                kind in setOf(ProtocolOperationKind.SMART_SEEDING, ProtocolOperationKind.FINISH_IN_ORDER,
                    ProtocolOperationKind.STALL_RECOVERY))) return null
        val ticket = acquire(key, null, kind, Phase.POLICY_RUNNING) ?: return null
        return AutoCloseable { cancel(ticket) }
    }

    private fun acquire(key: Key, generation: String?, kind: ProtocolOperationKind, phase: Phase): Ticket? {
        if (blocksWrite(key)) return null
        if (kind.queueOrder && entries.values.any {
                it.blocksWrites && it.ticket.key.profileId == key.profileId && it.ticket.kind.queueOrder
            }) return null
        if (key !in entries && entries.size >= capacity) {
            val evict = entries.values.filterNot { it.blocksWrites }.minByOrNull { it.ticket.sequence }
                ?: return null
            entries.remove(evict.ticket.key)
        }
        return Ticket(key, generation, kind, ++sequence).also { entries[key] = Receipt(it, phase) }
    }

    @Synchronized fun possibleWrite(ticket: Ticket): Boolean {
        val current = entries[ticket.key] ?: return false
        if (current.ticket !== ticket || current.phase != Phase.PREFLIGHT) return false
        entries[ticket.key] = Receipt(ticket, Phase.POSSIBLE_WRITE)
        // Journal first: without a durable record the write must not start.
        if (!saveJournal()) {
            entries[ticket.key] = current
            return false
        }
        ticket.action = TransferActionLog.begin(ticket.key.profileId, ticket.key.hash, ticket.kind.action, ticket.rule)
        return true
    }

    @Synchronized fun complete(ticket: Ticket, outcome: ClientOperationOutcome) {
        val current = entries[ticket.key] ?: return
        if (current.ticket !== ticket || current.phase == Phase.POLICY_RUNNING ||
            current.canReconcile || !current.blocksWrites) return
        ticket.action?.settled(if (!outcome.hash.equals(ticket.key.hash, ignoreCase = true)) TransferActionResult.UNCERTAIN
            else outcome.recorded())
        val phase = if (!outcome.hash.equals(ticket.key.hash, ignoreCase = true)) Phase.UNKNOWN
        else when (outcome) {
            is ClientOperationOutcome.Verified, is ClientOperationOutcome.Refused -> null
            is ClientOperationOutcome.Uncertain -> Phase.UNKNOWN
            is ClientOperationOutcome.Pending ->
                if (outcome.registrationAbsent) Phase.REGISTRATION_ABSENT else Phase.ACK_PENDING
        }
        if (phase == null) {
            // A preflight refusal has no durable write to clear. After dispatch, fail closed
            // until a fresh read can also retire the possible-write record.
            if (current.phase == Phase.PREFLIGHT || saveJournal(releasing = ticket)) entries.remove(ticket.key)
            else entries[ticket.key] = Receipt(ticket, Phase.UNKNOWN, clearancePending = true)
        } else {
            entries[ticket.key] = Receipt(ticket, phase)
            saveJournal()
        }
    }

    /** Only a confirmed and durably cleared step may authorize the next admission write. */
    @Synchronized fun completeAdmissionStep(ticket: Ticket, outcome: ClientOperationOutcome): Boolean {
        val dispatched = entries[ticket.key]?.let { it.ticket === ticket && it.phase == Phase.POSSIBLE_WRITE } == true
        complete(ticket, outcome)
        // A removal with its files is confirmed by the missing job. Its receipt stays, because no client proves the files gone.
        val removed = outcome is ClientOperationOutcome.Pending && outcome.registrationAbsent &&
            ticket.kind == ProtocolOperationKind.REMOVE_DATA && entries[ticket.key]?.phase == Phase.REGISTRATION_ABSENT
        return dispatched && (outcome is ClientOperationOutcome.Verified && entries[ticket.key] == null || removed)
    }

    @Synchronized fun cancel(ticket: Ticket) {
        val current = entries[ticket.key] ?: return
        if (current.ticket !== ticket) return
        when (current.phase) {
            Phase.POLICY_RUNNING, Phase.PREFLIGHT -> entries.remove(ticket.key)
            Phase.POSSIBLE_WRITE -> {
                entries[ticket.key] = Receipt(ticket, Phase.UNKNOWN)
                ticket.action?.settled(TransferActionResult.UNCERTAIN)
            }
            else -> Unit
        }
        saveJournal()
    }

    /** A departing screen can revoke preflight, but only the operation can settle an in-flight write. */
    @Synchronized fun abandonPreflight(ticket: Ticket) {
        val current = entries[ticket.key] ?: return
        if (current.ticket === ticket && current.phase == Phase.PREFLIGHT) entries.remove(ticket.key)
    }

    /** The caller must have just made an exact read through its still-current authenticated generation. */
    fun reconcile(ticket: Ticket, present: Boolean): Boolean =
        reconcileAfterRead(ticket, present) == ProtocolReceiptCheck.RELEASED

    @Synchronized fun reconcileAfterRead(ticket: Ticket, present: Boolean): ProtocolReceiptCheck {
        val current = entries[ticket.key] ?: return ProtocolReceiptCheck.NOT_CHECKABLE
        if (current.ticket !== ticket || !current.canReconcile) return ProtocolReceiptCheck.NOT_CHECKABLE
        // Do not expose even a transient release to Compose or admit a competing command.
        if (!saveJournal(releasing = ticket)) return ProtocolReceiptCheck.SAVE_FAILED
        entries[ticket.key] = Receipt(ticket, if (present) Phase.RECONCILED_PRESENT else Phase.RECONCILED_ABSENT)
        ticket.action?.settled(if (present) TransferActionResult.FOUND_PRESENT else TransferActionResult.FOUND_ABSENT)
        return ProtocolReceiptCheck.RELEASED
    }
}

internal object ProtocolOperationReceipts {
    val owner = ProtocolOperationReceiptOwner()

    /** Idempotent; call from every entry point that can start a typed command in a fresh process. */
    fun install(context: android.content.Context) {
        owner.attach(SharedPreferencesReceiptJournal(context.applicationContext))
        if (movesNoted.compareAndSet(false, true)) TransferMoveStore(context).noteClientMoves()
    }
    private val movesNoted = java.util.concurrent.atomic.AtomicBoolean()
}

/** Device-local journal of unresolved typed-command receipts. Holds no credentials, names, paths or replies. */
internal class SharedPreferencesReceiptJournal(context: android.content.Context) :
    ProtocolOperationReceiptOwner.Journal {
    private val preferences = context.getSharedPreferences("chunks_protocol_receipts_v1",
        android.content.Context.MODE_PRIVATE)

    override fun load(): List<ProtocolOperationReceiptOwner.Persisted> {
        val raw = preferences.getString("entries", null) ?: return emptyList()
        val array = ExactRpcJson.arrayBody(raw)
        return (0 until array.length()).map { index ->
            val row = array.getJSONObject(index)
            require(row.length() == 4)
            fun field(name: String) = requireNotNull(row.opt(name) as? String)
            ProtocolOperationReceiptOwner.Persisted(field("p"), field("h"), field("k"), field("s"))
        }
    }

    override fun save(entries: List<ProtocolOperationReceiptOwner.Persisted>): Boolean {
        val array = org.json.JSONArray()
        entries.forEach {
            array.put(org.json.JSONObject().put("p", it.profileId).put("h", it.hash).put("k", it.kind).put("s", it.phase))
        }
        return preferences.edit().putString("entries", array.toString()).commit()
    }
}
