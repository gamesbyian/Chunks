package io.github.gamesbyian.chunks

import android.content.SharedPreferences
import java.util.WeakHashMap

/** Confirmed state for a shortcut roster whose storage format belongs to its caller. */
internal class ShortcutPreferences<T : Any>(
    private val decode: (SharedPreferences) -> T?,
    private val write: SharedPreferences.Editor.(before: T?, after: T) -> Unit
) {
    data class Edit<T>(val saved: Boolean, val snapshot: T?)

    // A failed commit can expose tentative Android preference values to a newly opened editor.
    private val unconfirmed = WeakHashMap<SharedPreferences, T>()

    @Synchronized
    fun read(prefs: SharedPreferences): T? = unconfirmed[prefs] ?: decode(prefs)

    @Synchronized
    fun edit(prefs: SharedPreferences, update: (T) -> T?): Edit<T> {
        val before = read(prefs) ?: return Edit(false, null)
        val after = update(before) ?: return Edit(false, before)
        val repair = prefs in unconfirmed
        if (after == before && !repair) return Edit(true, before)
        val saved = try {
            prefs.edit().apply { write(before.takeUnless { repair }, after) }.commit()
        } catch (_: RuntimeException) { false }
        return if (saved) {
            unconfirmed.remove(prefs)
            Edit(true, after)
        } else {
            unconfirmed[prefs] = before
            Edit(false, before)
        }
    }
}
