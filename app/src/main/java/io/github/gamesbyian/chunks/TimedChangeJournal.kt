package io.github.gamesbyian.chunks

import android.content.SharedPreferences
import java.util.Collections
import java.util.WeakHashMap
import org.json.JSONArray
import org.json.JSONObject

/** Owns the saved rows and receipts of one timed command family. The command owns its wire decisions. */
internal class TimedChangeJournal<E : Any, R : Any>(
    private val entriesKey: String,
    readEntry: (JSONObject) -> E,
    private val writeEntry: (E) -> JSONObject,
    readResult: (JSONObject) -> R,
    private val writeResult: (R) -> JSONObject,
    private val sameResultOwner: (R, R) -> Boolean
) {
    private val lock = Any()
    private val entries = ObservedRows(readEntry)
    private val results = ObservedRows(readResult)
    // Android may update the process cache even if a durable commit fails.
    private val unconfirmed = Collections.newSetFromMap(WeakHashMap<SharedPreferences, Boolean>())

    inner class Store(private val prefs: SharedPreferences) {
        fun entriesOrNull(): List<E>? = synchronized(lock) { currentEntries() }

        fun results(): List<R> = synchronized(lock) {
            if (prefs in unconfirmed) emptyList() else results.read(prefs, RESULTS_KEY).orEmpty()
        }

        private fun currentEntries(): List<E>? =
            if (prefs in unconfirmed) null else entries.read(prefs, entriesKey)

        fun put(next: E, limit: Int = Int.MAX_VALUE, sameOwner: (E) -> Boolean): Boolean = update { all ->
            val rest = all.filterNot(sameOwner)
            if (rest.size < limit) rest + next else null
        }

        fun replace(expected: E, next: E): Boolean = update { all ->
            if (expected in all) all.map { if (it == expected) next else it } else null
        }

        fun replaceUnique(match: (E) -> Boolean, revised: (E) -> E): Boolean = update { all ->
            val expected = all.singleOrNull(match) ?: return@update null
            all.map { if (it == expected) revised(it) else it }
        }

        fun finish(expected: E, result: R): Boolean = update(result = result) { all ->
            if (expected in all) all - expected else null
        }

        fun forget(writeUnchanged: Boolean = false, match: (E) -> Boolean): Boolean =
            update(writeUnchanged = writeUnchanged) { all -> all.filterNot(match) }

        fun reset(): Boolean = synchronized(lock) {
            val editor = try { prefs.edit().clear() } catch (_: RuntimeException) { return@synchronized false }
            confirm(editor)
        }

        private fun update(
            result: R? = null, writeUnchanged: Boolean = true, edit: (List<E>) -> List<E>?
        ): Boolean = synchronized(lock) {
            val all = currentEntries() ?: return@synchronized false
            val next = edit(all) ?: return@synchronized false
            if (!writeUnchanged && next == all) return@synchronized true
            val editor = try {
                val change = prefs.edit().putString(entriesKey, encode(next, writeEntry))
                if (result != null) {
                    val kept = results.read(prefs, RESULTS_KEY).orEmpty().filterNot { sameResultOwner(it, result) }
                    change.putString(RESULTS_KEY, encode((kept + result).takeLast(MAX_RESULTS), writeResult))
                }
                change
            } catch (_: RuntimeException) { return@synchronized false }
            confirm(editor)
        }

        private fun confirm(editor: SharedPreferences.Editor): Boolean {
            val saved = try { editor.commit() } catch (_: RuntimeException) { false }
            if (saved) unconfirmed.remove(prefs) else unconfirmed.add(prefs)
            return saved
        }
    }

    private class ObservedRows<T : Any>(private val parse: (JSONObject) -> T) {
        private class Read<T>(val raw: String, val records: List<T>?)
        private var seen: Read<T>? = null

        fun read(prefs: SharedPreferences, key: String): List<T>? {
            val raw = try { prefs.getString(key, "[]") ?: return null } catch (_: RuntimeException) { return null }
            seen?.let { if (it.raw == raw) return it.records }
            val records = try {
                val array = JSONArray(raw)
                Collections.unmodifiableList(List(array.length()) { parse(array.getJSONObject(it)) })
            } catch (_: Exception) { null }
            seen = Read(raw, records)
            return records
        }
    }

    private companion object {
        const val RESULTS_KEY = "results"
        const val MAX_RESULTS = 20

        fun <T> encode(records: List<T>, write: (T) -> JSONObject): String =
            JSONArray().apply { records.forEach { put(write(it)) } }.toString()
    }
}
