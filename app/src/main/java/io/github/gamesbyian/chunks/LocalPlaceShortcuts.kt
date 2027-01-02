package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.ConfirmedPreferenceEdits
import android.content.Context
import android.content.SharedPreferences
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
        private val persistence = ConfirmedPreferenceEdits<LocalPlaceShortcuts>()
        private val write: SharedPreferences.Editor.(LocalPlaceShortcuts?, LocalPlaceShortcuts) -> Unit = { before, after ->
            if (before == null || before.pinned != after.pinned) {
                if (after.pinned == null) remove(PINNED) else putString(PINNED, after.pinned)
            }
            if (before?.recent != after.recent) {
                if (after.recent.isEmpty()) remove(RECENT)
                else putString(RECENT, JSONArray(after.recent).toString())
            }
        }

        private fun read(prefs: SharedPreferences): LocalPlaceShortcuts {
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
    }

    private val prefs = context.applicationContext.getSharedPreferences("local-place-shortcuts-v1", Context.MODE_PRIVATE)

    fun read(): LocalPlaceShortcuts = checkNotNull(persistence.read(prefs, ::read))

    fun pin(choice: LocalPlaceChoice?): LocalPlaceShortcuts? = edit { current ->
        if (choice != null && !choice.verified) null
        else current.copy(pinned = choice?.let { LocalPlaceShortcuts.key(it.place) })
    }

    fun rememberChoice(choice: LocalPlaceChoice): LocalPlaceShortcuts? = edit { current ->
        if (!choice.verified) return@edit null
        val key = LocalPlaceShortcuts.key(choice.place)
        if (current.recent.firstOrNull() == key) return@edit current
        val recent = buildList(MAX_RECENT) {
            add(key)
            for (previous in current.recent) {
                if (size == MAX_RECENT) break
                if (previous != key) add(previous)
            }
        }
        current.copy(recent = recent)
    }

    fun clearRecent(): LocalPlaceShortcuts? = edit { it.copy(recent = emptyList()) }

    private fun edit(update: (LocalPlaceShortcuts) -> LocalPlaceShortcuts?): LocalPlaceShortcuts? {
        val result = persistence.edit(prefs, ::read, update, write)
        return if (result.saved) result.snapshot else null
    }
}
