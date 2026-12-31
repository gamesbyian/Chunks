package io.github.gamesbyian.chunks

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The store synchronizes on this owner while comparing a reviewed private field and settling its write. */
internal class TransferPreferenceWrites {
    data class Result<T>(val confirmed: Boolean, val observed: T)

    private val pending = mutableSetOf<String>()
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    fun isUnconfirmed(key: String): Boolean = key in pending

    fun <T> save(
        preferences: SharedPreferences,
        key: String,
        before: T,
        proposed: T,
        force: Boolean = false,
        write: SharedPreferences.Editor.() -> Unit,
        read: (committed: Boolean) -> T
    ): Result<T> {
        if (!force && before == proposed && key !in pending) return Result(true, before)

        // A failed commit can still expose a tentative value through Android's
        // process cache. Keep this key fenced until an explicit confirmed edit.
        pending.add(key)
        changes.value++
        val committed = preferences.edit().apply(write).commit()
        val observed = read(committed)
        val confirmed = committed && observed == proposed
        if (confirmed) pending.remove(key)
        return Result(confirmed, observed)
    }
}
