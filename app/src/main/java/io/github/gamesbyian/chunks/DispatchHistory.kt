package io.github.gamesbyian.chunks

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Per feed or handoff rule. Never evict an old dispatch to authorize a new one. */
internal const val MAX_DISPATCHES = 5000

/** Older versions could rotate an ID out of the sent list while its receipt was still visible.
 * Keep those IDs before trimming or clearing receipts, even if the result exceeds the admission limit.
 */
internal fun retainDispatches(sent: Map<String, List<String>>, receipts: List<Pair<String, String>>): MutableMap<String, List<String>> {
    val retained = sent.toMutableMap()
    for ((owner, hashes) in receipts.groupBy({ it.first }, { it.second })) {
        retained[owner] = (sent[owner].orEmpty() + hashes).distinct()
    }
    return retained
}

/** Reuses a read-only decode only while the exact preference value is current. Called under the store's lock. */
internal class DispatchPreference<T : Any>(
    private val preferences: SharedPreferences,
    private val key: String,
    private val empty: String,
    private val decode: (String) -> T,
) {
    private var source: String? = null
    private var value: T? = null

    fun read(): T? = try {
        val latest = preferences.getString(key, empty) ?: empty
        if (latest != source) {
            value = decode(latest)
            source = latest
        }
        value
    } catch (_: Exception) {
        null
    }
}

internal fun decodeDispatchIds(source: String, valid: (String) -> Boolean): Map<String, List<String>> {
    val json = JSONObject(source)
    return json.keys().asSequence().associateWith { owner ->
        val ids = json.getJSONArray(owner)
        List(ids.length()) { index -> ids.getString(index).also { require(valid(it)) } }
    }
}

internal fun encodeDispatchIds(sent: Map<String, List<String>>): String = JSONObject().apply {
    sent.forEach { (owner, hashes) -> if (hashes.isNotEmpty()) put(owner, JSONArray(hashes)) }
}.toString()
