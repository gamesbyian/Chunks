package io.github.gamesbyian.chunks

import android.content.SharedPreferences

/** Reuses a read-only decode only while the exact preference value is current. The decoded value is immutable. */
internal class ExactPreferenceRecord<T : Any>(
    private val preferences: SharedPreferences,
    private val key: String,
    private val empty: String,
    private val decode: (String) -> T,
) {
    private var source: String? = null
    private var value: T? = null

    @Synchronized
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
