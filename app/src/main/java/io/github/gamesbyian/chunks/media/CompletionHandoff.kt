package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.storage.ExactPreferenceRecord
import io.github.gamesbyian.chunks.model.NumericAddress
import io.github.gamesbyian.chunks.CompletionWebhook.Delivery
import io.github.gamesbyian.chunks.normalServiceBase
import io.github.gamesbyian.chunks.MAX_DISPATCHES
import io.github.gamesbyian.chunks.fullDispatchHistories
import io.github.gamesbyian.chunks.DispatchHistory
import io.github.gamesbyian.chunks.encodeDispatchIds
import io.github.gamesbyian.chunks.retainDispatches

import android.content.Context
import android.util.Base64
import io.github.gamesbyian.chunks.AndroidKeystoreSealingKeys
import io.github.gamesbyian.chunks.DeviceTransferConditions
import io.github.gamesbyian.chunks.LocalCompletionWatches
import io.github.gamesbyian.chunks.PortableCompletionTemplate
import io.github.gamesbyian.chunks.SealedBlob
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O093 / F12.08: opt-in automatic handoff of completed transfers on one saved typed client to one Sonarr or Radarr.
 *
 * A rule binds one saved client, one authenticated manager (its API key sealed with the Android Keystore) and one
 * folder mapping from the client's view to the manager's. Checks run beside the typed-client policy loop, so only
 * while Chunks is open and that client is verified. The first check records what is already complete and hands off
 * nothing. Later, a transfer whose selected data the client reports fully downloaded (not checking, moving or in
 * error) is handed off once: its folder is mapped, a record and the sent hash are committed, and
 * [MediaManagerImport] asks the manager for one copy-only scan with exact command readback. A lost reply stays
 * uncertain and is never resent. Items outside the mapped folder are recorded and never sent. Nothing deletes or
 * moves the seeding files.
 *
 * A webhook rule can also cover this device's own downloads ([Rule.device]). Those come from the running engine
 * through [Runner.tickDevice], each after a fresh check that its selected files are verified.
 *
 * A webhook rule can announce errors instead of completions ([Rule.onError]). A failure is claimed on disk before
 * it is sent, once until the transfer has worked again, and at most once an hour for one transfer.
 */
internal object CompletionHandoff {
    const val MAX_PER_CHECK = 2
    const val MAX_JOURNAL = 200
    const val MAX_KNOWN = 50_000
    /** In place of a saved client's ID and binding: this device's own engine. */
    const val DEVICE = "this-device"
    private const val RETRY_MS = 10L * 60_000
    private const val MAX_RETRY_MS = 6L * 60 * 60_000
    private val MATCH_WORD_SEPARATOR = Regex("\\s+")

    data class Rule(
        val id: String,
        val profileId: String,
        /** [clientBinding] of the saved client when the rule was made: an edited endpoint or account pauses it. */
        val clientBinding: String,
        /** The manager, or null for a Plex library ([plexSection]) or a webhook receiver at [address] pinned to [pins]. */
        val kind: MediaManagerKind?,
        val address: String,
        /** Absolute POSIX folder as the client reports it (adapters report only POSIX folders). */
        val clientRoot: String,
        /** The same folder as the manager sees it. */
        val managerRoot: String,
        /** Hashes complete or seen as complete; null until the first check records the client as it is. */
        val known: List<String>? = null,
        val nextDueMillis: Long = 0,
        val failures: Int = 0,
        val lastIssue: String? = null,
        /** Webhook only: the receiver name and the public addresses reviewed at setup. */
        val label: String = "",
        val pins: List<String> = emptyList(),
        /** Plex only: the library section whose folders contain [managerRoot], found at setup. */
        val plexSection: Int? = null,
        val omitTime: Boolean = false,
        /** Checked once when a completion is seen, as for notices. An unmet or unknown condition uses the event up. */
        val conditions: LocalCompletionWatches.Rule? = null,
        /** Webhook only: announce transfers that stop with an error. [known] then holds the ones already failing. */
        val onError: Boolean = false,
        /** O113: something Chunks does on this device instead of sending. [label] is then its name or the Collection. */
        val here: Here? = null,
        /** Only transfers with this name or label. Others are passed over without a record. */
        val match: Match? = null,
        /** Manager only: the category that manager watches on this client, so it imports those by itself. They are passed over. */
        val managed: String? = null
    ) {
        init {
            require((conditions == null || supported(conditions)) && (!onError || kind == null && plexSection == null))
            require(here == null || kind == null && plexSection == null && label.isNotBlank())
            require(match?.label == null || profileId != DEVICE)
            require(managed == null || kind != null && managed.isNotBlank() && !managed.equals(match?.label, ignoreCase = true))
        }
        val webhook get() = kind == null && plexSection == null && here == null
        /** For every download on this device, a webhook or [here]. It has no client folder. */
        val device get() = profileId == DEVICE
        override fun toString() = "Completion handoff rule (redacted)"
    }

    enum class Here { NOTICE, COLLECTION }

    /** Every word of [words] is in the transfer's name, and the client gives it exactly [label] as category, tag or label. */
    data class Match(val words: String? = null, val label: String? = null) {
        init { require((words != null || label != null) && listOfNotNull(words, label).all { it.isNotBlank() && it.length <= 100 }) }
        private val terms = words?.trim()?.split(MATCH_WORD_SEPARATOR).orEmpty()
        fun name(name: String) = terms.all { name.contains(it, ignoreCase = true) }
        override fun toString() = "Transfer match (redacted)"
    }

    enum class State(val wire: String, private val descriptionMessage: Message, val open: Boolean = false) {
        SENDING("sending", message("media.completion_handoff.sending", "Sending"), open = true),
        ACCEPTED("accepted", message("media.completion_handoff.scan_accepted_not_yet_finished", "Scan accepted, not yet finished")),
        COMPLETED("completed", message("media.completion_handoff.scan_finished", "Scan finished")),
        FAILED("failed", message("media.completion_handoff.scan_failed_not_sent_again", "Scan failed. Not sent again")),
        REFUSED("refused", message("media.completion_handoff.refused_by_the_manager_not_sent_again",
            "Refused by the manager. Not sent again")),
        DELIVERED("delivered", message("media.completion_handoff.receiver_acknowledged", "Receiver acknowledged")),
        UNACKNOWLEDGED("unacknowledged", message("media.completion_handoff.receiver_did_not_acknowledge_not_sent_again",
            "Receiver did not acknowledge. Not sent again")),
        EARLIER("earlier", message("media.completion_handoff.already_requested_earlier_for_this_folder",
            "Already requested earlier for this folder")),
        UNMAPPED("unmapped", message("media.completion_handoff.not_sent_outside_the_mapped_folder", "Not sent: outside the mapped folder")),
        CONDITIONS("conditions", message("media.completion_handoff.not_sent_the_conditions_were_not_met",
            "Not sent: the conditions were not met")),
        UNCERTAIN("uncertain", message("media.completion_handoff.not_confirmed_not_sent_again_check_the",
            "Not confirmed. Not sent again; check the manager"), open = true),
        NOTIFIED("notified", message("media.completion_handoff.notified_on_this_device", "Notified on this device")),
        COLLECTED("collected", message("media.completion_handoff.added_to_the_collection", "Added to the Collection")),
        PLEX_ACCEPTED("plex_accepted", message("media.completion_handoff.plex_accepted_the_scan_request_plex_does",
            "Plex accepted the scan request. Plex does not report its result"));
        val description: String get() = descriptionMessage.text
    }

    data class Record(val key: String, val ruleId: String, val hash: String, val state: State, val atMillis: Long,
                      val commandId: Long? = null, val scanBinding: String? = null,
                      val webhookAt: Long? = null, val omitTime: Boolean = false, val device: Boolean = false,
                      /** [hash] is then [failureKey], which does not reveal the transfer. */
                      val error: Boolean = false) {
        fun reservedBody() = webhookAt?.let { webhookBody(ruleId, hash, it, omitTime, device, error) }
    }

    /** Only the conditions of a saved completion template. Its other choices belong to notices. */
    fun supported(rule: LocalCompletionWatches.Rule) = !rule.onError && !rule.offerHandoff &&
        rule.name == LocalCompletionWatches.Rule.SUGGESTED_NAME && rule != LocalCompletionWatches.Rule.DEFAULT

    fun clientBinding(p: io.github.gamesbyian.chunks.RememberedRemoteProtocolProfiles.Profile) = sha256("handoff-client-v1" +
        "\u0000${p.backend.name}\u0000${p.credentials.endpoint}\u0000${p.credentials.username}\u0000${p.delugeDaemonHostId}")

    /** The webhook event ID and idempotency key: stable per rule and transfer, revealing neither. */
    fun eventId(ruleId: String, hash: String) = sha256("chunks.webhook.remote.v1:$ruleId:$hash")

    /** Use the reservation time, even when a much later response changes the receipt time. */
    fun webhookBody(ruleId: String, hash: String, at: Long, omitTime: Boolean = false, device: Boolean = false,
                    error: Boolean = false) =
        "{\"event\":\"${if (error) { if (device) "transfer_error" else "remote_transfer_error" }
            else if (device) "selected_files_verified_complete" else "remote_transfer_complete"}\"," +
            (if (omitTime) "" else "\"time\":\"${java.time.Instant.ofEpochMilli(at)}\",") +
            "\"id\":\"${eventId(ruleId, hash)}\"}"

    /** One failure of one transfer. The hour bounds how often a transfer that keeps failing can be announced. */
    internal fun failureKey(hash: String, at: Long) = sha256("handoff-error-v1\u0000$hash\u0000${at / 3_600_000}").take(40)

    fun recordKey(ruleId: String, hash: String) = sha256("handoff-item-v1\u0000$ruleId\u0000$hash")

    // Bind a later read to this request without retaining the transfer name or scan path in history.
    private fun scanBinding(rule: Rule, key: String, id: Long, path: String) =
        sha256(listOf("scan-v1", key, rule.clientBinding, rule.kind?.name.orEmpty(), rule.address,
            rule.managerRoot, id.toString(), path).joinToString("\u0000"))

    private fun scanState(state: MediaManagerImport.CommandState) = when (state) {
        MediaManagerImport.CommandState.COMPLETED -> State.COMPLETED
        MediaManagerImport.CommandState.FAILED, MediaManagerImport.CommandState.ABORTED,
        MediaManagerImport.CommandState.CANCELLED -> State.FAILED
        else -> State.ACCEPTED
    }

    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).toHexString()

    /**
     * The client reports every selected byte present and the job seeding, or idle where the adapter reports a data
     * error separately. Transmission keeps a stopped job with a local data error as stopped, so there only seeding counts.
     */
    fun complete(t: ClientTorrent, kind: io.github.gamesbyian.chunks.rpc.TorrentClientKind): Boolean =
        t.hash.matches(HASH) && finished(t, kind)

    /** [complete] without the v1 hash requirement, for counting only. */
    fun finished(t: ClientTorrent, kind: io.github.gamesbyian.chunks.rpc.TorrentClientKind): Boolean =
        t.totalBytes != null && t.totalBytes > 0 && t.completedBytes == t.totalBytes &&
            (t.runState == ClientRunState.SEEDING || kind != io.github.gamesbyian.chunks.rpc.TorrentClientKind.TRANSMISSION &&
                (t.runState == ClientRunState.STOPPED || t.runState == ClientRunState.QUEUED))

    private val HASH = Regex("[0-9a-f]{40}")
    /** What the saved record names: both digests of a v2 or hybrid job, never the short locator its client lists it by. */
    private val ClientTorrent.recordId: String get() = reportedBep52?.identity?.storedIdentity() ?: hash
    /** Records saved before December 25 name such a job by its locator. It still counts as handled. */
    private fun ClientTorrent.recordedIn(ids: Collection<String>) = recordId in ids || hash in ids
    private fun validRecordId(id: String) = id.matches(HASH) || id.matches(Regex("[0-9a-f]{64}")) ||
        io.github.gamesbyian.chunks.model.TorrentIdentity.decode(id)?.let { it.v1 != null && it.v2 != null } == true
    /** States that show a transfer is past its error. Checking and unknown ones do not. */
    private val WORKING = setOf(ClientRunState.DOWNLOADING, ClientRunState.SEEDING, ClientRunState.QUEUED,
        ClientRunState.METADATA, ClientRunState.STOPPED)
    private val inFlight = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * The payload path as the manager sees it, or null when it is not inside [Rule.clientRoot]. Separators after the
     * root follow the manager root's style. Traversal segments are refused.
     */
    fun mapPath(rule: Rule, t: ClientTorrent): String? {
        val parts = relativeParts(rule, t) ?: return null
        val managerRoot = MediaManagerImport.normalPath(rule.managerRoot) ?: return null
        val separator = if (managerRoot.startsWith('/')) "/" else "\\"
        return MediaManagerImport.normalPath(managerRoot + separator + parts.joinToString(separator))
    }

    /**
     * rTorrent lists a multi-file job with its own folder, not the folder that holds it. Read the job again to learn
     * which one it is. A job whose folder was renamed has no known payload name, so it maps nowhere. Null when the job
     * is no longer complete.
     */
    private suspend fun placed(rule: Rule, listed: ClientTorrent, client: TorrentClient): ClientTorrent? {
        if (client.kind != io.github.gamesbyian.chunks.rpc.TorrentClientKind.RTORRENT) return listed
        val folder = listed.downloadDirectory?.trimEnd('/') ?: return listed
        val root = rule.clientRoot.trimEnd('/', '\\')
        val nowhere = listed.copy(downloadDirectory = "")
        if (folder != root && !folder.startsWith("$root/")) return nowhere
        val exact = client.torrent(listed.hash)?.takeIf { complete(it, client.kind) } ?: return null
        val now = exact.downloadDirectory ?: return nowhere
        // A different folder than listed is the parent, or a move that the next check sees whole.
        if (now.trimEnd('/') != folder) return exact.takeIf { "${now.trimEnd('/')}/${exact.name}" == folder }
        return if (client.files(listed.hash).singleOrNull()?.path == exact.name) exact else nowhere
    }

    /** The job's own payload below [Rule.clientRoot], as path segments, or null when it is not strictly inside. */
    fun relativeParts(rule: Rule, t: ClientTorrent): List<String>? {
        val folder = t.downloadDirectory ?: return null
        // Only the job's own payload, never the folder that holds other jobs.
        if (t.name.isBlank() || t.name == "." || t.name == ".." || t.name.any { it == '/' || it == '\\' || it.isISOControl() }) return null
        val payload = folder.trimEnd('/', '\\') + "/" + t.name
        val root = rule.clientRoot.trimEnd('/', '\\')
        if (root.isEmpty() || !payload.startsWith(root) || payload.length <= root.length + 1 || payload[root.length] != '/') return null
        val parts = payload.substring(root.length + 1).split('/', '\\').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.any { it == "." || it == ".." }) return null
        return parts
    }

    /** Whether [t] is in the rule's folder. A rule that only acts here may cover the whole client. */
    private fun covers(rule: Rule, t: ClientTorrent) = rule.here != null && rule.clientRoot.isEmpty() || relativeParts(rule, t) != null

    /** Null when the client did not say which labels the transfer has. */
    private suspend fun matches(rule: Rule, t: ClientTorrent, client: TorrentClient): Boolean? {
        if (rule.match?.name(t.name) == false) return false
        val label = rule.match?.label
        if (label == null && rule.managed == null) return true
        val fields = client.labels(t.hash) ?: return null
        fun has(name: String) = fields.any { field -> field.values.any { it.equals(name, ignoreCase = true) } }
        return (label == null || has(label)) && (rule.managed == null || !has(rule.managed))
    }

    /** One process-wide lock for every read-modify-write; any unreadable part blocks dispatch until reset. */
    class Store internal constructor(context: Context, private val keys: SealingKeys) {
        constructor(context: Context) : this(context, AndroidKeystoreSealingKeys(ALIAS))

        private val prefs = context.applicationContext.getSharedPreferences("chunks_completion_handoff_v1", Context.MODE_PRIVATE)

        // SharedPreferences remains the authority. Reuse a decode only after reading the exact
        // current preference value, including during checks against changes from another Store.
        private val savedRules = ExactPreferenceRecord(prefs, K_RULES, "[]") { source ->
            val json = JSONArray(source)
            (0 until json.length()).map { decodeRule(json.getJSONObject(it)) }
        }
        private val savedJournal = ExactPreferenceRecord(prefs, K_JOURNAL, "[]") { source ->
            val json = JSONArray(source)
            (0 until json.length()).map { decodeRecord(json.getJSONObject(it)) }
        }
        private val savedDispatches = ExactPreferenceRecord(prefs, K_SENT, "{}") { source ->
            DispatchHistory.decode(source, ::validRecordId)
        }

        fun rulesOrNull(): List<Rule>? = synchronized(LOCK) { savedRules.read() }
        fun rules(): List<Rule> = rulesOrNull().orEmpty()

        fun journalOrNull(): List<Record>? = synchronized(LOCK) { savedJournal.read() }
        fun journal(): List<Record> = journalOrNull().orEmpty()

        private fun sentOrNull(): DispatchHistory? = savedDispatches.read()

        fun readable(): Boolean = synchronized(LOCK) {
            rulesOrNull() != null && dispatchHistoryReadable()
        }

        internal fun dispatchHistoryReadable(): Boolean = synchronized(LOCK) {
            journalOrNull() != null && sentOrNull() != null
        }

        /** The rule's API key, or null when it cannot be opened (the person signs in again by replacing the rule). */
        fun apiKey(ruleId: String): String? = synchronized(LOCK) {
            if (ruleId in rejected) return@synchronized null
            val packed = prefs.getString(K_KEY + ruleId, null) ?: return@synchronized null
            try {
                val key = keys.decryptionKey() ?: return@synchronized null
                String(SealedBlob.open(key, Base64.decode(packed, Base64.NO_WRAP)), Charsets.UTF_8)
            } catch (_: Exception) { null }
        }

        /** Adds a new rule with its sealed key. Refused when the key cannot be sealed: nothing is kept in plain text. */
        fun add(rule: Rule, apiKey: String): Boolean = synchronized(LOCK) {
            if (!readable()) return@synchronized false
            val all = rules()
            if ((rule.device || rule.onError) && !rule.webhook && rule.here == null) return@synchronized false
            if (rule.id in rejected || all.size >= MAX_RULES || all.any { it.id == rule.id }) return@synchronized false
            val sealed = if (rule.here != null) null else try {
                Base64.encodeToString(SealedBlob.seal(keys.encryptionKey(), apiKey.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
            } catch (_: Exception) { return@synchronized false }
            val fresh = rule.copy(known = null, nextDueMillis = 0, failures = 0, lastIssue = null)
            val saved = write { putString(K_KEY + rule.id, sealed).putString(K_RULES, encodeRules(all + fresh)) }
            if (saved && rulesOrNull() == all + fresh) return@synchronized true
            // commit(false) may already have published both values in the process cache.
            // Restore the previous grant set before another writer can flush that cache.
            write { remove(K_KEY + rule.id).putString(K_RULES, encodeRules(all)) }
            if (rulesOrNull()?.any { it.id == rule.id } != false) rejected.add(rule.id)
            false
        }

        /**
         * Changes where and when [reviewed] sends, keeping what it already handled, so nothing is sent twice. Its client
         * and event stay. [apiKey] replaces the sealed key, and null keeps it. Refused when the rule changed meanwhile.
         */
        fun change(reviewed: Rule, next: Rule, apiKey: String?): Boolean = synchronized(LOCK) {
            if (!readable()) return@synchronized false
            val all = rules()
            val saved = all.singleOrNull { it.id == reviewed.id } ?: return@synchronized false
            fun setup(rule: Rule) = rule.copy(known = null, nextDueMillis = 0, failures = 0, lastIssue = null)
            if (setup(saved) != setup(reviewed) || next.id != saved.id || next.profileId != saved.profileId ||
                next.kind != saved.kind || (next.plexSection == null) != (saved.plexSection == null) ||
                next.onError != saved.onError || next.here != saved.here) return@synchronized false
            // A saved key goes only to the address it was entered for.
            if (apiKey == null && next.address != saved.address) return@synchronized false
            // Another account's transfers, or failures in another folder, are first recorded as they are.
            val restart = next.clientBinding != saved.clientBinding || next.onError && next.clientRoot != saved.clientRoot
            val changed = setup(next).copy(known = if (restart) null else saved.known)
            val wanted = all.map { if (it == saved) changed else it }
            val packed = prefs.getString(K_KEY + saved.id, null)
            val sealed = if (apiKey == null || next.here != null) packed else try {
                Base64.encodeToString(SealedBlob.seal(keys.encryptionKey(), apiKey.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
            } catch (_: Exception) { return@synchronized false }
            if (write { putString(K_KEY + saved.id, sealed).putString(K_RULES, encodeRules(wanted)) } && rulesOrNull() == wanted)
                return@synchronized true
            // As in [add]: a failed commit can already be in the process cache.
            write { putString(K_KEY + saved.id, packed).putString(K_RULES, encodeRules(all)) }
            false
        }

        fun remove(ruleId: String): Boolean = synchronized(LOCK) {
            val all = rulesOrNull() ?: return@synchronized false
            write { remove(K_KEY + ruleId).putString(K_RULES, encodeRules(all.filter { it.id != ruleId })) }
        }

        /** Saves a check's outcome only if the rule was not edited or removed meanwhile. */
        fun advance(expected: Rule, next: Rule): Boolean = synchronized(LOCK) {
            val all = rulesOrNull() ?: return@synchronized false
            if (all.none { it == expected }) return@synchronized false
            if (expected == next) return@synchronized true
            write { putString(K_RULES, encodeRules(all.map { if (it == expected) next else it })) }
        }

        fun sent(ruleId: String, hash: String, legacyHash: String = hash): Boolean = synchronized(LOCK) {
            val sent = sentOrNull() ?: return@synchronized true
            val journal = journalOrNull() ?: return@synchronized true
            if (sent.contains(ruleId, hash) || (legacyHash != hash && sent.contains(ruleId, legacyHash)))
                return@synchronized true
            if (journal.isEmpty()) return@synchronized false
            val key = recordKey(ruleId, hash)
            val legacyKey = if (legacyHash == hash) key else recordKey(ruleId, legacyHash)
            journal.any { it.key == key || it.key == legacyKey }
        }

        /** Commit the record and the sent hash before anything leaves the device. Open records are never trimmed. */
        fun begin(record: Record): Boolean = synchronized(LOCK) {
            val current = journalOrNull() ?: return@synchronized false
            val sent = retained(current) ?: return@synchronized false
            if (sent[record.ruleId].orEmpty().size >= MAX_DISPATCHES) return@synchronized false
            if (current.any { it.key == record.key } || sent[record.ruleId].orEmpty().contains(record.hash)) return@synchronized false
            val open = current.filter { it.state.open }
            if (open.size >= MAX_OPEN) return@synchronized false
            val next = listOf(record) + open + current.filter { !it.state.open }.take(maxOf(0, MAX_JOURNAL - open.size - 1))
            sent[record.ruleId] = listOf(record.hash) + sent[record.ruleId].orEmpty()
            write { putString(K_JOURNAL, encodeJournal(next)).putString(K_SENT, encodeDispatchIds(sent)) }
        }

        fun settle(key: String, state: State, at: Long, commandId: Long?, scanBinding: String? = null): Boolean = synchronized(LOCK) {
            val current = journalOrNull() ?: return@synchronized false
            write { putString(K_JOURNAL, encodeJournal(current.map {
                if (it.key == key) it.copy(state = state, atMillis = at, commandId = commandId ?: it.commandId, scanBinding = scanBinding ?: it.scanBinding) else it
            })) }
        }

        fun finishScan(rule: Rule, expected: Record, result: State, at: Long): Boolean = synchronized(LOCK) {
            if (expected.state != State.ACCEPTED || expected.scanBinding == null ||
                result !in setOf(State.COMPLETED, State.FAILED) || expected.ruleId != rule.id ||
                rules().singleOrNull { it.id == rule.id } != rule ||
                journal().singleOrNull { it.key == expected.key } != expected) return@synchronized false
            settle(expected.key, result, at, expected.commandId)
        }

        /** A record left Sending by an earlier process can have been sent: it becomes Not confirmed. */
        fun settleStale(): Boolean = synchronized(LOCK) {
            val current = journalOrNull() ?: return@synchronized false
            if (current.none { it.state == State.SENDING && it.key !in inFlight }) return@synchronized true
            write { putString(K_JOURNAL, encodeJournal(current.map {
                if (it.state == State.SENDING && it.key !in inFlight) it.copy(state = State.UNCERTAIN) else it
            })) }
        }

        /** Nothing was sent: forget the record so a later check can try again. */
        fun withdraw(record: Record): Boolean = synchronized(LOCK) {
            val current = journalOrNull() ?: return@synchronized false
            val sent = sentOrNull()?.ordered?.toMutableMap() ?: return@synchronized false
            sent[record.ruleId] = sent[record.ruleId].orEmpty().filter { it != record.hash }
            write { putString(K_JOURNAL, encodeJournal(current.filter { it.key != record.key })).putString(K_SENT, encodeDispatchIds(sent)) }
        }

        /** Remove finished records, or with [includeUnconfirmed] all, of [rules] or of every rule. Sent hashes stay, so nothing is resent. */
        fun clear(includeUnconfirmed: Boolean, device: Boolean = false, rules: Set<String>? = null): Boolean = synchronized(LOCK) {
            if (inFlight.isNotEmpty()) return@synchronized false
            val current = journalOrNull() ?: return@synchronized false
            val sent = retained(current) ?: return@synchronized false
            write {
                putString(K_JOURNAL, encodeJournal(current.filter { it.device != device || rules != null && it.ruleId !in rules ||
                    it.state.open && !includeUnconfirmed }))
                    .putString(K_SENT, encodeDispatchIds(sent))
            }
        }

        /** For an unreadable store only: remaining rules start again from the client as it is. */
        fun reset(): Boolean = synchronized(LOCK) {
            if (inFlight.isNotEmpty()) return@synchronized false
            val rules = rulesOrNull()?.map { it.copy(known = null, nextDueMillis = 0, failures = 0, lastIssue = null) }
            val editor: android.content.SharedPreferences.Editor.() -> android.content.SharedPreferences.Editor = {
                putString(K_JOURNAL, "[]").putString(K_SENT, "{}").putString(K_RULES, encodeRules(rules.orEmpty()))
            }
            if (rules == null) write { prefs.all.keys.filter { it.startsWith(K_KEY) }.forEach { remove(it) }; editor() }
            else write(editor)
        }

        private fun write(block: android.content.SharedPreferences.Editor.() -> android.content.SharedPreferences.Editor) =
            try { prefs.edit().block().commit() } catch (_: RuntimeException) { false }

        private fun encodeRules(rules: List<Rule>) = JSONArray().apply {
            rules.forEach { r ->
                put(JSONObject().put("id", r.id).put("profile", r.profileId)
                    .put("kind", r.kind?.name ?: r.here?.name ?: if (r.plexSection != null) PLEX else WEBHOOK).put("address", r.address)
                    .put("binding", r.clientBinding).put("client", r.clientRoot).put("manager", r.managerRoot).put("due", r.nextDueMillis)
                    .put("failures", r.failures).apply {
                        r.known?.let { put("known", JSONArray(it)) }
                        r.lastIssue?.let { put("issue", it) }
                        if (r.webhook) put("label", r.label).put("pins", JSONArray(r.pins)).put("omitTime", r.omitTime)
                        if (r.here != null) put("label", r.label)
                        r.match?.let { put("match", JSONObject().put("words", it.words).put("label", it.label)) }
                        r.managed?.let { put("managed", it) }
                        r.plexSection?.let { put("section", it) }
                        r.conditions?.let { put("conditions", PortableCompletionTemplate.encode(it)) }
                        if (r.onError) put("onError", true)
                    })
            }
        }.toString()

        private fun decodeRule(o: JSONObject) = Rule(o.getString("id"), o.getString("profile"), o.getString("binding"),
            o.getString("kind").let { kind -> if (kind == WEBHOOK || kind == PLEX || Here.entries.any { it.name == kind }) null else MediaManagerKind.valueOf(kind) }, o.getString("address"),
            o.getString("client"), o.getString("manager"),
            o.optJSONArray("known")?.let { a -> (0 until a.length()).map { a.getString(it) } },
            o.getLong("due"), o.getInt("failures"), if (o.has("issue")) o.getString("issue") else null,
            o.optString("label"), o.optJSONArray("pins")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
            if (o.getString("kind") == PLEX) o.getInt("section") else null,
            if (o.has("omitTime")) o.get("omitTime") as Boolean else false,
            if (o.has("conditions")) requireNotNull(PortableCompletionTemplate.decode(o.getString("conditions"))) else null,
            if (o.has("onError")) o.get("onError") as Boolean else false,
            Here.entries.firstOrNull { it.name == o.getString("kind") },
            o.optJSONObject("match")?.let { Match(it.opt("words") as? String, it.opt("label") as? String) },
            if (o.has("managed")) o.get("managed") as String else null)

        private fun encodeJournal(records: List<Record>) = JSONArray().apply {
            records.forEach { r ->
                put(JSONObject().put("key", r.key).put("rule", r.ruleId).put("hash", r.hash).put("state", r.state.wire)
                    .put("at", r.atMillis).apply { r.commandId?.let { put("command", it) }
                        r.webhookAt?.let { put("webhookAt", it).put("omitTime", r.omitTime) }
                        if (r.device) put("device", true)
                        if (r.error) put("error", true)
                        r.scanBinding?.let { put("scanBinding", it) } })
            }
        }.toString()

        private fun decodeRecord(o: JSONObject) = Record(o.getString("key"), o.getString("rule"),
            o.getString("hash").also { require(validRecordId(it)) }, State.entries.single { it.wire == o.getString("state") },
            o.getLong("at"), if (o.has("command")) o.getLong("command") else null,
            (o.opt("scanBinding") as? String)?.takeIf { it.matches(Regex("[0-9a-f]{64}")) },
            if (o.has("webhookAt")) o.getLong("webhookAt") else null,
            if (o.has("webhookAt")) o.get("omitTime") as Boolean else false,
            if (o.has("device")) o.get("device") as Boolean else false,
            if (o.has("error")) o.get("error") as Boolean else false)

        private fun retained(records: List<Record>) = sentOrNull()?.let { sent ->
            retainDispatches(sent.ordered, records.map { it.ruleId to it.hash })
        }

        /** Called after stale attempts settle, so the worker sees the current retained receipts. */
        internal fun fullHistories(): Set<String> = synchronized(LOCK) { capacity(journalOrNull(), sentOrNull()) }

        internal class Overview(
            val rules: List<Rule>, val journal: List<Record>, val readable: Boolean, val full: Set<String>
        )

        internal fun overview(): Overview = synchronized(LOCK) {
            val rules = rulesOrNull()
            val journal = journalOrNull()
            val sent = sentOrNull()
            Overview(rules ?: emptyList(), journal.orEmpty(), rules != null && journal != null && sent != null,
                capacity(journal, sent))
        }

        private fun capacity(journal: List<Record>?, sent: DispatchHistory?): Set<String> =
            if (journal == null || sent == null) emptySet()
            else fullDispatchHistories(sent.ordered, journal.map { it.ruleId to it.hash })

        internal companion object {
            /** Persisted alias; changing it strands every saved manager key. */
            const val ALIAS = "chunks_completion_handoff_key_v1"
            private val LOCK = Any()
            private val rejected = mutableSetOf<String>()
            private const val K_RULES = "rules"
            private const val K_JOURNAL = "journal"
            private const val K_SENT = "sent"
            private const val K_KEY = "key:"
            private const val WEBHOOK = "WEBHOOK"
            private const val PLEX = "PLEX"
            private const val MAX_RULES = 20
            private const val MAX_OPEN = 50
        }
    }

    class Runner(
        private val store: Store,
        private val importer: (MediaManagerKind) -> MediaManagerImport,
        private val clock: () -> Long = System::currentTimeMillis,
        private val webhook: io.github.gamesbyian.chunks.CompletionWebhook = io.github.gamesbyian.chunks.CompletionWebhook(),
        private val plex: PlexLibraryScan = PlexLibraryScan(),
        private val device: () -> DeviceTransferConditions = { DeviceTransferConditions(null, null, null, null) },
        /** Posts one notice for a [Here.NOTICE] rule. False when Android or a privacy lock keeps it back. */
        private val notify: (Rule) -> Boolean = { false },
        /** Adds one transfer to the Collection of a [Here.COLLECTION] rule. Adding again changes nothing. */
        private val collect: (Rule, String, () -> Boolean) -> Boolean = { _, _, _ -> false }
    ) {
        /** A rule that only acts here keeps no secret. */
        private fun secretOf(rule: Rule) = if (rule.here != null) "" else store.apiKey(rule.id)
        private fun unmet(rule: Rule, bytes: Long?) = rule.conditions?.permits(bytes, device) == false

        /**
         * One pass over [profileId]'s rules for the saved client whose [clientBinding] is [binding]. Returns the
         * number of scan requests attempted.
         */
        suspend fun tick(profileId: String, binding: String, ownerCurrent: () -> Boolean, client: () -> TorrentClient): Int {
            if (!ownerCurrent()) return 0
            val now = clock()
            val due = store.rules().filter { it.profileId == profileId && now >= it.nextDueMillis }
            if (due.isEmpty() || !store.dispatchHistoryReadable()) return 0
            store.settleStale()
            for (rule in due.filter { it.clientBinding != binding }) {
                // A different server or account under the same saved name: nothing is sent until set up again.
                store.advance(rule, rule.copy(lastIssue = CLIENT_CHANGED, nextDueMillis = clock() + MAX_RETRY_MS))
            }
            val full = store.fullHistories()
            val eligible = due.filter { it.clientBinding == binding && it.id !in full }
            if (eligible.isEmpty()) return 0
            val torrentClient = client()
            val listed = torrentClient.torrents()
            if (!ownerCurrent()) return 0
            val completeNow by lazy(LazyThreadSafetyMode.NONE) { listed.filter { complete(it, torrentClient.kind) } }
            val initialKnown by lazy(LazyThreadSafetyMode.NONE) {
                completeNow.asSequence().map { it.recordId }.distinct().take(MAX_KNOWN + 1).toList()
            }
            val listedHashes by lazy(LazyThreadSafetyMode.NONE) {
                buildSet {
                    for (row in listed) {
                        add(row.hash)
                        add(row.recordId)
                    }
                }
            }
            var attempted = 0
            for (rule in eligible) {
                fun current() = ownerCurrent() && store.rules().any { it == rule }
                if (!current()) return attempted
                val known = rule.known?.toMutableSet()
                if (rule.onError) {
                    val rows = mutableListOf<DeviceTransfer>()
                    for (row in listed) {
                        if (!row.hash.matches(HASH) || !covers(rule, row)) continue
                        val failing = row.runState == ClientRunState.ERROR
                        // A first check records every failure. Later a transfer that does not match stays unknown.
                        if (failing && known != null && !row.recordedIn(known) && matches(rule, row, torrentClient) != true) continue
                        // One that failed before this change stays claimed under the name it was claimed with.
                        rows += DeviceTransfer(if (known != null && row.hash in known) row.hash else row.recordId,
                            finished = false, running = row.runState in WORKING, row.totalBytes, failing)
                    }
                    attempted += failures(rule, rows, known, ownerCurrent) { true }
                    continue
                }
                if (known == null) {
                    // First check: what is complete now is recorded, not handed off.
                    store.advance(rule, if (initialKnown.size <= MAX_KNOWN) rule.copy(known = initialKnown)
                        else rule.copy(lastIssue = tr("media.completion_handoff.this_client_lists_too_many_completed_transfers",
                            "This client lists too many completed transfers."), nextDueMillis = clock() + MAX_RETRY_MS))
                    continue
                }
                val handled = mutableSetOf<String>()
                var issue: String? = null
                for (row in completeNow) {
                    if (attempted >= MAX_PER_CHECK || issue != null || !current()) break
                    if (row.recordedIn(known) || store.sent(rule.id, row.recordId, row.hash)) continue
                    val matched: Boolean?
                    val t = try {
                        val found = if (rule.clientRoot.isEmpty()) row else placed(rule, row, torrentClient) ?: continue
                        matched = matches(rule, found, torrentClient)
                        found
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // The client stopped answering: nothing was recorded, so a later check reads it again.
                        break
                    }
                    // The client did not report a folder: nothing is known yet, so nothing is recorded.
                    if (t.downloadDirectory == null && rule.clientRoot.isNotEmpty()) continue
                    if (matched == null) { issue = tr("media.completion_handoff.the_client_did_not_report_labels_so",
                        "The client did not report labels, so nothing was done. Chunks tries again later."); break }
                    if (!matched) { handled += t.recordId; continue }
                    val at = clock()
                    val initial = Record(recordKey(rule.id, t.recordId), rule.id, t.recordId, State.SENDING, at,
                        webhookAt = at.takeIf { rule.webhook }, omitTime = rule.webhook && rule.omitTime)
                    val path = if (rule.webhook || rule.here != null) "".takeIf { covers(rule, t) } else mapPath(rule, t)
                    if (path == null) {
                        if (store.begin(initial.copy(state = State.UNMAPPED))) handled += t.recordId
                        else issue = OPEN_LIMIT
                        continue
                    }
                    if (unmet(rule, t.totalBytes)) {
                        if (store.begin(initial.copy(state = State.CONDITIONS))) handled += t.recordId
                        else issue = OPEN_LIMIT
                        continue
                    }
                    val apiKey = secretOf(rule)
                    if (apiKey == null) { issue = tr("media.completion_handoff.the_saved_api_key_cannot_be_opened",
                        "The saved API key cannot be opened. Change this rule and enter it again."); break }
                    // Zero is outside the command ID space. This only permits comparing an unacknowledged path.
                    val record = if (rule.kind == null) initial else initial.copy(
                        scanBinding = scanBinding(rule, initial.key, 0, path))
                    if (!inFlight.add(record.key)) continue
                    try {
                        if (!store.begin(record)) { issue = OPEN_LIMIT; break }
                        attempted++
                        issue = when {
                            rule.kind != null -> dispatch(rule, rule.kind, t, record, apiKey, path, ::current)
                            rule.plexSection != null -> scan(rule, rule.plexSection, record, apiKey,
                                plexFolder(torrentClient, rule, t, path), path, ::current)
                            else -> act(rule, record, apiKey, t.recordId) {
                                current() && record in store.journal() && current()
                            }
                        }
                        // A withdrawn item stays out of the known set so a later check tries it again.
                        if (issue == null) handled += t.recordId
                        if (issue == STOPPED) { issue = null; break }
                    } finally {
                        inFlight -= record.key
                    }
                }
                // Known = complete jobs the client still lists that were known or handled; removed jobs drop out.
                known.retainAll(listedHashes)
                known.addAll(handled)
                val failures = if (issue != null) rule.failures + 1 else 0
                val delay = if (issue != null) minOf(MAX_RETRY_MS, RETRY_MS shl minOf(failures - 1, 6)) else 0
                store.advance(rule, rule.copy(known = known.toList(), failures = failures, lastIssue = issue,
                    nextDueMillis = if (issue != null) clock() + delay else 0))
            }
            return attempted
        }

        /** One of this device's transfers. [running] is positive evidence that it is downloading, not just unfinished. */
        class DeviceTransfer(val hash: String, val finished: Boolean, val running: Boolean, val selectedBytes: Long? = null,
                             val failing: Boolean = false, val name: String = "", /** Where its Collections are kept. */ val identity: String = hash)

        /**
         * One pass over one [Rule.onError] rule. The first check records what is already failing and announces nothing.
         * Later a failing transfer is claimed in the saved rule before anything is sent, so a crash can lose an
         * announcement but never repeat it. Only working again releases the claim.
         */
        private fun failures(start: Rule, rows: List<DeviceTransfer>, known: MutableSet<String>?,
                             ownerCurrent: () -> Boolean, fresh: (DeviceTransfer) -> Boolean): Int {
            var rule = start
            fun current() = ownerCurrent() && store.rules().any { it == rule }
            if (known == null) {
                val alreadyFailing = rows.asSequence().filter { it.failing }.map { it.hash }
                    .distinct().take(MAX_KNOWN).toList()
                store.advance(rule, rule.copy(known = alreadyFailing))
                return 0
            }
            fun save(known: Collection<String>, issue: String? = null): Boolean {
                val failures = if (issue != null) rule.failures + 1 else 0
                val next = rule.copy(known = known.toList().takeLast(MAX_KNOWN), failures = failures, lastIssue = issue,
                    nextDueMillis = if (issue != null) clock() + minOf(MAX_RETRY_MS, RETRY_MS shl minOf(failures - 1, 6)) else 0)
                return store.advance(rule, next).also { if (it) rule = next }
            }
            for (row in rows) if (row.running || row.finished) known.remove(row.hash)
            var attempted = 0
            for (row in rows) {
                if (!row.failing) continue
                if (attempted >= MAX_PER_CHECK || !current()) break
                if (row.hash in known || !fresh(row)) continue
                val at = clock()
                val key = failureKey(row.hash, at)
                val record = Record(recordKey(rule.id, key), rule.id, key, State.SENDING, at,
                    webhookAt = at.takeIf { rule.webhook }, omitTime = rule.webhook && rule.omitTime, device = rule.device, error = true)
                known += row.hash
                if (store.sent(rule.id, key)) continue
                if (unmet(rule, row.selectedBytes)) {
                    if (store.begin(record.copy(state = State.CONDITIONS))) continue
                    known -= row.hash
                    save(known, OPEN_LIMIT)
                    return attempted
                }
                val secret = secretOf(rule)
                if (secret == null) {
                    known -= row.hash
                    save(known, tr("media.completion_handoff.the_saved_signing_secret_cannot_be_opened",
                        "The saved signing secret cannot be opened. Change this webhook and enter it again."))
                    return attempted
                }
                if (!save(known)) return attempted
                if (!inFlight.add(record.key)) continue
                val issue = try {
                    if (!store.begin(record)) OPEN_LIMIT
                    else { attempted++; act(rule, record, secret, row.identity) { current() && record in store.journal() && current() } }
                } finally {
                    inFlight -= record.key
                }
                if (issue != null) {
                    // Nothing was sent, so a later check may announce it.
                    known -= row.hash
                    save(known, issue.takeIf { it != STOPPED })
                    return attempted
                }
            }
            save(known)
            return attempted
        }

        /**
         * One pass over the rules for this device. [inventory] is read only for eligible rules.
         * [verified] freshly proves one transfer's selected files; missing rows stay known.
         */
        fun tickDevice(inventory: () -> List<DeviceTransfer>, ownerCurrent: () -> Boolean,
                       failed: (DeviceTransfer) -> Boolean = { false }, verified: (DeviceTransfer) -> Boolean): Int {
            if (!ownerCurrent()) return 0
            val now = clock()
            val due = store.rules().filter { it.device && (it.webhook || it.here != null) && now >= it.nextDueMillis }
            if (due.isEmpty() || !store.dispatchHistoryReadable()) return 0
            store.settleStale()
            val full = store.fullHistories()
            val eligible = due.filter { it.id !in full }
            if (eligible.isEmpty() || !ownerCurrent()) return 0
            val rows = inventory()
            val finished by lazy(LazyThreadSafetyMode.NONE) { rows.filter { it.finished && it.hash.matches(HASH) } }
            val initialKnown by lazy(LazyThreadSafetyMode.NONE) {
                finished.asSequence().map { it.identity }.distinct().take(MAX_KNOWN).toList()
            }
            val validErrorRows by lazy(LazyThreadSafetyMode.NONE) { rows.filter { it.hash.matches(HASH) } }
            val running by lazy(LazyThreadSafetyMode.NONE) {
                buildSet {
                    for (row in rows) if (row.running) {
                        add(row.hash)
                        add(row.identity)
                    }
                }
            }
            var attempted = 0
            for (rule in eligible) {
                fun current() = ownerCurrent() && store.rules().any { it == rule }
                if (!current()) return attempted
                val known = rule.known?.toMutableSet()
                if (rule.onError) {
                    attempted += failures(rule, validErrorRows.filter {
                        !it.failing || known == null || it.hash in known || rule.match?.name(it.name) != false }, known, ownerCurrent, failed)
                    continue
                }
                if (known == null) {
                    store.advance(rule, rule.copy(known = initialKnown))
                    continue
                }
                known.removeAll(running)
                var issue: String? = null
                for (row in finished) {
                    if (attempted >= MAX_PER_CHECK || issue != null || !current()) break
                    if (row.identity in known || row.hash in known || store.sent(rule.id, row.identity, row.hash)) continue
                    if (rule.match?.name(row.name) == false) { known += row.identity; continue }
                    if (!verified(row)) continue
                    val at = clock()
                    val record = Record(recordKey(rule.id, row.identity), rule.id, row.identity, State.SENDING, at,
                        webhookAt = at.takeIf { rule.webhook }, omitTime = rule.webhook && rule.omitTime, device = true)
                    if (unmet(rule, row.selectedBytes)) {
                        if (store.begin(record.copy(state = State.CONDITIONS))) known += row.identity else issue = OPEN_LIMIT
                        continue
                    }
                    val secret = secretOf(rule)
                    if (secret == null) { issue = tr("media.completion_handoff.the_saved_signing_secret_cannot_be_opened",
                        "The saved signing secret cannot be opened. Change this webhook and enter it again."); break }
                    if (!inFlight.add(record.key)) continue
                    try {
                        if (!store.begin(record)) { issue = OPEN_LIMIT; break }
                        attempted++
                        issue = act(rule, record, secret, row.identity) { current() && record in store.journal() && current() }
                        if (issue == null) known += row.identity
                        if (issue == STOPPED) { issue = null; break }
                    } finally {
                        inFlight -= record.key
                    }
                }
                val failures = if (issue != null) rule.failures + 1 else 0
                val next = rule.copy(known = known.toList().takeLast(MAX_KNOWN), failures = failures, lastIssue = issue,
                    nextDueMillis = if (issue != null) clock() + minOf(MAX_RETRY_MS, RETRY_MS shl minOf(failures - 1, 6)) else 0)
                store.advance(rule, next)
            }
            return attempted
        }

        suspend fun checkLibrary(rule: Rule, record: Record, start: Int, current: () -> Boolean): PlexLibraryScan.Page? {
            val section = rule.plexSection ?: return null
            val binding = record.scanBinding ?: return null
            if (record.state != State.PLEX_ACCEPTED || record.ruleId != rule.id ||
                record.key != recordKey(rule.id, record.hash)) return null
            fun active() = current() && store.rules().singleOrNull { it.id == rule.id } == rule &&
                store.journal().singleOrNull { it.key == record.key } == record && current()
            if (!active()) return null
            val token = store.apiKey(rule.id) ?: return null
            return plex.page(rule.address, token, section, rule.managerRoot, start, ::active) { path ->
                scanBinding(rule, record.key, section.toLong(), path) == binding
            }?.takeIf { active() }
        }

        /** A manually supplied command may be older or unrelated. Never settle the receipt or release the claim. */
        suspend fun compareCandidate(rule: Rule, record: Record, id: Long,
                                     current: () -> Boolean): MediaManagerImport.CommandState? {
            val kind = rule.kind ?: return null
            val binding = record.scanBinding ?: return null
            if (id <= 0 || record.state != State.UNCERTAIN || record.commandId != null ||
                record.ruleId != rule.id || record.key != recordKey(rule.id, record.hash)) return null
            fun active() = current() && store.rules().singleOrNull { it.id == rule.id } == rule &&
                store.journal().singleOrNull { it.key == record.key } == record && current()
            if (!active()) return null
            val key = store.apiKey(rule.id) ?: return null
            return importer(kind).observedScan(rule.address, key, id,
                { path -> scanBinding(rule, record.key, 0, path) == binding }, ::active)?.takeIf { active() }
        }

        /** Foreground action on a single accepted command. No rule scheduling or duplicate-protection changes. */
        suspend fun recheck(rule: Rule, record: Record, current: () -> Boolean): State? {
            val kind = rule.kind ?: return null
            val id = record.commandId ?: return null
            val binding = record.scanBinding ?: return null
            if (record.state != State.ACCEPTED || record.ruleId != rule.id ||
                record.key != recordKey(rule.id, record.hash)) return null
            fun active() = current() && store.rules().singleOrNull { it.id == rule.id } == rule &&
                store.journal().singleOrNull { it.key == record.key } == record && current()
            if (!active()) return null
            val apiKey = store.apiKey(rule.id) ?: return null
            val state = importer(kind).observedScan(rule.address, apiKey, id,
                { path -> scanBinding(rule, record.key, id, path) == binding }, ::active) ?: return null
            if (!active() || state == MediaManagerImport.CommandState.UNKNOWN) return null
            val result = scanState(state)
            return result.takeIf { it == State.ACCEPTED || store.finishScan(rule, record, it, clock()) }
        }

        /** Sends one scan. Returns a rule-level issue that pauses the rule, or null. */
        private suspend fun dispatch(rule: Rule, kind: MediaManagerKind, t: ClientTorrent, record: Record, apiKey: String,
                                     path: String, current: () -> Boolean): String? {
            var dispatched = false
            val outcome = try {
                importer(kind).request(rule.address, apiKey, path, t.hash.takeIf { t.reportedBep52 == null }, current) {
                    dispatched = true
                }
            } catch (cancel: CancellationException) {
                if (dispatched) store.settle(record.key, State.UNCERTAIN, clock(), null) else store.withdraw(record)
                throw cancel
            } catch (_: Exception) {
                if (!dispatched) { store.withdraw(record); return tr("media.completion_handoff.the_handoff_could_not_be_prepared",
                    "The handoff could not be prepared.") }
                MediaManagerImport.Outcome.Uncertain
            }
            when (outcome) {
                is MediaManagerImport.Outcome.Refused -> {
                    // Nothing was sent. A refusal of this item ends it; anything else pauses the rule and retries.
                    if (outcome.item) {
                        store.withdraw(record)
                        store.begin(record.copy(state = State.REFUSED, atMillis = clock()))
                        return null
                    }
                    store.withdraw(record)
                    return if (current()) outcome.reason else STOPPED
                }
                is MediaManagerImport.Outcome.Observed -> {
                    val state = scanState(outcome.state)
                    val binding = if (state == State.ACCEPTED) scanBinding(rule, record.key, outcome.commandId, path) else null
                    store.settle(record.key, state, clock(), outcome.commandId, binding)
                }
                is MediaManagerImport.Outcome.AlreadyRequested -> store.settle(record.key, State.EARLIER, clock(), outcome.commandId)
                is MediaManagerImport.Outcome.Candidate, MediaManagerImport.Outcome.Uncertain ->
                    store.settle(record.key, State.UNCERTAIN, clock(), null)
            }
            return null
        }

        /**
         * Plex scans folders: a single-file payload is scanned through the folder that holds it, as Plex sees it. When
         * the client cannot list files, the payload's own path is sent.
         */
        private suspend fun plexFolder(client: TorrentClient, rule: Rule, t: ClientTorrent, path: String): String {
            val files = try {
                client.files(t.hash)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) { null } ?: return path
            val single = files.size == 1 && files[0].path.trim('/', '\\') == t.name
            if (!single) return path
            val cut = path.trimEnd('/', '\\').let { maxOf(it.lastIndexOf('/'), it.lastIndexOf('\\')) }
            return if (cut > 0) path.substring(0, cut) else rule.managerRoot
        }

        /** One Plex scan of the mapped folder. Returns a rule-level issue that pauses the rule, or null. */
        private suspend fun scan(rule: Rule, section: Int, record: Record, token: String, path: String, payload: String,
                                 current: () -> Boolean): String? {
            var dispatched = false
            val outcome = try {
                plex.request(rule.address, token, section, path, current) { dispatched = true }
            } catch (cancel: CancellationException) {
                if (dispatched) store.settle(record.key, State.UNCERTAIN, clock(), null) else store.withdraw(record)
                throw cancel
            } catch (_: Exception) {
                if (!dispatched) { store.withdraw(record); return tr("media.completion_handoff.the_handoff_could_not_be_prepared",
                    "The handoff could not be prepared.") }
                PlexLibraryScan.Outcome.Uncertain
            }
            when (outcome) {
                is PlexLibraryScan.Outcome.Refused -> {
                    store.withdraw(record)
                    if (!outcome.item) return if (current()) outcome.reason else STOPPED
                    store.begin(record.copy(state = State.REFUSED, atMillis = clock()))
                }
                PlexLibraryScan.Outcome.Accepted -> store.settle(record.key, State.PLEX_ACCEPTED, clock(), null,
                    scanBinding(rule, record.key, section.toLong(), payload))
                PlexLibraryScan.Outcome.Uncertain -> store.settle(record.key, State.UNCERTAIN, clock(), null)
            }
            return null
        }

        /** One webhook POST: only an event name, optional time and ID leave the device. */
        /** Sends to the webhook, or does what [Rule.here] asks on this device. Returns a problem after which it is tried again. */
        private fun act(rule: Rule, record: Record, secret: String, identity: String, current: () -> Boolean): String? {
            val here = rule.here ?: return deliver(rule, record, secret, current)
            val done = current() && if (here == Here.NOTICE) notify(rule) else collect(rule, identity, current)
            if (done) {
                store.settle(record.key, if (here == Here.NOTICE) State.NOTIFIED else State.COLLECTED, clock(), null)
                return null
            }
            val stopped = !current()
            store.withdraw(record)
            return if (stopped) STOPPED else if (here == Here.NOTICE) NOTICE_BLOCKED else COLLECTION_FAILED
        }

        private fun deliver(rule: Rule, record: Record, secret: String, current: () -> Boolean): String? {
            val review = try {
                io.github.gamesbyian.chunks.CompletionWebhook.Review(rule.label, URI(rule.address),
                    rule.pins.map { pin ->
                        requireNotNull(NumericAddress.parse(pin, allowPaddedIpv4 = true))
                    }.toSet())
            } catch (_: Exception) { store.withdraw(record); return ADDRESS_CHANGED }
            val body = requireNotNull(record.reservedBody()).toByteArray(Charsets.UTF_8)
            val delivery = webhook.post(review, eventId(rule.id, record.hash), body, secret, current)
            val state = when (delivery.outcome) {
                io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome.WEBHOOK_ACKNOWLEDGED -> State.DELIVERED
                io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome.WEBHOOK_UNACKNOWLEDGED -> State.UNACKNOWLEDGED
                io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN -> State.UNCERTAIN
                else -> {
                    // Nothing was sent: stopped, or refused before the request (a changed answer, proxy or network).
                    val reason = when {
                        !current() -> STOPPED
                        delivery == Delivery.NoAddress -> NO_ANSWER
                        delivery == Delivery.AddressChanged -> ADDRESS_CHANGED
                        else -> BLOCKED
                    }
                    store.withdraw(record)
                    return reason
                }
            }
            store.settle(record.key, state, clock(), null)
            return null
        }
    }

    private const val STOPPED = "\u0000stopped"
    private val NOTICE_BLOCKED: String get() = tr("media.completion_handoff.android_is_not_showing_chunks_notifications_now",
        "Android is not showing Chunks notifications now. Allow them in Options, Notifications.")
    private val COLLECTION_FAILED: String get() = tr("media.completion_handoff.the_collection_could_not_be_saved_chunks",
        "The Collection could not be saved. Chunks tries again later.")
    private val NO_ANSWER: String get() = tr("media.completion_handoff.the_receivers_address_could_not_be_resolved",
        "The receiver's address could not be resolved now. Chunks tries again later.")
    private val BLOCKED: String get() = tr("media.completion_handoff.the_request_was_blocked_before_sending_chunks",
        "The request was blocked before sending. Chunks tries again later.")
    private val ADDRESS_CHANGED: String get() = tr("media.completion_handoff.the_receivers_address_changed_or_is_no",
        "The receiver's address changed or is no longer public. Remove and set up this webhook again.")
    private val CLIENT_CHANGED: String get() = tr("media.completion_handoff.the_saved_client_now_points_at_a",
        "The saved client now points at a different address or account. Change this rule to confirm it, or remove it.")
    private val OPEN_LIMIT: String get() = tr("media.completion_handoff.could_not_reserve_a_handoff_check_unconfirmed",
        "Could not reserve a handoff. Check unconfirmed records and the history limit.")

    fun runner(context: Context) = Runner(Store(context), { kind ->
        MediaManagerImport(kind, receipts = MediaManagerImport.Receipts.forApp(context))
    }, device = { DeviceTransferConditions.read(context) }, notify = { io.github.gamesbyian.chunks.CompletionRuleHere.notify(context, it) },
        collect = { rule, identity, current -> io.github.gamesbyian.chunks.CompletionRuleHere.collect(context, rule, identity, current) })

    /** A rule's manager address must normalize like the import request's own. */
    fun validAddress(address: String) = normalServiceBase(address) != null

    fun newId(): String = UUID.randomUUID().toString()
}
