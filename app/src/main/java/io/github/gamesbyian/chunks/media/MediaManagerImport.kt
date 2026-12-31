package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.normalServiceBase
import io.github.gamesbyian.chunks.managerHttp
import io.github.gamesbyian.chunks.ServiceHttp
import io.github.gamesbyian.chunks.ServiceHttpProblem
import io.github.gamesbyian.chunks.ServiceRequestNotSent
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.exactFileInteger
import java.io.IOException
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F12.08: one person-requested completion handoff to Sonarr or Radarr.
 *
 * Chunks asks the authenticated manager to scan ONE completed download folder,
 * as that manager sees it, with `importMode` Copy: the manager copies or
 * hardlinks, never moves, so the seeding bytes are never removed by this request.
 * The command is sent at most once per [Receipts] key; a lost reply is reported
 * as uncertain. An unattributed folder match never releases the claim.
 * "Finished" means the manager ran its scan; Chunks does not claim library files.
 */
internal class MediaManagerImport(
    private val kind: MediaManagerKind,
    private val http: ServiceHttp = managerHttp(kind),
    private val receipts: Receipts = Receipts(),
    private val pollDelayMs: Long = 1_000L,
    private val polls: Int = 30
) {
    sealed interface Outcome {
        /** Nothing was sent. [item]: the manager or a check refused this folder itself, not the connection. */
        data class Refused(val reason: String, val item: Boolean = false) : Outcome
        /** The manager accepted exactly this command; its final state is [state]. */
        data class Observed(val commandId: Long, val state: CommandState, val message: String?) : Outcome
        /** A different request from this or another client can have exactly the same path. */
        data class Candidate(val commandId: Long, val state: CommandState) : Outcome
        /** The command may have been received. It is never sent again automatically. */
        data object Uncertain : Outcome
        /** This exact folder already has a recorded request on this device; use [check]. */
        data class AlreadyRequested(val commandId: Long?) : Outcome
    }

    enum class CommandState { QUEUED, STARTED, COMPLETED, FAILED, ABORTED, CANCELLED, UNKNOWN }

    private data class ScanObservation(val id: Long, val state: CommandState, val message: String?)

    /**
     * One request per manager address + folder; values are command IDs (null = uncertain).
     *
     * With a [directory], a claim is created exclusively and synced to storage BEFORE the request
     * is sent, so process death after dispatch can never permit a second send: after a restart the
     * folder reads as already requested. Only an acknowledged ID can settle it. A command ID
     * is a second exclusively created record. Records are removed only when the request was
     * definitely not sent or a final state was read back; an unreadable record stays uncertain.
     * Without a directory (tests), receipts last for the process, as before.
     */
    class Receipts(private val directory: java.io.File? = null) {
        /** Keyed by the record digest, so an unreadable record still blocks its own key. */
        private val sent = HashMap<String, Long?>()
        private var loaded = directory == null

        @Synchronized fun claim(key: String): Boolean {
            load()
            val record = digest(key)
            if (record in sent) return false
            // An unrecorded claim must not be sent: refuse rather than risk an unguarded write.
            // Existence under the exact digest is the fence. Never persist the address or
            // folder in the marker. Previous versions also identify claims by filename alone.
            if (directory != null && (idFile(record).exists() || !createRecord(claimFile(record), "1"))) return false
            sent[record] = null
            return true
        }
        @Synchronized fun record(key: String, commandId: Long) {
            load()
            val record = digest(key)
            if (directory != null && record in sent && sent[record] == null)
                createRecord(idFile(record), "ack-v1:$commandId\n")
            sent[record] = commandId
        }
        @Synchronized fun lookup(key: String): Pair<Boolean, Long?> {
            load()
            val record = digest(key)
            return (record in sent) to sent[record]
        }
        /** Only when the request definitely was not queued (not sent, or refused before acceptance). */
        @Synchronized fun releaseUnsent(key: String) {
            load()
            val record = digest(key)
            if (record in sent && sent[record] == null) { sent.remove(record); forget(record) }
        }
        /** Only after a final failed state was independently read back. */
        @Synchronized fun releaseAfterFinalFailure(key: String, commandId: Long) {
            load()
            val record = digest(key)
            if (sent[record] == commandId) { sent.remove(record); forget(record) }
        }
        /**
         * A completed command was read back: nothing is ambiguous any more, so the durable record
         * goes; this process still reports the folder as requested, as before.
         */
        @Synchronized fun settledComplete(key: String, commandId: Long) {
            load()
            val record = digest(key)
            if (sent[record] == commandId) forget(record)
        }

        private fun load() {
            if (loaded) return
            loaded = true
            val dir = directory ?: return
            dir.mkdirs()
            dir.listFiles()?.filter { it.name.endsWith(CLAIM) }?.forEach { claim ->
                val record = claim.name.removeSuffix(CLAIM)
                // Old numeric IDs could have been inferred from an unrelated folder match.
                // Require a complete, explicitly acknowledged ID including the end marker.
                val id = try {
                    val file = idFile(record)
                    if (file.isFile && file.length() in 9L..27L)
                        ACK.matchEntire(file.readText())?.groupValues?.get(1)?.toLongOrNull()
                    else null
                } catch (_: IOException) { null }
                sent[record] = id
            }
        }

        private fun createRecord(file: java.io.File, text: String): Boolean = try {
            file.parentFile?.mkdirs()
            java.nio.file.Files.write(file.toPath(), text.toByteArray(Charsets.UTF_8),
                java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.SYNC)
            true
        } catch (_: Exception) { false }

        private fun forget(record: String) {
            if (directory == null) return
            idFile(record).delete()
            claimFile(record).delete()
        }

        private fun claimFile(record: String) = java.io.File(checkNotNull(directory), record + CLAIM)
        private fun idFile(record: String) = java.io.File(checkNotNull(directory), record + ID)

        companion object {
            private const val CLAIM = ".claim"
            private const val ID = ".id"
            private val ACK = Regex("ack-v1:([1-9][0-9]{0,18})\n")
            private fun digest(key: String): String = java.security.MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(Charsets.UTF_8)).toHexString()

            private var app: Receipts? = null
            /** The one durable store for this app's process, in no-backup app storage. */
            @Synchronized fun forApp(context: android.content.Context): Receipts = app ?: Receipts(
                java.io.File(context.applicationContext.noBackupFilesDir, "media-manager-import-receipts")
            ).also { app = it }
        }
    }

    /** [onDispatch] runs immediately before the command leaves the device; earlier failures sent nothing. */
    suspend fun request(address: String, apiKey: String, managerPath: String, infoHash: String?,
                        current: () -> Boolean = { true }, onDispatch: () -> Unit = {}): Outcome {
        val base = normalServiceBase(address) ?: return refused(MediaManagerCheckResult.Refused.ADDRESS)
        val key = apiKey.trim().takeIf(API_KEY::matches) ?: return refused(MediaManagerCheckResult.Refused.KEY)
        val path = normalPath(managerPath) ?: return Outcome.Refused(PATH, item = true)
        val hash = infoHash?.lowercase(Locale.ROOT)?.also { if (!V1_HASH.matches(it)) return Outcome.Refused(HASH, item = true) }
        val receipt = receiptKey(base, path)
        io { receipts.lookup(receipt) }.let { (present, id) -> if (present) return Outcome.AlreadyRequested(id) }
        if (!current()) return Outcome.Refused(tr("media.media_manager_import.the_handoff_changed", "The handoff changed."))
        // The same authenticated identity check as the connection check, immediately before the write.
        when (val checked = MediaManagerConnectionCheck(kind, http).read(base, key, current)) {
            is MediaManagerCheckResult.Checked -> Unit
            is MediaManagerCheckResult.Refused -> return refused(checked)
            else -> return refused(MediaManagerCheckResult.Refused.RECEIPT)
        }
        val body = JSONObject()
            .put("name", kind.scanCommand)
            .put("path", path)
            .put("importMode", "Copy")
            .apply { if (hash != null) put("downloadClientId", hash.uppercase(Locale.ROOT)) }
            .toString().toByteArray(Charsets.UTF_8)
        var claimed = false
        var possiblySent = false
        try {
            if (!io { receipts.claim(receipt).also { claimed = it } }) {
                val (present, id) = io { receipts.lookup(receipt) }
                return if (present) Outcome.AlreadyRequested(id) else Outcome.Refused(NOT_RECORDED)
            }
            val execution = currentCoroutineContext()
            execution.ensureActive()
            if (!current()) return Outcome.Refused(tr("media.media_manager_import.the_handoff_changed", "The handoff changed."))
            onDispatch()
            possiblySent = true
            val reply = try {
                runInterruptible(Dispatchers.IO) {
                    http.postJson(URI("$base/api/v3/command"), signed(key), body) { execution.isActive && current() }
                }
            } catch (notSent: ServiceRequestNotSent) {
                possiblySent = false
                return when (notSent.problem) {
                    ServiceHttpProblem.INVALID_ADDRESS -> refused(MediaManagerCheckResult.Refused.ADDRESS)
                    ServiceHttpProblem.PRIVATE_ADDRESS -> Outcome.Refused(
                        tr("media.media_manager_import.that_address_is_on_a_private_network",
                            "That {kindTitle} address is on a private network or this device. Check Home services access.",
                            kind.title))
                    else -> Outcome.Refused(notSent.message ?: MediaManagerCheckResult.Refused.REACHABILITY.message(kind))
                }
            } catch (_: IOException) {
                return Outcome.Uncertain
            }
            val (status, bytes) = reply
            if (status in 300..399 || status in 400..499 && status != 408 && status != 409 && status != 429) {
                // A definite refusal before acceptance: the manager queued nothing.
                possiblySent = false
                return when (status) {
                    in 300..399 -> refused(MediaManagerCheckResult.Refused.REDIRECT)
                    401, 403 -> refused(MediaManagerCheckResult.Refused.AUTHORIZATION)
                    else -> Outcome.Refused(MediaManagerCheckResult.Refused.RECEIPT.message(kind), item = true)
                }
            }
            if (status != 201 && status != 200) return Outcome.Uncertain
            val accepted = command(bytes, path) ?: return Outcome.Uncertain
            kotlinx.coroutines.withContext(NonCancellable + Dispatchers.IO) { receipts.record(receipt, accepted.id) }
            return follow(base, key, receipt, path, accepted.id, current)
        } finally {
            if (claimed && !possiblySent) kotlinx.coroutines.withContext(NonCancellable + Dispatchers.IO) {
                receipts.releaseUnsent(receipt)
            }
        }
    }

    /** Read one previously acknowledged automatic scan. Never settle or release the import claim here. */
    suspend fun observedScan(address: String, apiKey: String, id: Long,
                             expectedPath: (String) -> Boolean, current: () -> Boolean): CommandState? {
        val base = normalServiceBase(address) ?: return null
        val key = apiKey.trim().takeIf(API_KEY::matches) ?: return null
        if (id <= 0 || !current()) return null
        return try {
            val (status, bytes) = runInterruptible(Dispatchers.IO) {
                http.get(URI("$base/api/v3/command/$id"), signed(key), current)
            }
            if (status != 200 || !current()) return null
            val row = ExactRpcJson.objectBody(bytes.decodeToString(throwOnInvalidSequence = true))
            val path = row.optJSONObject("body")?.opt("path") as? String ?: return null
            if (normalPath(path) != path || !expectedPath(path)) return null
            command(row, path)?.takeIf { it.id == id && current() }?.state
        } catch (_: IOException) { null }
    }

    /** Read-only: this command's current state, or the matching command after an uncertain request. */
    suspend fun check(address: String, apiKey: String, managerPath: String): Outcome {
        val base = normalServiceBase(address) ?: return refused(MediaManagerCheckResult.Refused.ADDRESS)
        val key = apiKey.trim().takeIf(API_KEY::matches) ?: return refused(MediaManagerCheckResult.Refused.KEY)
        val path = normalPath(managerPath) ?: return Outcome.Refused(PATH)
        val receipt = receiptKey(base, path)
        val (present, known) = io { receipts.lookup(receipt) }
        if (!present) return Outcome.Refused(NOT_REQUESTED)
        if (MediaManagerConnectionCheck(kind, http).read(base, key) !is MediaManagerCheckResult.Checked)
            return Outcome.Uncertain
        val id = known ?: run {
            val (status, bytes) = get(URI("$base/api/v3/command"), key) ?: return Outcome.Uncertain
            if (status != 200) return Outcome.Uncertain
            val rows = try { ExactRpcJson.arrayBody(bytes.decodeToString(throwOnInvalidSequence = true)) }
                catch (_: IOException) { return Outcome.Uncertain }
            if (rows.length() > 1_000) return Outcome.Uncertain
            var candidate: Long? = null
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val match = command(row, path) ?: continue
                // Two matches are ambiguous. A sole match can still belong to an earlier request.
                if (candidate != null) return Outcome.Uncertain
                candidate = match.id
            }
            candidate ?: return Outcome.Uncertain
        }
        val observed = readCommand(base, key, id, path) ?: return Outcome.Uncertain
        // The list can contain a single older scan even if our POST never arrived.
        // A candidate is useful for investigation but can never authorize another send.
        if (known == null) return Outcome.Candidate(id, observed.state)
        settle(receipt, id, observed.state)
        return Outcome.Observed(id, observed.state, observed.message)
    }

    /** Even a terminal POST response needs a separate read before it can settle a claim. */
    private suspend fun follow(base: String, key: String, receipt: String, path: String, id: Long,
                               current: () -> Boolean): Outcome {
        repeat(polls.coerceAtLeast(1)) { index ->
            if (index > 0) delay(pollDelayMs)
            val observed = readCommand(base, key, id, path, current) ?: return Outcome.Uncertain
            if (observed.state !in ACTIVE || index + 1 >= polls) {
                settle(receipt, id, observed.state)
                return Outcome.Observed(id, observed.state, observed.message)
            }
        }
        return Outcome.Uncertain
    }

    private suspend fun settle(receipt: String, id: Long, state: CommandState) = io {
        if (state in FAILED_FINAL) receipts.releaseAfterFinalFailure(receipt, id)
        else if (state == CommandState.COMPLETED) receipts.settledComplete(receipt, id)
    }

    /** Receipt records touch storage; never on the caller's (UI) thread. */
    private suspend fun <T> io(block: () -> T): T = kotlinx.coroutines.withContext(Dispatchers.IO) { block() }

    private suspend fun get(uri: URI, key: String, current: () -> Boolean = { true }): Pair<Int, ByteArray>? = try {
        val operation = currentCoroutineContext()
        operation.ensureActive()
        runInterruptible(Dispatchers.IO) {
            http.get(uri, signed(key)) { operation.isActive && current() }
        }.takeIf { current() }
    } catch (_: IOException) { null }

    private suspend fun readCommand(base: String, key: String, id: Long, path: String,
                                    current: () -> Boolean = { true }): ScanObservation? {
        val (status, bytes) = get(URI("$base/api/v3/command/$id"), key, current) ?: return null
        if (status != 200) return null
        return command(bytes, path)?.takeIf { it.id == id }
    }

    /** An exact manager Copy scan for [path], with a bounded display message. */
    private fun command(bytes: ByteArray, path: String): ScanObservation? {
        val row = try { ExactRpcJson.objectBody(bytes.decodeToString(throwOnInvalidSequence = true)) }
            catch (_: IOException) { return null }
        return command(row, path)
    }

    private fun command(row: JSONObject, path: String): ScanObservation? {
        val id = row.exactFileInteger("id")?.takeIf { it > 0 } ?: return null
        val body = row.optJSONObject("body") ?: return null
        if (row.opt("name") != kind.scanCommand || body.opt("name") != kind.scanCommand ||
            body.opt("path") != path || !(body.opt("importMode") as? String).equals("copy", ignoreCase = true)) return null
        val state = when ((row.opt("status") as? String)?.lowercase(Locale.ROOT)) {
            "queued" -> CommandState.QUEUED
            "started" -> CommandState.STARTED
            "completed" -> CommandState.COMPLETED
            "failed" -> CommandState.FAILED
            "aborted" -> CommandState.ABORTED
            "cancelled" -> CommandState.CANCELLED
            else -> CommandState.UNKNOWN
        }
        val message = (row.opt("message") as? String)
            ?.filterNot { it.isISOControl() || it in ' '..'‮' || it in '⁦'..'⁩' }
            ?.take(300)?.ifBlank { null }
        return ScanObservation(id, state, message)
    }

    private fun refused(reason: MediaManagerCheckResult.Refused) = Outcome.Refused(reason.message(kind))
    private fun signed(key: String) = mapOf("Accept" to "application/json", "X-Api-Key" to key)
    private fun receiptKey(base: String, path: String) = kind.name + "\u0000" + base + "\u0000" + path

    companion object {
        val PATH: String get() = tr("media.media_manager_import.enter_the_completed_download_folder_exactly_as",
            "Enter the completed download folder exactly as the media manager sees it (an absolute path).")
        val HASH: String get() = tr("media.media_manager_import.the_transfer_identity_is_not_a_v1",
            "The transfer identity is not a v1 infohash; nothing was sent.")
        val NOT_REQUESTED: String get() = tr("media.media_manager_import.no_import_request_for_this_folder_is",
            "No import request for this folder is recorded on this device.")
        val NOT_RECORDED: String get() = tr("media.media_manager_import.this_request_could_not_be_recorded_on",
            "This request could not be recorded on this device, so it was not sent.")
        private val API_KEY = Regex("[A-Fa-f0-9]{32}")
        private val V1_HASH = Regex("[0-9a-f]{40}")
        private val WINDOWS_PATH = Regex("^(?:[A-Za-z]:\\\\|\\\\\\\\[^\\\\]+\\\\[^\\\\]+)")
        private val ACTIVE = setOf(CommandState.QUEUED, CommandState.STARTED)
        private val FAILED_FINAL = setOf(CommandState.FAILED, CommandState.ABORTED, CommandState.CANCELLED)

        /** An absolute POSIX or Windows folder with no traversal or control characters. */
        fun normalPath(raw: String): String? {
            val path = raw.trim()
            if (path.length !in 2..4096 || path.any { it.isISOControl() || it in ' '..'‮' || it in '⁦'..'⁩' })
                return null
            val posix = path.startsWith('/')
            if (!posix && !WINDOWS_PATH.containsMatchIn(path)) return null
            val parts = path.split('/', '\\').filter { it.isNotEmpty() }
            if (parts.any { it == "." || it == ".." }) return null
            return path.trimEnd('/', '\\').ifEmpty { null }
        }
    }
}
