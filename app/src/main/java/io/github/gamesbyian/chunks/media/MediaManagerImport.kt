package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.discovery.PinnedServiceHttp
import io.github.gamesbyian.chunks.discovery.ProwlarrClient
import io.github.gamesbyian.chunks.discovery.ServiceHttp
import io.github.gamesbyian.chunks.discovery.ServiceRequestNotSent
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.exactFileInteger
import java.io.IOException
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

/**
 * F12.08: one person-requested completion handoff to Sonarr or Radarr.
 *
 * Chunks asks the authenticated manager to scan ONE completed download folder,
 * as that manager sees it, with `importMode` Copy: the manager copies or
 * hardlinks, never moves, so the seeding bytes are never removed by this request.
 * The command is sent at most once per [Receipts] key; a lost reply is reported
 * as uncertain and resolved only by a read-only lookup, never by sending again.
 * "Finished" means the manager ran its scan; Chunks does not claim library files.
 */
internal class MediaManagerImport(
    private val kind: MediaManagerKind,
    private val http: ServiceHttp = PinnedServiceHttp(),
    private val receipts: Receipts = Receipts.process,
    private val pollDelayMs: Long = 1_000L,
    private val polls: Int = 30
) {
    sealed interface Outcome {
        /** Nothing was sent. */
        data class Refused(val reason: String) : Outcome
        /** The manager accepted exactly this command; its final state is [state]. */
        data class Observed(val commandId: Long, val state: CommandState, val message: String?) : Outcome
        /** The command may have been received. It is never sent again automatically. */
        data object Uncertain : Outcome
        /** This exact folder already has a request in this app session; use [check]. */
        data class AlreadyRequested(val commandId: Long?) : Outcome
    }

    enum class CommandState { QUEUED, STARTED, COMPLETED, FAILED, ABORTED, CANCELLED, UNKNOWN }

    /** One request per manager address + folder per process; values are command IDs (null = uncertain). */
    class Receipts {
        private val sent = HashMap<String, Long?>()
        @Synchronized fun claim(key: String): Boolean = if (key in sent) false else { sent[key] = null; true }
        @Synchronized fun record(key: String, commandId: Long) { sent[key] = commandId }
        @Synchronized fun lookup(key: String): Pair<Boolean, Long?> = (key in sent) to sent[key]
        /** Only when the request definitely was not queued (not sent, or refused before acceptance). */
        @Synchronized fun releaseUnsent(key: String) { if (sent[key] == null) sent.remove(key) }
        /** Only after a final failed state was independently read back. */
        @Synchronized fun releaseAfterFinalFailure(key: String, commandId: Long) {
            if (sent[key] == commandId) sent.remove(key)
        }
        companion object { val process = Receipts() }
    }

    suspend fun request(address: String, apiKey: String, managerPath: String, infoHash: String?): Outcome {
        val base = ProwlarrClient.normalBase(address) ?: return refused(MediaManagerCheckResult.Refused.ADDRESS)
        val key = apiKey.trim().takeIf(API_KEY::matches) ?: return refused(MediaManagerCheckResult.Refused.KEY)
        val path = normalPath(managerPath) ?: return Outcome.Refused(PATH)
        val hash = infoHash?.lowercase(Locale.ROOT)?.also { if (!V1_HASH.matches(it)) return Outcome.Refused(HASH) }
        val receipt = receiptKey(base, path)
        receipts.lookup(receipt).let { (present, id) -> if (present) return Outcome.AlreadyRequested(id) }
        // The same authenticated identity check as the connection check, immediately before the write.
        when (val checked = MediaManagerConnectionCheck(kind, http).read(base, key)) {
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
        if (!receipts.claim(receipt)) return Outcome.AlreadyRequested(receipts.lookup(receipt).second)
        currentCoroutineContext().ensureActive()
        val reply = try {
            runInterruptible(Dispatchers.IO) { http.postJson(URI("$base/api/v3/command"), signed(key), body) }
        } catch (notSent: ServiceRequestNotSent) {
            receipts.releaseUnsent(receipt)
            return Outcome.Refused(notSent.message ?: MediaManagerCheckResult.Refused.REACHABILITY.message(kind))
        } catch (_: IOException) {
            return Outcome.Uncertain
        }
        val (status, bytes) = reply
        if (status in 300..399 || status in 400..499 && status != 408 && status != 409 && status != 429) {
            // A definite refusal before acceptance: the manager queued nothing.
            receipts.releaseUnsent(receipt)
            return refused(when (status) {
                in 300..399 -> MediaManagerCheckResult.Refused.REDIRECT
                401, 403 -> MediaManagerCheckResult.Refused.AUTHORIZATION
                else -> MediaManagerCheckResult.Refused.RECEIPT
            })
        }
        if (status != 201 && status != 200) return Outcome.Uncertain
        val accepted = command(bytes, path) ?: return Outcome.Uncertain
        receipts.record(receipt, accepted.first)
        return follow(base, key, receipt, accepted.first, accepted.second, accepted.third)
    }

    /** Read-only: this command's current state, or the matching command after an uncertain request. */
    suspend fun check(address: String, apiKey: String, managerPath: String): Outcome {
        val base = ProwlarrClient.normalBase(address) ?: return refused(MediaManagerCheckResult.Refused.ADDRESS)
        val key = apiKey.trim().takeIf(API_KEY::matches) ?: return refused(MediaManagerCheckResult.Refused.KEY)
        val path = normalPath(managerPath) ?: return Outcome.Refused(PATH)
        val receipt = receiptKey(base, path)
        val (present, known) = receipts.lookup(receipt)
        if (!present) return Outcome.Refused(NOT_REQUESTED)
        val id = known ?: run {
            val (status, bytes) = get(URI("$base/api/v3/command"), key) ?: return Outcome.Uncertain
            if (status != 200) return Outcome.Uncertain
            val rows = try { ExactRpcJson.arrayBody(bytes.decodeToString(throwOnInvalidSequence = true)) }
                catch (_: IOException) { return Outcome.Uncertain }
            if (rows.length() > 1_000) return Outcome.Uncertain
            val matches = (0 until rows.length()).mapNotNull { index ->
                rows.optJSONObject(index)?.toString()?.toByteArray()?.let { command(it, path) }
            }
            // Zero: the manager has no such command now (it may have expired). Two: ambiguous.
            matches.singleOrNull()?.first ?: return Outcome.Uncertain
        }
        receipts.record(receipt, id)
        val (status, bytes) = get(URI("$base/api/v3/command/$id"), key) ?: return Outcome.Uncertain
        if (status != 200) return Outcome.Uncertain
        val observed = command(bytes, path)?.takeIf { it.first == id } ?: return Outcome.Uncertain
        if (observed.second in FAILED_FINAL) receipts.releaseAfterFinalFailure(receipt, id)
        return Outcome.Observed(id, observed.second, observed.third)
    }

    private suspend fun follow(base: String, key: String, receipt: String, id: Long,
                               first: CommandState, firstMessage: String?): Outcome {
        var state = first
        var message = firstMessage
        var remaining = polls
        while (state in ACTIVE && remaining-- > 0) {
            delay(pollDelayMs)
            val (status, bytes) = get(URI("$base/api/v3/command/$id"), key) ?: break
            if (status != 200) break
            val observed = command(bytes, null)?.takeIf { it.first == id } ?: break
            state = observed.second
            message = observed.third
        }
        if (state in FAILED_FINAL) receipts.releaseAfterFinalFailure(receipt, id)
        return Outcome.Observed(id, state, message)
    }

    private suspend fun get(uri: URI, key: String): Pair<Int, ByteArray>? = try {
        currentCoroutineContext().ensureActive()
        runInterruptible(Dispatchers.IO) { http.get(uri, signed(key)) }
    } catch (_: IOException) { null }

    /** id, state, bounded message of exactly this manager's scan command (and [path] when given). */
    private fun command(bytes: ByteArray, path: String?): Triple<Long, CommandState, String?>? {
        val row = try { ExactRpcJson.objectBody(bytes.decodeToString(throwOnInvalidSequence = true)) }
            catch (_: IOException) { return null }
        val id = row.exactFileInteger("id")?.takeIf { it > 0 } ?: return null
        if (row.opt("name") != kind.scanCommand && row.optJSONObject("body")?.opt("name") != kind.scanCommand) return null
        if (path != null && row.optJSONObject("body")?.opt("path") != path) return null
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
        return Triple(id, state, message)
    }

    private fun refused(reason: MediaManagerCheckResult.Refused) = Outcome.Refused(reason.message(kind))
    private fun signed(key: String) = mapOf("Accept" to "application/json", "X-Api-Key" to key)
    private fun receiptKey(base: String, path: String) = kind.name + "\u0000" + base + "\u0000" + path

    companion object {
        const val PATH = "Enter the completed download folder exactly as the media manager sees it (an absolute path)."
        const val HASH = "The transfer identity is not a v1 infohash; nothing was sent."
        const val NOT_REQUESTED = "No import request for this folder was sent in this app session."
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
