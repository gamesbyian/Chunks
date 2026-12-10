package io.github.gamesbyian.chunks

import android.content.Context
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import org.json.JSONException
import org.json.JSONObject

/**
 * Device-local MF02 outcomes keyed by the exact owner scope + verified infohash, as private notes are. Versioned
 * JSON; a stored value that does not parse under this schema is unavailable, never silently an absent outcome.
 * Writes compare against the last reviewed value, commit explicitly and read the same key back.
 */
internal class TransferOutcomeStore(context: Context) {
    companion object {
        private val lock = Any()
        private val receiptsChanged = MutableStateFlow(0L)
        val receiptRevision = receiptsChanged.asStateFlow()
        private val taskReceiptsChanged = MutableStateFlow(0L)
        val taskReceiptRevision = taskReceiptsChanged.asStateFlow()
        private val unverifiedKeys = mutableSetOf<String>()
        private const val TASK_KEY = "multi_transfer_tasks_v1"
        private val hashPattern = Regex("(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})")

        internal fun encode(outcome: TransferOutcome): String = JSONObject().apply {
            put("schema", if (outcome.checkpoint == null) TransferOutcome.LEGACY_SCHEMA else TransferOutcome.CHECKPOINT_SCHEMA)
            put("created", outcome.createdAtMillis)
            put("updated", outcome.updatedAtMillis)
            outcome.dataVerified?.let {
                put("verifiedAt", it.observedAtMillis)
                put("verifiedSource", it.source.name)
            }
            outcome.ownGoal?.let { put("goal", it) }
            outcome.ownGoalMarkedAtMillis?.let { put("goalMarkedAt", it) }
            outcome.checkpoint?.let { checkpoint ->
                put("checkpoint", JSONObject().apply {
                    put("nextStep", checkpoint.nextStep)
                    put("savedAt", checkpoint.savedAtMillis)
                    checkpoint.progressPpm?.let { put("progressPpm", it) }
                })
            }
        }.toString()

        /** Preserve existing outcomes and refuse unknown or incomplete records. */
        internal fun decode(raw: String): TransferOutcome {
            val json = try { JSONObject(raw) } catch (error: JSONException) { throw IllegalStateException("Unreadable outcome") }
            val schema = json.optInt("schema", -1)
            check(schema == TransferOutcome.LEGACY_SCHEMA || schema == TransferOutcome.CHECKPOINT_SCHEMA) {
                "Unsupported outcome schema"
            }
            val fields = setOf("schema", "created", "updated", "verifiedAt", "verifiedSource", "goal", "goalMarkedAt")
            val known = if (schema == TransferOutcome.CHECKPOINT_SCHEMA) fields + "checkpoint" else fields
            check(json.keys().asSequence().all { it in known }) { "Unknown outcome field" }
            fun long(name: String): Long? = if (!json.has(name)) null else (json.get(name) as? Number)?.toLong()
                ?.takeIf { it >= 0 } ?: throw IllegalStateException("Invalid $name")
            val verifiedAt = long("verifiedAt")
            val source = if (json.has("verifiedSource")) OutcomeEvidenceSource.entries
                .firstOrNull { it.name == json.get("verifiedSource") } ?: throw IllegalStateException("Invalid source")
                else null
            check((verifiedAt == null) == (source == null)) { "Incomplete receipt" }
            val goal = if (json.has("goal")) json.get("goal") as? String ?: throw IllegalStateException("Invalid goal") else null
            return try {
                val checkpoint = if (schema == TransferOutcome.CHECKPOINT_SCHEMA) {
                    decodeCheckpoint(json.opt("checkpoint") as? JSONObject ?: error("Invalid checkpoint"))
                } else null
                TransferOutcome(requireNotNull(long("created")), requireNotNull(long("updated")),
                    verifiedAt?.let { OutcomeReceipt(it, requireNotNull(source)) }, goal, long("goalMarkedAt"),
                    checkpoint)
            } catch (error: IllegalArgumentException) {
                throw IllegalStateException("Invalid outcome")
            }
        }

        private fun decodeCheckpoint(json: JSONObject): OutcomeCheckpoint {
            val fields = setOf("nextStep", "savedAt", "progressPpm")
            check(json.keys().asSequence().all { it in fields }) { "Unknown checkpoint field" }
            val step = json.opt("nextStep") as? String ?: error("Invalid checkpoint next step")
            val savedAt = when (val value = json.opt("savedAt")) {
                is Int -> value.toLong()
                is Long -> value
                else -> error("Invalid checkpoint time")
            }
            val progress = if (json.has("progressPpm")) {
                json.get("progressPpm") as? Int ?: error("Invalid checkpoint progress")
            } else null
            return OutcomeCheckpoint(step, savedAt, progress)
        }
    }

    enum class SaveStatus { VERIFIED, CONFLICT, UNVERIFIED }
    data class SaveResult(val status: SaveStatus, val observed: TransferOutcome?)
    data class Observation(val outcome: TransferOutcome?, val writeUnverified: Boolean)
    data class ReviewedReceipt(val receipt: OutcomeReceipt, val revision: Long)

    private val prefs = context.applicationContext.getSharedPreferences(
        "chunks_transfer_outcomes_v1", Context.MODE_PRIVATE)

    fun read(scope: String, hash: String): Observation = synchronized(lock) {
        val key = key(scope, hash)
        Observation(readKey(key), key in unverifiedKeys)
    }

    fun readTasks(): List<TransferTaskCheckpoint>? = synchronized(lock) {
        if (TASK_KEY in unverifiedKeys) return@synchronized null
        try { readTasksLocked() } catch (_: Exception) { null }
    }

    /** CAS against the reviewed library. After an uncertain commit, hide it until a fresh process can read disk. */
    fun saveTasks(expected: List<TransferTaskCheckpoint>, next: List<TransferTaskCheckpoint>,
                  authorized: () -> Boolean): Boolean = synchronized(lock) {
        if (expected != readTasks() || next.size > TransferTaskCheckpoint.MAX_TASKS || !authorized())
            return@synchronized false
        if (next == expected) return@synchronized true
        try {
            val encoded = TransferTaskCheckpoint.encode(next)
            unverifiedKeys.add(TASK_KEY)
            taskReceiptsChanged.value++
            val saved = prefs.edit().putString(TASK_KEY, encoded).commit() && readTasksLocked() == next
            if (saved) unverifiedKeys.remove(TASK_KEY)
            saved
        } catch (_: Exception) {
            false
        }
    }

    private fun readTasksLocked(): List<TransferTaskCheckpoint> = prefs.getString(TASK_KEY, null)
        ?.let { TransferTaskCheckpoint.decode(it) }.orEmpty()

    fun reviewTask(expected: TransferTaskCheckpoint): Long? = synchronized(lock) {
        if (readTasks()?.contains(expected) == true) taskReceiptsChanged.value else null
    }

    fun reviewReceipt(scope: String, hash: String, expected: OutcomeReceipt): ReviewedReceipt? = synchronized(lock) {
        val key = key(scope, hash)
        if (key in unverifiedKeys || readKey(key)?.dataVerified != expected) return@synchronized null
        ReviewedReceipt(expected, receiptsChanged.value)
    }

    fun reviewNextStep(scope: String, hash: String, expected: OutcomeCheckpoint): Long? = synchronized(lock) {
        val key = key(scope, hash)
        if (key in unverifiedKeys || readKey(key)?.checkpoint != expected) null else receiptsChanged.value
    }

    /** [proposed] null stops tracking: only this outcome record is removed. */
    fun save(scope: String, hash: String, expected: TransferOutcome?, proposed: TransferOutcome?): SaveResult =
        synchronized(lock) {
            val key = key(scope, hash)
            val before = readKey(key)
            if (before != expected) return@synchronized SaveResult(SaveStatus.CONFLICT, before)
            if (before == proposed && key !in unverifiedKeys) return@synchronized SaveResult(SaveStatus.VERIFIED, before)
            unverifiedKeys.add(key)
            receiptsChanged.value++
            val editor = prefs.edit()
            if (proposed == null) editor.remove(key) else editor.putString(key, encode(proposed))
            val committed = editor.commit()
            val observed = readKey(key)
            val verified = committed && observed == proposed
            if (verified) unverifiedKeys.remove(key)
            SaveResult(if (verified) SaveStatus.VERIFIED else SaveStatus.UNVERIFIED, observed)
        }

    private fun readKey(key: String): TransferOutcome? = prefs.getString(key, null)?.let(::decode)

    private fun key(scope: String, hash: String): String {
        require(scope.isNotBlank() && scope.length <= 8192 && hashPattern.matches(hash)) {
            "Invalid exact transfer identity"
        }
        val identity = scope + "\u0000" + hash.uppercase(Locale.ROOT)
        return "outcome_" + MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
