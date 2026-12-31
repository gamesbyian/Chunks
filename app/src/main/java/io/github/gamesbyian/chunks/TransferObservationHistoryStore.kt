package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.ObservedChange
import io.github.gamesbyian.chunks.model.TransferChangeRecord
import java.util.UUID
import org.json.JSONArray
import io.github.gamesbyian.chunks.l10n.tr

/** Opt-in durable observations for an authorized owner and exact transfer. No torrent metadata is stored. */
internal class TransferObservationHistoryStore(context: Context, private val clock: () -> Long = System::currentTimeMillis) {
    data class History(val enabledAfter: Long, val changes: List<ObservedChange>, val generation: String)

    enum class Edit { ENABLE, CLEAR, DISABLE }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Removes expired entries and accepts events from at most one current Details observation. */
    fun observe(scope: String, hash: String, at: Long?, changes: List<ObservedChange>,
        authorize: () -> Boolean = { true }): History? = synchronized(lock) {
        if (!authorize()) return@synchronized null
        val key = transferObservationHistoryKey(scope, hash)
        val current = readKey(key) ?: return@synchronized null
        val now = clock()
        if (current.expired(now)) {
            if (authorize()) commit(key, null)
            return@synchronized null
        }
        val recent = current.recent(now)
        val newRows = if (at != null && at > current.enabledAfter && at in (now - RETENTION_MILLIS)..now &&
            at >= (recent.changes.lastOrNull()?.atEpochMillis ?: 0L)) {
            changes.filter { it.atEpochMillis == at && it.text in TransferChangeRecord.changeLabels }
        } else emptyList()
        val next = if (newRows.isEmpty()) recent else
            recent.copy(changes = (recent.changes + newRows).distinct().takeLast(TransferChangeRecord.MAX_CHANGES))
        if (!authorize()) return@synchronized null
        if (next != current) commit(key, next)
        next.takeIf { authorize() }
    }

    /** A cancelled or stale UI edit cannot reset a newer review's retained observations. */
    fun edit(scope: String, hash: String, expectedGeneration: String?, edit: Edit,
        authorize: () -> Boolean = { true }): History? = synchronized(lock) {
        check(authorize()) { tr("transfer_observation_history_store.history_owner_is_unavailable", "History owner is unavailable") }
        val key = transferObservationHistoryKey(scope, hash)
        val now = clock()
        val slotsUsed = pruneExpired(now)
        val before = readKey(key)
        check(before?.generation == expectedGeneration) { tr("transfer_observation_history_store.history_changed_before_the_edit",
            "History changed before the edit") }
        val next = when (edit) {
            Edit.ENABLE -> {
                check(before == null && slotsUsed < MAX_HISTORIES) { tr("transfer_observation_history_store.history_slots_are_full",
                    "History slots are full") }
                History(now, emptyList(), UUID.randomUUID().toString())
            }
            Edit.CLEAR -> {
                check(before != null) { tr("transfer_observation_history_store.history_is_not_enabled", "History is not enabled") }
                History(maxOf(now, before.enabledAfter), emptyList(), UUID.randomUUID().toString())
            }
            Edit.DISABLE -> null
        }
        check(authorize()) { tr("transfer_observation_history_store.history_owner_changed_before_the_edit",
            "History owner changed before the edit") }
        commit(key, next)
        next
    }

    /** Read-only visibility check for text copied from an already displayed history. */
    fun confirmsReview(scope: String, hash: String, reviewed: History): Boolean = synchronized(lock) {
        val now = clock()
        val current = readKey(transferObservationHistoryKey(scope, hash)) ?: return@synchronized false
        !current.expired(now) && current.recent(now) == reviewed
    }

    /** Also expires histories belonging to transfers that are no longer reachable in Details. */
    fun pruneExpired() {
        synchronized(lock) { pruneExpired(clock()) }
    }

    private fun pruneExpired(now: Long): Int =
        prefs.pruneTransferHistories(MAX_HISTORIES, unverified, ::encode, ::decode) { history ->
            if (history.expired(now)) null else history.recent(now)
        }

    private fun History.expired(now: Long): Boolean =
        (changes.lastOrNull()?.atEpochMillis ?: enabledAfter) < now - RETENTION_MILLIS

    private fun History.recent(now: Long): History {
        val oldest = changes.firstOrNull() ?: return this
        val cutoff = now - RETENTION_MILLIS
        return if (oldest.atEpochMillis >= cutoff) this
        else copy(changes = changes.dropWhile { it.atEpochMillis < cutoff })
    }

    private fun commit(key: String, history: History?) =
        prefs.commitTransferHistory(mapOf(key to history), unverified, ::encode, ::decode)

    private fun encode(history: History): String = JSONArray().put(history.enabledAfter).put(JSONArray().apply {
        history.changes.forEach { put(JSONArray().put(it.atEpochMillis).put(it.text)) }
    }).put(history.generation).toString()

    private fun readKey(key: String): History? {
        check(key !in unverified) { tr("transfer_observation_history_store.a_history_write_could_not_be_confirmed",
            "A history write could not be confirmed") }
        return decode(prefs.getString(key, null))
    }

    private fun decode(packed: String?): History? {
        if (packed == null) return null
        check(packed.length <= MAX_PACKED)
        val root = JSONArray(packed)
        check(root.length() in 2..3)
        val enabledAfter = timestamp(root, 0)
        val generation = if (root.length() == 2) "legacy-$enabledAfter" else root.getString(2)
        check(generation == "legacy-$enabledAfter" || generationPattern.matches(generation))
        val rows = root.getJSONArray(1)
        check(rows.length() <= TransferChangeRecord.MAX_CHANGES)
        val changes = List(rows.length()) { i ->
            val row = rows.getJSONArray(i)
            check(row.length() == 2)
            val at = timestamp(row, 0)
            val text = row.get(1) as? String
            check(at > enabledAfter && text in TransferChangeRecord.changeLabels)
            ObservedChange(at, requireNotNull(text))
        }
        check(changes.zipWithNext().all { (before, after) -> before.atEpochMillis <= after.atEpochMillis } &&
            changes.distinct().size == changes.size)
        return History(enabledAfter, changes, generation)
    }

    private fun timestamp(row: JSONArray, index: Int): Long = when (val value = row.get(index)) {
        is Int -> value.toLong().also { check(it >= 0) }
        is Long -> value.also { check(it in 0 until Long.MAX_VALUE) }
        else -> error(tr("transfer_observation_history_store.invalid_history_timestamp", "Invalid history timestamp"))
    }

    companion object {
        const val MAX_HISTORIES = 32
        const val RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000
        private const val MAX_PACKED = 8192
        internal const val PREFS = "chunks_observed_transfer_history_v1"
        private val lock = Any()
        private val unverified = mutableSetOf<String>()
        private val generationPattern = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}

internal fun transferObservationHistoryKey(scope: String, hash: String): String =
    privateTransferRecordKey(scope, hash)
