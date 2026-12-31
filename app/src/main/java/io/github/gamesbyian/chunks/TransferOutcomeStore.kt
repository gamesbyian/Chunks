package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import org.json.JSONException
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Device-local MF02 outcomes keyed by the exact owner scope + verified infohash, as private notes are. Versioned
 * JSON; a stored value that does not parse under this schema is unavailable, never silently an absent outcome.
 * Writes compare against the last reviewed value, commit explicitly and read the same key back.
 */
internal class TransferOutcomeStore(context: Context) {
    companion object {
        private val writes = TransferPreferenceWrites()
        val receiptRevision = writes.revision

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
            val json = try { JSONObject(raw) } catch (error: JSONException) { throw IllegalStateException(tr("transfer_outcome_store.unreadable_outcome",
                "Unreadable outcome")) }
            val schema = json.optInt("schema", -1)
            check(schema == TransferOutcome.LEGACY_SCHEMA || schema == TransferOutcome.CHECKPOINT_SCHEMA) {
                tr("transfer_outcome_store.unsupported_outcome_schema", "Unsupported outcome schema")
            }
            val fields = setOf("schema", "created", "updated", "verifiedAt", "verifiedSource", "goal", "goalMarkedAt")
            val known = if (schema == TransferOutcome.CHECKPOINT_SCHEMA) fields + "checkpoint" else fields
            check(json.keys().asSequence().all { it in known }) { tr("transfer_outcome_store.unknown_outcome_field",
                "Unknown outcome field") }
            fun long(name: String): Long? = if (!json.has(name)) null else (json.get(name) as? Number)?.toLong()
                ?.takeIf { it >= 0 } ?: throw IllegalStateException(tr("transfer_outcome_store.invalid", "Invalid {name}", name))
            val verifiedAt = long("verifiedAt")
            val source = if (json.has("verifiedSource")) OutcomeEvidenceSource.entries
                .firstOrNull { it.name == json.get("verifiedSource") } ?: throw IllegalStateException(tr("transfer_outcome_store.invalid_source",
                    "Invalid source"))
                else null
            check((verifiedAt == null) == (source == null)) { tr("transfer_outcome_store.incomplete_receipt", "Incomplete receipt") }
            val goal = if (json.has("goal")) json.get("goal") as? String ?: throw IllegalStateException(tr("transfer_outcome_store.invalid_goal",
                "Invalid goal")) else null
            return try {
                val checkpoint = if (schema == TransferOutcome.CHECKPOINT_SCHEMA) {
                    decodeCheckpoint(json.opt("checkpoint") as? JSONObject ?: error(tr("transfer_outcome_store.invalid_checkpoint",
                        "Invalid checkpoint")))
                } else null
                TransferOutcome(requireNotNull(long("created")), requireNotNull(long("updated")),
                    verifiedAt?.let { OutcomeReceipt(it, requireNotNull(source)) }, goal, long("goalMarkedAt"),
                    checkpoint)
            } catch (error: IllegalArgumentException) {
                throw IllegalStateException(tr("transfer_outcome_store.invalid_outcome", "Invalid outcome"))
            }
        }

        private fun decodeCheckpoint(json: JSONObject): OutcomeCheckpoint {
            val fields = setOf("nextStep", "savedAt", "progressPpm")
            check(json.keys().asSequence().all { it in fields }) { tr("transfer_outcome_store.unknown_checkpoint_field",
                "Unknown checkpoint field") }
            val step = json.opt("nextStep") as? String ?: error(tr("transfer_outcome_store.invalid_checkpoint_next_step",
                "Invalid checkpoint next step"))
            val savedAt = when (val value = json.opt("savedAt")) {
                is Int -> value.toLong()
                is Long -> value
                else -> error(tr("transfer_outcome_store.invalid_checkpoint_time", "Invalid checkpoint time"))
            }
            val progress = if (json.has("progressPpm")) {
                json.get("progressPpm") as? Int ?: error(tr("transfer_outcome_store.invalid_checkpoint_progress",
                    "Invalid checkpoint progress"))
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

    fun read(scope: String, hash: String): Observation = synchronized(writes) {
        val key = key(scope, hash)
        Observation(readKey(key), writes.isUnconfirmed(key))
    }

    class EarlierGoal(val owner: LocalVerifiedInfohashes, val source: TransferOutcome, val target: TransferOutcome) {
        override fun toString() = "Earlier Local goal"
    }

    fun earlierGoal(owner: LocalVerifiedInfohashes): EarlierGoal? = synchronized(writes) {
        val v1 = owner.earlierV1 ?: return@synchronized null
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val old = read(scope, v1)
        val next = read(scope, owner.identity.encode())
        val source = old.outcome ?: return@synchronized null
        val target = next.outcome ?: return@synchronized null
        if (old.writeUnverified || next.writeUnverified || source.ownGoal == null || target.ownGoal != null)
            return@synchronized null
        EarlierGoal(owner, source, target)
    }

    /** No completion, progress, checkpoint or goal confirmation can cross registrations. */
    fun copyEarlierGoal(review: EarlierGoal, owner: LocalVerifiedInfohashes, allowed: () -> Boolean): Boolean =
        synchronized(writes) {
            if (owner != review.owner) return@synchronized false
            val fresh = earlierGoal(owner) ?: return@synchronized false
            if (fresh.source != review.source || fresh.target != review.target || !allowed()) return@synchronized false
            val proposed = fresh.target.withGoal(fresh.source.ownGoal, System.currentTimeMillis())
            save(TransferCollectionStore.LOCAL_ENGINE_SCOPE, owner.identity.encode(), fresh.target, proposed).status ==
                SaveStatus.VERIFIED
        }

    fun reviewReceipt(scope: String, hash: String, expected: OutcomeReceipt): ReviewedReceipt? = synchronized(writes) {
        val key = key(scope, hash)
        if (writes.isUnconfirmed(key) || readKey(key)?.dataVerified != expected) return@synchronized null
        ReviewedReceipt(expected, receiptRevision.value)
    }

    fun reviewNextStep(scope: String, hash: String, expected: OutcomeCheckpoint): Long? = synchronized(writes) {
        val key = key(scope, hash)
        if (writes.isUnconfirmed(key) || readKey(key)?.checkpoint != expected) null else receiptRevision.value
    }

    /** [proposed] null stops tracking: only this outcome record is removed. */
    fun save(scope: String, hash: String, expected: TransferOutcome?, proposed: TransferOutcome?): SaveResult =
        synchronized(writes) {
            val key = key(scope, hash)
            val before = readKey(key)
            if (before != expected) return@synchronized SaveResult(SaveStatus.CONFLICT, before)
            val result = writes.save(prefs, key, before, proposed, write = {
                if (proposed == null) remove(key) else putString(key, encode(proposed))
            }) { readKey(key) }
            SaveResult(if (result.confirmed) SaveStatus.VERIFIED else SaveStatus.UNVERIFIED, result.observed)
        }

    private fun readKey(key: String): TransferOutcome? = prefs.getString(key, null)?.let(::decode)

    private fun key(scope: String, hash: String): String =
        "outcome_" + privateTransferRecordKey(scope, hash)
}
