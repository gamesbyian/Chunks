package io.github.gamesbyian.chunks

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

/** Project capacity without rebuilding the lists used when persisting recovery evidence. */
internal fun fullDispatchHistories(
    sent: Map<String, List<String>>, receipts: List<Pair<String, String>>
): Set<String> = buildSet {
    val byOwner = receipts.groupBy({ it.first }, { it.second })
    for (owner in sent.keys + byOwner.keys) {
        val saved = sent[owner].orEmpty()
        val recovered = byOwner[owner]
        if (recovered == null) {
            if (saved.size >= MAX_DISPATCHES) add(owner)
        } else if (saved.size.toLong() + recovered.size >= MAX_DISPATCHES &&
            (saved.asSequence() + recovered.asSequence()).distinct().take(MAX_DISPATCHES).count() == MAX_DISPATCHES) {
            add(owner)
        }
    }
}

/** Ordered persisted IDs, with a lookup built per owner on the first membership check. */
internal class DispatchHistory private constructor(val ordered: Map<String, List<String>>) {
    private val indexed = mutableMapOf<String, Set<String>>()

    @Synchronized
    fun contains(owner: String, id: String): Boolean {
        val entries = ordered[owner] ?: return false
        return id in indexed.getOrPut(owner) { entries.toHashSet() }
    }

    companion object {
        fun decode(source: String, valid: (String) -> Boolean): DispatchHistory {
            val json = JSONObject(source)
            return DispatchHistory(json.keys().asSequence().associateWith { owner ->
                val ids = json.getJSONArray(owner)
                List(ids.length()) { index -> ids.getString(index).also { require(valid(it)) } }
            })
        }
    }
}

internal fun encodeDispatchIds(sent: Map<String, List<String>>): String = JSONObject().apply {
    sent.forEach { (owner, hashes) -> if (hashes.isNotEmpty()) put(owner, JSONArray(hashes)) }
}.toString()
