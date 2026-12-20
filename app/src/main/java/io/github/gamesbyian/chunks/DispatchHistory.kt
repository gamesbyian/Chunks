package io.github.gamesbyian.chunks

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
