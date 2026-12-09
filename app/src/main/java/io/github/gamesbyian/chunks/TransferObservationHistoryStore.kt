package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.ObservedChange
import io.github.gamesbyian.chunks.model.ObservedTransferState
import io.github.gamesbyian.chunks.model.TransferChangeRecord
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import org.json.JSONArray

/** Opt-in durable observations for an authorized owner and exact transfer. No torrent metadata is stored. */
internal class TransferObservationHistoryStore(context: Context, private val clock: () -> Long = System::currentTimeMillis) {
    data class History(val enabledAfter: Long, val changes: List<ObservedChange>, val generation: String)

    enum class Edit { ENABLE, CLEAR, DISABLE }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Removes expired entries and accepts events from at most one current Details observation. */
    fun observe(scope: String, hash: String, at: Long?, changes: List<ObservedChange>): History? = synchronized(lock) {
        val key = transferObservationHistoryKey(scope, hash)
        val current = readKey(key) ?: return@synchronized null
        val now = clock()
        if (current.expired(now)) {
            commit(key, null)
            return@synchronized null
        }
        val recent = current.recent(now)
        val newRows = if (at != null && at > current.enabledAfter && at in (now - RETENTION_MILLIS)..now &&
            at >= (recent.changes.lastOrNull()?.atEpochMillis ?: 0L)) {
            changes.filter { it.atEpochMillis == at && it.text in labels }
        } else emptyList()
        val next = recent.copy(changes = (recent.changes + newRows).distinct().takeLast(TransferChangeRecord.MAX_CHANGES))
        if (next != current) commit(key, next)
        next
    }

    /** A cancelled or stale UI edit cannot reset a newer review's retained observations. */
    fun edit(scope: String, hash: String, expectedGeneration: String?, edit: Edit): History? = synchronized(lock) {
        val key = transferObservationHistoryKey(scope, hash)
        val now = clock()
        pruneExpired(now)
        val before = readKey(key)
        check(before?.generation == expectedGeneration) { "History changed before the edit" }
        val next = when (edit) {
            Edit.ENABLE -> {
                check(before == null && prefs.all.size < MAX_HISTORIES) { "History slots are full" }
                History(now, emptyList(), UUID.randomUUID().toString())
            }
            Edit.CLEAR -> {
                check(before != null) { "History is not enabled" }
                History(maxOf(now, before.enabledAfter), emptyList(), UUID.randomUUID().toString())
            }
            Edit.DISABLE -> null
        }
        commit(key, next)
        next
    }

    /** Read-only visibility check for text copied from an already displayed history. */
    fun confirmsReview(scope: String, hash: String, reviewed: History): Boolean = synchronized(lock) {
        val now = clock()
        val current = readKey(key(scope, hash)) ?: return@synchronized false
        !current.expired(now) && current.recent(now) == reviewed
    }

    /** Also expires histories belonging to transfers that are no longer reachable in Details. */
    fun pruneExpired() = synchronized(lock) { pruneExpired(clock()) }

    private fun pruneExpired(now: Long) {
        val existing = prefs.all
        check(existing.size <= MAX_HISTORIES) { "History store exceeds capacity" }
        existing.forEach { (key, value) ->
            if (key in unverified || !digestPattern.matches(key) || value !is String) return@forEach
            val current = try { decode(value) } catch (_: org.json.JSONException) { null }
                catch (_: IllegalStateException) { null } ?: return@forEach
            val next = if (current.expired(now)) null else current.recent(now)
            if (next != current) commit(key, next)
        }
    }

    private fun History.expired(now: Long): Boolean =
        (changes.lastOrNull()?.atEpochMillis ?: enabledAfter) < now - RETENTION_MILLIS

    private fun History.recent(now: Long) = copy(changes = changes.filter { it.atEpochMillis >= now - RETENTION_MILLIS })

    private fun commit(key: String, history: History?) {
        unverified.add(key)
        val editor = prefs.edit()
        if (history == null) editor.remove(key)
        else editor.putString(key, JSONArray().put(history.enabledAfter).put(JSONArray().apply {
            history.changes.forEach { put(JSONArray().put(it.atEpochMillis).put(it.text)) }
        }).put(history.generation).toString())
        check(editor.commit() && decode(prefs.getString(key, null)) == history) { "History write could not be confirmed" }
        unverified.remove(key)
    }

    private fun readKey(key: String): History? {
        check(key !in unverified) { "A history write could not be confirmed" }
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
            check(at > enabledAfter && text in labels)
            ObservedChange(at, requireNotNull(text))
        }
        check(changes.zipWithNext().all { (before, after) -> before.atEpochMillis <= after.atEpochMillis } &&
            changes.distinct().size == changes.size)
        return History(enabledAfter, changes, generation)
    }

    private fun timestamp(row: JSONArray, index: Int): Long = when (val value = row.get(index)) {
        is Int -> value.toLong().also { check(it >= 0) }
        is Long -> value.also { check(it in 0 until Long.MAX_VALUE) }
        else -> error("Invalid history timestamp")
    }

    companion object {
        const val MAX_HISTORIES = 32
        const val RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000
        private const val MAX_PACKED = 8192
        internal const val PREFS = "chunks_observed_transfer_history_v1"
        private val lock = Any()
        private val unverified = mutableSetOf<String>()
        private val digestPattern = Regex("[0-9a-f]{64}")
        private val generationPattern = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val absent = ObservedTransferState(false, false, false, false, false)
        private val present = ObservedTransferState(true, true, true, true, true)
        private val labels = (TransferChangeRecord.differences(absent, present) +
            TransferChangeRecord.differences(present, absent)).toSet()
    }
}

private val historyHashPattern = Regex("(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})")

internal fun transferObservationHistoryKey(scope: String, hash: String): String {
    require(scope.isNotBlank() && scope.length <= 8192 && historyHashPattern.matches(hash))
    val identity = (scope + '\u0000' + hash.uppercase(Locale.ROOT)).toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(identity).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
