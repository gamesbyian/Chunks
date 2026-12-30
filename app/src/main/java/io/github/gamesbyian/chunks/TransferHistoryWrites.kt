package io.github.gamesbyian.chunks

import android.content.SharedPreferences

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
        "History write could not be confirmed"
    }
    unconfirmed.removeAll(updates.keys)
}
