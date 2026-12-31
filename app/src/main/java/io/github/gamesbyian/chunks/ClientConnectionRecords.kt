package io.github.gamesbyian.chunks

import android.content.Context
import android.content.SharedPreferences
import java.io.IOException
import java.util.WeakHashMap
import io.github.gamesbyian.chunks.l10n.tr

/** Exact string records that control the route or trust of a remote connection. */
internal class ClientConnectionRecords(context: Context, file: String) {
    private val app = context.applicationContext
    private val prefs by lazy { app.getSharedPreferences(file, Context.MODE_PRIVATE) }

    fun read(key: String): String? = synchronized(lock) {
        if (unconfirmed[prefs]?.contains(key) == true) throw IOException(tr("client_connection_records.connection_setting_could_not_be_confirmed",
            "Connection setting could not be confirmed"))
        stored(key)
    }

    /** Android may expose the new in-memory value even when persistence failed. */
    fun write(key: String, value: String?): Boolean = synchronized(lock) {
        val preferences = try { prefs } catch (_: RuntimeException) { return@synchronized false }
        val confirmed = try {
            val edit = preferences.edit()
            if (value == null) edit.remove(key) else edit.putString(key, value)
            edit.commit() && stored(key) == value
        } catch (_: Exception) { false }
        if (confirmed) {
            val pending = unconfirmed[preferences]
            pending?.remove(key)
            if (pending?.isEmpty() == true) unconfirmed.remove(preferences)
        } else unconfirmed.getOrPut(preferences) { mutableSetOf() }.add(key)
        confirmed
    }

    fun keys(): Set<String> = synchronized(lock) { prefs.all.keys + unconfirmed[prefs].orEmpty() }

    fun anyKey(matches: (String) -> Boolean): Boolean = synchronized(lock) {
        unconfirmed[prefs].orEmpty().any(matches) || prefs.all.keys.any(matches)
    }

    private fun stored(key: String): String? {
        val value = prefs.getString(key, null)
        if (value == null && prefs.contains(key)) throw IOException(tr("client_connection_records.unreadable_connection_setting",
            "Unreadable connection setting"))
        return value
    }

    private companion object {
        val lock = Any()
        val unconfirmed = WeakHashMap<SharedPreferences, MutableSet<String>>()
    }
}
