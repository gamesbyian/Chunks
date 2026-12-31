package io.github.gamesbyian.chunks

import android.content.Context
import org.json.JSONArray
import java.security.MessageDigest

internal data class LocalPlaceShortcuts(val pinned: String? = null, val recent: List<String> = emptyList()) {
    companion object {
        fun key(place: LocalDownloadPlace): String =
            MessageDigest.getInstance("SHA-256")
                .digest(LocalAddPlacePolicy.identity(place).toByteArray(Charsets.UTF_8))
                .toHexString()
    }

    data class Row(val choice: LocalPlaceChoice, val pinned: Boolean)

    fun rows(choices: List<LocalPlaceChoice>): List<Row> {
        if (pinned == null && recent.isEmpty()) return choices.map { Row(it, false) }
        return choices.map { choice ->
            val fingerprint = key(choice.place)
            val isPinned = fingerprint == pinned
            val rank = if (isPinned) -1 else recent.indexOf(fingerprint).takeIf { it >= 0 } ?: Int.MAX_VALUE
            rank to Row(choice, isPinned)
        }.sortedBy { it.first }.map { it.second }
    }
}

/** Place shortcuts are device-local preferences. Persist only fingerprints of exact Place roots. */
internal class LocalPlaceShortcutStore(context: Context) {
    companion object {
        private const val MAX_RECENT = 8
        private const val PINNED = "pinned"
        private const val RECENT = "recent"
        private val FINGERPRINT = Regex("[0-9a-f]{64}")
        private val lock = Any()
    }

    private val prefs = context.applicationContext.getSharedPreferences("local-place-shortcuts-v1", Context.MODE_PRIVATE)

    fun read(): LocalPlaceShortcuts = synchronized(lock) { readLocked() }

    private fun readLocked(): LocalPlaceShortcuts {
        val values = prefs.all
        val pinned = (values[PINNED] as? String)?.takeIf(FINGERPRINT::matches)
        val packed = values[RECENT] as? String
        val recent = if (packed != null && packed.length <= MAX_RECENT * 68 + 2) {
            val array = runCatching { JSONArray(packed) }.getOrNull()
            if (array != null && array.length() <= MAX_RECENT) {
                List(array.length()) { array.optString(it) }.filter(FINGERPRINT::matches).distinct()
            } else emptyList()
        } else emptyList()
        return LocalPlaceShortcuts(pinned, recent)
    }

    fun pin(choice: LocalPlaceChoice?): LocalPlaceShortcuts? = synchronized(lock) {
        if (choice != null && !choice.verified) return null
        val current = readLocked()
        val pinned = choice?.let { LocalPlaceShortcuts.key(it.place) }
        val edit = prefs.edit()
        if (pinned == null) edit.remove(PINNED) else edit.putString(PINNED, pinned)
        if (edit.commit()) current.copy(pinned = pinned) else null
    }

    fun rememberChoice(choice: LocalPlaceChoice): LocalPlaceShortcuts? = synchronized(lock) {
        if (!choice.verified) return null
        val current = readLocked()
        val key = LocalPlaceShortcuts.key(choice.place)
        val recent = buildList(MAX_RECENT) {
            add(key)
            for (previous in current.recent) {
                if (size == MAX_RECENT) break
                if (previous != key) add(previous)
            }
        }
        if (prefs.edit().putString(RECENT, JSONArray(recent).toString()).commit())
            current.copy(recent = recent) else null
    }

    fun clearRecent(): LocalPlaceShortcuts? = synchronized(lock) {
        val current = readLocked()
        if (prefs.edit().remove(RECENT).commit()) current.copy(recent = emptyList()) else null
    }
}
