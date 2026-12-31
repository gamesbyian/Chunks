package io.github.gamesbyian.chunks

import android.content.SharedPreferences
import io.github.gamesbyian.chunks.l10n.tr

/** Caller holds its history store's lock. A failed commit can still replace the process cache. */
internal fun <T : Any> SharedPreferences.commitTransferHistory(
    updates: Map<String, T?>,
    unconfirmed: MutableSet<String>,
    encode: (T) -> String,
    decode: (String?) -> T?
) {
    if (updates.isEmpty()) return
    unconfirmed.addAll(updates.keys)
    val editor = edit()
    for ((key, history) in updates) {
        if (history == null) editor.remove(key) else editor.putString(key, encode(history))
    }
    check(editor.commit() && updates.all { (key, expected) -> decode(getString(key, null)) == expected }) {
        tr("transfer_history_writes.history_write_could_not_be_confirmed", "History write could not be confirmed")
    }
    unconfirmed.removeAll(updates.keys)
}

private val historyKey = Regex("[0-9a-f]{64}")

/** One persisted history inventory for retention and slot admission. Caller holds the store lock. */
internal fun <T : Any> SharedPreferences.pruneTransferHistories(
    limit: Int, unconfirmed: MutableSet<String>, encode: (T) -> String, decode: (String?) -> T?,
    retain: (T) -> T?
): Int {
    val stored = all
    check(stored.size <= limit) { tr("transfer_history_writes.history_store_exceeds_capacity", "History store exceeds capacity") }
    val changes = mutableMapOf<String, T?>()
    var remaining = stored.size
    for ((key, value) in stored) {
        if (key in unconfirmed || !historyKey.matches(key) || value !is String) continue
        val before = try {
            decode(value)
        } catch (_: org.json.JSONException) {
            null
        } catch (_: IllegalStateException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: continue
        val after = retain(before)
        if (after != before) changes[key] = after
        if (after == null) remaining--
    }
    commitTransferHistory(changes, unconfirmed, encode, decode)
    return remaining
}
