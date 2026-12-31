package io.github.gamesbyian.chunks

import android.content.SharedPreferences
import java.io.IOException
import java.util.WeakHashMap

/** Exact string records that control the route or trust of a remote connection. */
internal class ClientConnectionRecords(private val prefs: SharedPreferences) {
    fun read(key: String): String? = synchronized(lock) {
        if (unconfirmed[prefs]?.contains(key) == true) throw IOException("Connection setting could not be confirmed")
        stored(key)
    }

    /** Android may expose the new in-memory value even when persistence failed. */
    fun write(key: String, value: String?): Boolean = synchronized(lock) {
        val confirmed = try {
            val edit = prefs.edit()
            if (value == null) edit.remove(key) else edit.putString(key, value)
            edit.commit() && stored(key) == value
        } catch (_: Exception) { false }
        if (confirmed) {
            val pending = unconfirmed[prefs]
            pending?.remove(key)
            if (pending?.isEmpty() == true) unconfirmed.remove(prefs)
        } else unconfirmed.getOrPut(prefs) { mutableSetOf() }.add(key)
        confirmed
    }

    fun keys(): Set<String> = synchronized(lock) { prefs.all.keys + unconfirmed[prefs].orEmpty() }

    fun anyKey(matches: (String) -> Boolean): Boolean = synchronized(lock) {
        unconfirmed[prefs].orEmpty().any(matches) || prefs.all.keys.any(matches)
    }

    private fun stored(key: String): String? {
        val value = prefs.getString(key, null)
        if (value == null && prefs.contains(key)) throw IOException("Unreadable connection setting")
        return value
    }

    private companion object {
        val lock = Any()
        val unconfirmed = WeakHashMap<SharedPreferences, MutableSet<String>>()
    }
}
