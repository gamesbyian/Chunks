package io.github.gamesbyian.chunks.storage

import android.content.SharedPreferences

/** Reuses a read-only decode only while the exact preference value is current. The decoded value is immutable. */
internal class ExactPreferenceRecord<T : Any>(
    private val preferences: SharedPreferences,
    private val key: String,
    private val empty: String? = null,
    private val decode: (String) -> T,
) {
    private var source: String? = null
    private var value: T? = null

    fun read(): T? = try { readOrThrow() } catch (_: Exception) { null }

    /** A missing optional record is normal. A damaged one can invalidate its enclosing policy. */
    @Synchronized
    fun readOrThrow(): T? {
        val latest = preferences.getString(key, empty) ?: empty
        if (latest != source) {
            value = latest?.let(decode)
            source = latest
        }
        return value
    }
}
