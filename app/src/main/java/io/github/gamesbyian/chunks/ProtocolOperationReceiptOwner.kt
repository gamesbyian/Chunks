package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.engine.LocalQueueDeletion
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.conflictsWithLocal
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlin.coroutines.CoroutineContext
import io.github.gamesbyian.chunks.rpc.recorded
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Durable command names, their fixed history descriptions and owned readback scope. */
internal enum class ProtocolOperationKind(
    private val labelMessage: Message,
    val action: TransferActionKind,
    private val identity: Identity = Identity.STANDARD,
    /** One client queue requires unresolved moves to block later queue moves. */
    val queueOrder: Boolean = false,
    private val local: LocalCheck = LocalCheck.NONE
) {
    ARIA_PAYLOAD_START(message("protocol_operation_receipt_owner.start_payload", "Start payload"), TransferActionKind.START, identity = Identity.ARIA_MAGNET),
    ARIA_PAYLOAD_STOP(message("common.stop_payload", "Stop payload"), TransferActionKind.STOP, identity = Identity.ARIA_MAGNET),
    ARIA_MAGNET_LIMIT(message("protocol_operation_receipt_owner.magnet_transfer_limit", "Magnet transfer limit"), TransferActionKind.LIMIT, identity = Identity.ARIA_MAGNET),
    ARIA_METADATA_STOP(message("protocol_operation_receipt_owner.pause_metadata", "Pause metadata"), TransferActionKind.STOP, identity = Identity.ARIA_MAGNET),
    ARIA_METADATA(message("common.fetch_metadata", "Fetch metadata"), TransferActionKind.METADATA, identity = Identity.ARIA_MAGNET),
    ARIA_SELECTION(message("protocol_operation_receipt_owner.magnet_file_selection", "Magnet file selection"), TransferActionKind.FILE_PRIORITY, identity = Identity.ARIA_MAGNET),
    QBITTORRENT_CAP(message("common.upload_limit_2", "Upload limit"), TransferActionKind.LIMIT, identity = Identity.REPORTED_QBITTORRENT),
    QBITTORRENT_DOWNLOAD_CAP(message("common.download_limit_2", "Download limit"), TransferActionKind.LIMIT, identity = Identity.REPORTED_QBITTORRENT),
    QBITTORRENT_RECOVERY(message("protocol_operation_receipt_owner.check_existing_data", "Check existing data"), TransferActionKind.RECHECK, identity = Identity.REPORTED_QBITTORRENT),
    QBITTORRENT_METADATA_STOP(message("protocol_operation_receipt_owner.stop_metadata_lookup", "Stop metadata lookup"), TransferActionKind.STOP, identity = Identity.REPORTED_QBITTORRENT),
    QBITTORRENT_RENAME(message("protocol_operation_receipt_owner.rename_files", "Rename files"), TransferActionKind.RENAME_FILE, identity = Identity.REPORTED_QBITTORRENT),
    QBITTORRENT_MOVE(message("common.move_files", "Move files"), TransferActionKind.MOVE_FILES, identity = Identity.REPORTED_QBITTORRENT),
    QBITTORRENT_PIECE_ORDER(message("protocol_operation_receipt_owner.piece_order", "Piece order"), TransferActionKind.OPTION, identity = Identity.REPORTED_QBITTORRENT),
    QBITTORRENT_PRIORITY(message("protocol_operation_receipt_owner.file_priority", "File priority"), TransferActionKind.FILE_PRIORITY, identity = Identity.REPORTED_QBITTORRENT),
    QBITTORRENT_START(message("common.start", "Start"), TransferActionKind.START, identity = Identity.REPORTED_QBITTORRENT),
    QBITTORRENT_STOP(message("common.stop", "Stop"), TransferActionKind.STOP, identity = Identity.REPORTED_QBITTORRENT),
    QBITTORRENT_QUEUE_ORDER(message("common.change_queue_order", "Change queue order"), TransferActionKind.QUEUE, identity = Identity.REPORTED_QBITTORRENT, queueOrder = true),
    START(message("common.start", "Start"), TransferActionKind.START, local = LocalCheck.QUEUE),
    STOP(message("common.stop", "Stop"), TransferActionKind.STOP, local = LocalCheck.QUEUE),
    RECHECK(message("common.recheck", "Recheck"), TransferActionKind.RECHECK),
    FILE_PRIORITIES(message("common.file_priorities", "File priorities"), TransferActionKind.FILE_PRIORITY, local = LocalCheck.QUEUE),
    SET_LOCATION(message("common.change_folder", "Change folder"), TransferActionKind.LOCATION),
    MOVE_FILES(message("common.move_files", "Move files"), TransferActionKind.MOVE_FILES),
    RENAME_FILES(message("protocol_operation_receipt_owner.rename_files", "Rename files"), TransferActionKind.RENAME_FILE),
    REMOVE(message("common.remove", "Remove"), TransferActionKind.REMOVE, local = LocalCheck.QUEUE),
    REMOVE_DATA(message("common.remove_and_delete_files", "Remove and delete files"), TransferActionKind.REMOVE_DATA, local = LocalCheck.QUEUE),
    COPY_TARGET(message("common.copy_job", "Copy job"), TransferActionKind.COPY_JOB),
    RETIRE_SOURCE(message("common.finish_move", "Finish move"), TransferActionKind.RETIRE_SOURCE),
    FINISH_IN_ORDER(message("common.finish_in_order_2", "Finish in Order"), TransferActionKind.FINISH_IN_ORDER),
    SMART_SEEDING(message("common.smart_seeding", "Smart Seeding"), TransferActionKind.SMART_SEEDING),
    STALL_RECOVERY(message("protocol_operation_receipt_owner.stall_watch", "Stall watch"), TransferActionKind.OPTION),
    QUEUE_ORDER(message("common.change_queue_order", "Change queue order"), TransferActionKind.QUEUE, queueOrder = true, local = LocalCheck.QUEUE),
    RETURN_TO_QUEUE(message("common.return_to_queue", "Return to queue"), TransferActionKind.QUEUE, local = LocalCheck.QUEUE),
    TRANSFER_LIMIT(message("common.transfer_limit", "Transfer limit"), TransferActionKind.LIMIT),
    TRANSFER_SEQUENTIAL(message("common.sequential_download_2", "Sequential download"), TransferActionKind.OPTION),
    BIGLY_SEQUENTIAL(message("common.sequential_download_2", "Sequential download"), TransferActionKind.OPTION),
    FIRST_LAST_PRIORITY(message("common.first_and_last_piece_priority", "First and last piece priority"), TransferActionKind.FILE_PRIORITY),
    FULL_COPY_TARGET(message("common.copy_job", "Copy job"), TransferActionKind.COPY_JOB, identity = Identity.FULL_JOB),
    FULL_RETIRE_SOURCE(message("common.finish_move", "Finish move"), TransferActionKind.RETIRE_SOURCE, identity = Identity.FULL_JOB),
    FULL_REMOVE_JOB(message("common.remove_job", "Remove job"), TransferActionKind.REMOVE, identity = Identity.FULL_JOB, local = LocalCheck.DETAILS),
    FULL_REMOVE_DATA(message("common.remove_and_delete_files", "Remove and delete files"), TransferActionKind.REMOVE_DATA, identity = Identity.FULL_JOB, local = LocalCheck.DETAILS);
    val label: String get() = labelMessage.text

    private enum class Identity { STANDARD, ARIA_MAGNET, REPORTED_QBITTORRENT, FULL_JOB }
    private enum class LocalCheck { NONE, QUEUE, DETAILS }

    val ariaMagnet get() = identity == Identity.ARIA_MAGNET
    val reportedQBittorrent get() = identity == Identity.REPORTED_QBITTORRENT
    val fullJob get() = identity == Identity.FULL_JOB
    val localQueueReadback get() = local == LocalCheck.QUEUE
    val checkedInLocalDetails get() = local != LocalCheck.NONE
}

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
                Phase.POLICY_RUNNING -> tr("protocol_operation_receipt_owner.is_checking_this_transfer",
                    "{action} is checking this transfer.",
                    action)
                Phase.PREFLIGHT -> tr("protocol_operation_receipt_owner.checking_the_client_before_a_request",
                    "{action}: checking the client before a request.",
                    action)
                Phase.POSSIBLE_WRITE -> tr("protocol_operation_receipt_owner.request_in_progress", "{action}: request in progress.", action)
                Phase.UNKNOWN -> tr("protocol_operation_receipt_owner.the_previous_request_may_have_reached_this",
                    "{action}: the previous request may have reached this client. Its result is unknown.",
                    action)
                Phase.ACK_PENDING -> tr("protocol_operation_receipt_owner.acknowledged_but_the_requested_effect_was_not",
                    "{action}: acknowledged, but the requested effect was not confirmed.",
                    action)
                Phase.REGISTRATION_ABSENT -> tr("protocol_operation_receipt_owner.transfer_removed_downloaded_file_deletion_was_requested",
                    "Transfer removed. Downloaded-file deletion was requested but could not be independently verified. Check the " +
                    "files on the remote client.")
                Phase.RECONCILED_PRESENT, Phase.RECONCILED_ABSENT -> {
                    val registration = if (phase == Phase.RECONCILED_PRESENT) tr("protocol_operation_receipt_owner.still_registered",
                        "still registered") else tr("protocol_operation_receipt_owner.not_registered",
                        "not registered")
                    val payload = if (ticket.kind.action == TransferActionKind.REMOVE_DATA)
                        tr("protocol_operation_receipt_owner.downloaded_file_deletion_is_still_not_independently",
                            " Downloaded-file deletion is still not independently verified.") else ""
                    tr("protocol_operation_receipt_owner.read_only_check_found_the_transfer_earlier",
                        "{action}: read-only check found the transfer {registration}. Earlier effects may remain unverified. Nothing " +
                        "was retried.{payload}",
                        action, registration, payload)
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

    private fun Key.fullIdentity(): TorrentIdentity? {
        if (!EnvironmentId.isStoredKey(profileId)) return null
        if (hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) return TorrentIdentity(null, hash)
        return TorrentIdentity.decode(hash)?.takeIf { it.v1 != null && it.v2 != null }
    }

    private fun valid(key: Key, kind: ProtocolOperationKind) = when {
        kind.reportedQBittorrent ->
            EnvironmentId.isRemoteProfileKey(key.profileId) && key.fullIdentity() != null
        kind == ProtocolOperationKind.FULL_REMOVE_DATA -> key.fullIdentity()?.let {
            EnvironmentId.isRemoteProfileKey(key.profileId) || key.profileId == EnvironmentSnapshots.LOCAL.value && it.v1 == null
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
        if (!EnvironmentId.isStoredKey(key.profileId)) return false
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
                    else -> error(tr("protocol_operation_receipt_owner.unexpected_receipt_phase", "Unexpected receipt phase"))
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

    /** Keep the exact owner at wire dispatch and allow only this ticket's durably recorded write. */
    fun writeContext(
        ticket: Ticket,
        current: () -> Boolean,
        refusal: String = tr("common.the_selected_connection_changed_nothing_was_written",
            "The selected connection changed; nothing was written"),
        admitted: () -> Unit = {}
    ): CoroutineContext = RemoteWriteOwnerFence(current) + ClientOperationWriteBoundary {
        if (!current() || !possibleWrite(ticket)) throw ClientRefusedException(refusal)
        admitted()
    }

    class WriteSequence internal constructor(val context: CoroutineContext, val beforeWrite: () -> Unit)

    /** One durable receipt for an Add and its reviewed companion writes. A retired ticket authorizes no next write. */
    fun writeSequence(ticket: Ticket, current: () -> Boolean, refusal: String): WriteSequence {
        var admitted = false
        val beforeWrite = {
            if (!current() || !synchronized(this) {
                    if (!admitted) possibleWrite(ticket).also { admitted = it }
                    else entries[ticket.key]?.let { it.ticket === ticket && it.phase == Phase.POSSIBLE_WRITE } == true
                }) throw ClientRefusedException(refusal)
        }
        return WriteSequence(RemoteWriteOwnerFence(current) + ClientOperationWriteBoundary(beforeWrite), beforeWrite)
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
