package io.github.gamesbyian.chunks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import java.nio.file.Files
import java.nio.file.LinkOption

/** Fixed, credential-free descriptions; no arbitrary labels, paths or client responses are retained. */
internal enum class ProtocolOperationKind(val label: String) {
    START("Start"), STOP("Stop"), RECHECK("Recheck"), FILE_PRIORITIES("File priorities"),
    SET_LOCATION("Change folder"), MOVE_FILES("Move files"), REMOVE("Remove"),
    REMOVE_DATA("Remove and delete files"), COPY_TARGET("Copy job"), RETIRE_SOURCE("Finish move"),
    FINISH_IN_ORDER("Finish in Order"), SMART_SEEDING("Smart Seeding"), QUEUE_ORDER("Change queue order")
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
internal class ProtocolOperationReceiptOwner(private val capacity: Int = 256, requireJournal: Boolean = false) {
    data class Key(val profileId: String, val hash: String)
    class Ticket internal constructor(val key: Key, val generation: String?,
        val kind: ProtocolOperationKind, internal val sequence: Long)

    enum class Phase { POLICY_RUNNING, PREFLIGHT, POSSIBLE_WRITE, UNKNOWN, ACK_PENDING, REGISTRATION_ABSENT,
        RECONCILED_PRESENT, RECONCILED_ABSENT }

    enum class Reconciliation { RELEASED, SAVE_FAILED, NOT_CHECKABLE }

    data class Receipt(val ticket: Ticket, val phase: Phase) {
        val blocksWrites get() = phase != Phase.RECONCILED_PRESENT && phase != Phase.RECONCILED_ABSENT
        val canReconcile get() = phase == Phase.UNKNOWN || phase == Phase.ACK_PENDING ||
            phase == Phase.REGISTRATION_ABSENT

        fun description(): String {
            val action = ticket.kind.label
            return when (phase) {
                Phase.POLICY_RUNNING -> "$action is checking this transfer."
                Phase.PREFLIGHT -> "$action: checking the client before a request."
                Phase.POSSIBLE_WRITE -> "$action: request in progress."
                Phase.UNKNOWN -> "$action: the previous request may have reached this client. Its result is unknown."
                Phase.ACK_PENDING -> "$action: acknowledged, but the requested effect was not confirmed."
                Phase.REGISTRATION_ABSENT -> "Transfer removed. Downloaded-file deletion was requested but could not be independently verified. Check the files on the remote client."
                Phase.RECONCILED_PRESENT, Phase.RECONCILED_ABSENT -> {
                    val registration = if (phase == Phase.RECONCILED_PRESENT) "still registered" else "not registered"
                    val payload = if (ticket.kind == ProtocolOperationKind.REMOVE_DATA)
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
    private var lastSaved: List<Persisted>? = null
    private val v1Hash = Regex("[0-9a-f]{40}")
    var journalNeedsRead by mutableStateOf(requireJournal)
        private set

    @Synchronized fun receipt(key: Key): Receipt? = entries[key]

    /** Unresolved receipts of one exact profile that only a read-only check may release, oldest first. */
    @Synchronized fun checkable(profileId: String): List<Receipt> =
        entries.values.filter { it.ticket.key.profileId == profileId && it.canReconcile }
            .sortedBy { it.ticket.sequence }

    /** Restores unresolved receipts once per process; a request in flight at death becomes UNKNOWN. */
    @Synchronized fun attach(journal: Journal) {
        if (this.journal != null) return
        this.journal = journal
        journalNeedsRead = true
        retryJournalRead()
    }

    /** Reads the existing journal without rewriting, repairing or discarding its records. */
    @Synchronized fun retryJournalRead(): Boolean {
        if (!journalNeedsRead) return true
        val target = journal ?: return false
        val stored: List<Persisted>
        val restored = try {
            stored = target.load().toList()
            require(stored.size + entries.size <= capacity)
            val keys = entries.keys.toMutableSet()
            stored.mapIndexed { index, item ->
                val key = Key(item.profileId, item.hash)
                require(key.profileId.isNotBlank() && v1Hash.matches(key.hash) && keys.add(key))
                val kind = ProtocolOperationKind.valueOf(item.kind)
                val phase = when (val saved = Phase.valueOf(item.phase)) {
                    Phase.POSSIBLE_WRITE -> Phase.UNKNOWN
                    Phase.UNKNOWN, Phase.ACK_PENDING, Phase.REGISTRATION_ABSENT -> saved
                    else -> throw IllegalArgumentException("Unexpected persisted receipt phase")
                }
                Receipt(Ticket(key, null, kind, sequence + index + 1L), phase)
            }
        } catch (_: Exception) {
            return false
        }
        restored.forEach { entries[it.ticket.key] = it }
        sequence += restored.size
        lastSaved = stored
        journalNeedsRead = false
        return true
    }

    private fun saveJournal(replacing: Key, replacement: Receipt?): Boolean {
        if (journalNeedsRead) return false
        val target = journal ?: return true
        val unresolved = entries.values.sortedBy { it.ticket.sequence }.mapNotNull { existing ->
            val record = if (existing.ticket.key == replacing) replacement else existing
            record?.takeIf { it.phase == Phase.POSSIBLE_WRITE || it.canReconcile }?.let {
                Persisted(it.ticket.key.profileId, it.ticket.key.hash, it.ticket.kind.name, it.phase.name)
            }
        }
        if (unresolved == lastSaved) return true
        val saved = try { target.save(unresolved) } catch (_: Exception) { false }
        // A failed saver may have updated its in-process cache or disk. Require an actual
        // successful commit on the next attempt, even when the desired set repeats.
        lastSaved = if (saved) unresolved else null
        return saved
    }

    @Synchronized fun begin(key: Key, generation: String, kind: ProtocolOperationKind): Ticket? {
        require(generation.isNotBlank() && key.profileId.isNotBlank() && v1Hash.matches(key.hash))
        return acquire(key, generation, kind, Phase.PREFLIGHT)
    }

    /** Policies keep uncertainty in their own durable journals. This lease only prevents overlapping commands. */
    @Synchronized fun reservePolicy(profileId: String, hash: String, kind: ProtocolOperationKind): AutoCloseable? {
        val key = Key(profileId, hash.lowercase(java.util.Locale.ROOT))
        if (profileId.isBlank() || !v1Hash.matches(key.hash)) return null
        val ticket = acquire(key, null, kind, Phase.POLICY_RUNNING) ?: return null
        return AutoCloseable { cancel(ticket) }
    }

    private fun acquire(key: Key, generation: String?, kind: ProtocolOperationKind, phase: Phase): Ticket? {
        if (journalNeedsRead) return null
        if (entries[key]?.blocksWrites == true) return null
        if (kind == ProtocolOperationKind.QUEUE_ORDER && entries.values.any {
                it.blocksWrites && it.ticket.key.profileId == key.profileId && it.ticket.kind == kind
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
        // Journal first: without a durable record the write must not start.
        val pending = Receipt(ticket, Phase.POSSIBLE_WRITE)
        if (!saveJournal(ticket.key, pending)) return false
        entries[ticket.key] = pending
        return true
    }

    /** False means the existing fence is retained because this settlement could not be saved. */
    @Synchronized fun complete(ticket: Ticket, outcome: ClientOperationOutcome): Boolean {
        val current = entries[ticket.key] ?: return true
        if (current.ticket !== ticket || current.phase == Phase.POLICY_RUNNING ||
            current.canReconcile || !current.blocksWrites) return true
        val phase = if (!outcome.hash.equals(ticket.key.hash, ignoreCase = true)) Phase.UNKNOWN
        else when (outcome) {
            is ClientOperationOutcome.Verified, is ClientOperationOutcome.Refused -> null
            is ClientOperationOutcome.Uncertain -> Phase.UNKNOWN
            is ClientOperationOutcome.Pending ->
                if (outcome.registrationAbsent) Phase.REGISTRATION_ABSENT else Phase.ACK_PENDING
        }
        if (phase == null && current.phase == Phase.PREFLIGHT) {
            entries.remove(ticket.key)
            return true
        }
        val replacement = phase?.let { Receipt(ticket, it) }
        val saved = saveJournal(ticket.key, replacement)
        if (replacement != null) entries[ticket.key] = replacement
        else if (saved) entries.remove(ticket.key)
        else entries[ticket.key] = Receipt(ticket, Phase.UNKNOWN)
        return saved
    }

    @Synchronized fun cancel(ticket: Ticket) {
        val current = entries[ticket.key] ?: return
        if (current.ticket !== ticket) return
        when (current.phase) {
            Phase.POLICY_RUNNING, Phase.PREFLIGHT -> entries.remove(ticket.key)
            Phase.POSSIBLE_WRITE -> {
                val unknown = Receipt(ticket, Phase.UNKNOWN)
                saveJournal(ticket.key, unknown)
                entries[ticket.key] = unknown
            }
            else -> Unit
        }
    }

    /** A departing screen can revoke preflight, but only the operation can settle an in-flight write. */
    @Synchronized fun abandonPreflight(ticket: Ticket) {
        val current = entries[ticket.key] ?: return
        if (current.ticket === ticket && current.phase == Phase.PREFLIGHT) entries.remove(ticket.key)
    }

    /** The caller must have just made an exact read through its still-current authenticated generation. */
    @Synchronized fun reconcile(ticket: Ticket, present: Boolean): Reconciliation {
        val current = entries[ticket.key] ?: return Reconciliation.NOT_CHECKABLE
        if (current.ticket !== ticket || !current.canReconcile) return Reconciliation.NOT_CHECKABLE
        if (!saveJournal(ticket.key, replacement = null)) return Reconciliation.SAVE_FAILED
        entries[ticket.key] = Receipt(ticket, if (present) Phase.RECONCILED_PRESENT else Phase.RECONCILED_ABSENT)
        return Reconciliation.RELEASED
    }
}

internal object ProtocolOperationReceipts {
    val owner = ProtocolOperationReceiptOwner(requireJournal = true)

    /** Idempotent; call from every entry point that can start a typed command in a fresh process. */
    fun install(context: android.content.Context): ProtocolOperationReceiptOwner =
        owner.also { it.attach(SharedPreferencesReceiptJournal(context.applicationContext)) }
}

/** Device-local journal of unresolved typed-command receipts. Holds no credentials, names, paths or replies. */
internal class SharedPreferencesReceiptJournal(context: android.content.Context) :
    ProtocolOperationReceiptOwner.Journal {
    private val storeName = "chunks_protocol_receipts_v1"
    private val preferences = context.getSharedPreferences(storeName, android.content.Context.MODE_PRIVATE)
    private val directory = context.dataDir.resolve("shared_prefs")

    override fun load(): List<ProtocolOperationReceiptOwner.Persisted> {
        val raw = preferences.getString("entries", null)
        if (raw == null) {
            // Android can return empty preferences after an XML read error.
            // A journal that has written before always has an entries key, even when empty.
            check(listOf("$storeName.xml", "$storeName.xml.bak").all { name ->
                Files.notExists(directory.resolve(name).toPath(), LinkOption.NOFOLLOW_LINKS)
            }) { "The existing receipt journal could not be read" }
            return emptyList()
        }
        val array = org.json.JSONArray(raw)
        require(array.toString() == raw) { "The receipt journal is not a complete, canonical array" }
        return (0 until array.length()).map { index ->
            val row = array.getJSONObject(index)
            require(row.length() == 4)
            ProtocolOperationReceiptOwner.Persisted(
                row.get("p") as String, row.get("h") as String, row.get("k") as String, row.get("s") as String)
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
