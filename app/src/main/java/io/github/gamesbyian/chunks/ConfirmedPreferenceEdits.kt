package io.github.gamesbyian.chunks

import android.content.SharedPreferences
import java.util.WeakHashMap

/** Serializes preference edits and keeps the previous confirmed state if Android cannot commit. */
internal class ConfirmedPreferenceEdits<T : Any> {
    data class Edit<T>(val saved: Boolean, val snapshot: T?)

    // A failed commit can expose tentative Android preference values to a newly opened editor.
    private val unconfirmed = WeakHashMap<SharedPreferences, T?>()

    @Synchronized
    fun read(prefs: SharedPreferences, decode: (SharedPreferences) -> T?): T? =
        if (prefs in unconfirmed) unconfirmed[prefs] else decode(prefs)

    @Synchronized
    fun reset(prefs: SharedPreferences, decode: (SharedPreferences) -> T?): Boolean =
        commit(prefs, read(prefs, decode)) { clear() }

    @Synchronized
    fun edit(
        prefs: SharedPreferences,
        decode: (SharedPreferences) -> T?,
        update: (T) -> T?,
        write: SharedPreferences.Editor.(before: T?, after: T) -> Unit
    ): Edit<T> {
        val before = read(prefs, decode) ?: return Edit(false, null)
        val after = update(before) ?: return Edit(false, before)
        val repair = prefs in unconfirmed
        if (after == before && !repair) return Edit(true, before)
        return if (commit(prefs, before) { write(before.takeUnless { repair }, after) }) Edit(true, after)
        else Edit(false, before)
    }

    private fun commit(prefs: SharedPreferences, before: T?, change: SharedPreferences.Editor.() -> Unit): Boolean {
        val saved = try { prefs.edit().apply(change).commit() } catch (_: RuntimeException) { false }
        if (saved) unconfirmed.remove(prefs) else unconfirmed[prefs] = before
        return saved
    }
}
