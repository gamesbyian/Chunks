package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.exactWireInteger
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** Anonymous Local completion receipts. A record is never an executable rule or recovery request. */
internal class LocalCompletionHistoryStore(context: Context) {
    data class Receipt(val key: String, val recordedAt: Long, val outcome: LocalCompletionWatches.Outcome,
                       val omitTime: Boolean = false) {
        fun currentAt(now: Long): Boolean = recordedAt <= now && now - recordedAt <= RETENTION_MS

        init {
            require(ID.matches(key) && recordedAt > 0 && outcome != LocalCompletionWatches.Outcome.WATCHING)
        }
    }

    private val prefs = context.applicationContext.getSharedPreferences("chunks_local_completion_history_v1", Context.MODE_PRIVATE)

    fun read(now: Long = System.currentTimeMillis()): List<Receipt> = retained(readSaved(), now)

    // These count-only checkpoints can explain interrupted observation. They never carry a job,
    // a rule, an event ID or permission for an action. Keep them separate from delivery receipts.
    data class Checkpoint(val session: String, val at: Long, val count: Int) {
        init { require(SESSION.matches(session) && at > 0 && count in 0..MAX_RECEIPTS) }
    }

    fun earlierWatches(session: String, now: Long = System.currentTimeMillis()): List<Checkpoint> {
        val raw = prefs.all[CHECKPOINTS] as? Set<*> ?: return emptyList()
        if (raw.size > 2) return emptyList()
        return raw.mapNotNull { item ->
            val wire = (item as? String)?.takeIf { it.length <= 60 } ?: return@mapNotNull null
            val parts = wire.split(':')
            if (parts.size != 3 || !SESSION.matches(parts[0]) || parts[0] == session) return@mapNotNull null
            val time = parts[1].toLongOrNull() ?: return@mapNotNull null
            val count = parts[2].toIntOrNull() ?: return@mapNotNull null
            if (time !in 1..now || now - time > RETENTION_MS || count !in 1..MAX_RECEIPTS) return@mapNotNull null
            Checkpoint(parts[0], time, count)
        }.sortedByDescending { it.at }.take(1)
    }

    /** Called by the single Local completion history owner, outside its watch lock. */
    fun append(
        new: List<Receipt>, now: Long = System.currentTimeMillis(), retryUnconfirmedWrite: Boolean = false,
        checkpoint: Checkpoint? = null
    ): Boolean {
        val before = readSaved()
        val combined = (before + new).distinctBy { it.key }
        val kept = retained(combined, now)
        // A failed commit can update the process cache before it fails on disk.
        if (checkpoint == null && kept == before && !retryUnconfirmedWrite) return false
        val marks = checkpoint?.let { latest ->
            val prior = earlierWatches(latest.session, now)
            (listOfNotNull(latest.takeIf { it.count > 0 }) + prior)
                .mapTo(mutableSetOf()) { "${it.session}:${it.at}:${it.count}" }
        }
        if (!save(kept, marks)) throw IOException(tr("local_completion_history_store.local_completion_history_could_not_be_saved",
            "Local completion history could not be saved"))
        return true
    }

    /** The history owner serializes this compare-and-set with append and clear. */
    fun transition(expected: Receipt, next: Outcome, now: Long = System.currentTimeMillis(), omitTime: Boolean = expected.omitTime): Boolean {
        val allowed = when (expected.outcome) {
            Outcome.DELIVERED -> next in setOf(Outcome.HANDOFF_UNCERTAIN, Outcome.HANDOFF_REVOKED,
                Outcome.WEBHOOK_UNCERTAIN, Outcome.WEBHOOK_REVOKED)
            Outcome.COLLECTION_UNCONFIRMED -> next == Outcome.COLLECTION_CONFIRMED || next == Outcome.COLLECTION_SKIPPED
            Outcome.HANDOFF_UNCERTAIN -> next == Outcome.HANDOFF_SUBMITTED || next == Outcome.HANDOFF_BLOCKED
            Outcome.WEBHOOK_UNCERTAIN -> next in setOf(Outcome.WEBHOOK_ACKNOWLEDGED,
                Outcome.WEBHOOK_UNACKNOWLEDGED, Outcome.WEBHOOK_BLOCKED)
            else -> false
        }
        if (omitTime != expected.omitTime && next != Outcome.WEBHOOK_UNCERTAIN) return false
        if (!allowed || !expected.currentAt(now)) return false
        val rows = read(now)
        if (expected !in rows) return false
        if (!save(rows.map { if (it == expected) it.copy(outcome = next, omitTime = omitTime) else it }))
            throw IOException(tr("local_completion_history_store.could_not_confirm_external_action_history",
                "Could not confirm external action history"))
        return true
    }

    fun clear(): Boolean = prefs.edit().remove(KEY).remove(CHECKPOINTS).commit() &&
        !prefs.contains(KEY) && !prefs.contains(CHECKPOINTS)

    private fun readSaved(): List<Receipt> {
        val saved = prefs.all[KEY] ?: return emptyList()
        if (saved !is String || saved.length !in 1..MAX_WIRE_CHARS) throw IOException(tr("local_completion_history_store.invalid_completion_history",
            "Invalid completion history"))
        val root = ExactRpcJson.objectBody(saved)
        val rows = root.opt("receipts") as? JSONArray ?: throw IOException(tr("local_completion_history_store.missing_completion_receipts",
            "Missing completion receipts"))
        if (exactWireInteger(root.opt("schema")) != 1L || root.length() != 2 || rows.length() > MAX_RECEIPTS)
            throw IOException(tr("local_completion_history_store.unsupported_completion_history", "Unsupported completion history"))
        val keys = HashSet<String>()
        return List(rows.length()) { index ->
            val row = rows.optJSONObject(index) ?: throw IOException(tr("local_completion_history_store.invalid_completion_receipt",
                "Invalid completion receipt"))
            val key = (row.opt("id") as? String)?.takeIf { ID.matches(it) && keys.add(it) }
                ?: throw IOException(tr("local_completion_history_store.invalid_completion_receipt_identifier",
                    "Invalid completion receipt identifier"))
            val time = exactWireInteger(row.opt("time"))?.takeIf { it > 0 }
                ?: throw IOException(tr("local_completion_history_store.invalid_completion_receipt_time", "Invalid completion receipt time"))
            val outcome = LocalCompletionWatches.Outcome.entries.firstOrNull {
                it != LocalCompletionWatches.Outcome.WATCHING && it.name == row.opt("result")
            } ?: throw IOException(tr("local_completion_history_store.unknown_completion_receipt_result",
                "Unknown completion receipt result"))
            val omitted = row.opt("omitTime") == true
            if (row.length() != (if (omitted) 4 else 3) || (omitted && outcome !in setOf(
                    Outcome.WEBHOOK_UNCERTAIN, Outcome.WEBHOOK_BLOCKED, Outcome.WEBHOOK_ACKNOWLEDGED,
                    Outcome.WEBHOOK_UNACKNOWLEDGED))) throw IOException(tr("local_completion_history_store.unsupported_completion_receipt_fields",
                        "Unsupported completion receipt fields"))
            Receipt(key, time, outcome, omitted)
        }
    }

    private fun save(receipts: List<Receipt>, marks: Set<String>? = null): Boolean {
        val wire = JSONObject().put("schema", 1).put("receipts", JSONArray().apply {
            receipts.forEach {
                put(JSONObject().put("id", it.key).put("time", it.recordedAt).put("result", it.outcome.name)
                    .put("omitTime", if (it.omitTime) true else null))
            }
        }).toString()
        val editor = prefs.edit().putString(KEY, wire)
        if (marks != null) editor.putStringSet(CHECKPOINTS, marks)
        return editor.commit() && readSaved() == receipts &&
            (marks == null || prefs.all[CHECKPOINTS] == marks)
    }

    private fun retained(receipts: List<Receipt>, now: Long): List<Receipt> = receipts
        .filter { it.recordedAt >= (now - RETENTION_MS).coerceAtLeast(0) }
        .sortedByDescending { it.recordedAt }
        .take(MAX_RECEIPTS)

    internal companion object {
        const val MAX_RECEIPTS = 32
        const val RETENTION_MS = 14 * 24 * 60 * 60 * 1000L
        private const val MAX_WIRE_CHARS = 8192
        private const val KEY = "history"
        private const val CHECKPOINTS = "active_counts"
        private val SESSION = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val ID = Regex("[0-9a-f-]{36}\\.[1-9][0-9]{0,18}")
    }
}
