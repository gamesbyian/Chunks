package io.github.gamesbyian.chunks.storage

import android.content.SharedPreferences
import java.util.WeakHashMap

/**
 * Serializes preference edits and keeps the previous confirmed state if Android cannot commit.
 *
 * [whileUnconfirmed] says what may apply after a failed edit: by default the state from before it. An owner whose edits
 * can withdraw permission returns that state without the permission, so a withdrawal holds in this process at once. It
 * is still [unconfirmed]: the stored value returns with the next process unless the edit is tried again and commits.
 */
internal class ConfirmedPreferenceEdits<T : Any>(
    private val whileUnconfirmed: (before: T, after: T) -> T = { before, _ -> before }
) {
    data class Edit<T>(val saved: Boolean, val snapshot: T?)

    /** [effective] is what applies now; [wanted] is what the person last asked for and may try to save again. */
    data class Unconfirmed<T>(val effective: T?, val wanted: T?)

    // A failed commit can expose tentative Android preference values to a newly opened editor.
    private val unconfirmed = WeakHashMap<SharedPreferences, Unconfirmed<T>>()

    @Synchronized
    fun read(prefs: SharedPreferences, decode: (SharedPreferences) -> T?): T? =
        if (prefs in unconfirmed) unconfirmed[prefs]?.effective else decode(prefs)

    @Synchronized
    fun unconfirmed(prefs: SharedPreferences): Unconfirmed<T>? = unconfirmed[prefs]

    @Synchronized
    fun reset(prefs: SharedPreferences, decode: (SharedPreferences) -> T?): Boolean =
        commit(prefs, Unconfirmed(read(prefs, decode), null)) { clear() }

    @Synchronized
    fun edit(
        prefs: SharedPreferences,
        decode: (SharedPreferences) -> T?,
        update: (T) -> T?,
        write: SharedPreferences.Editor.(before: T?, after: T) -> Unit
    ) = edit(prefs, decode, update, false, write)

    /** With [rewriteUnchanged], also writes an equal value: for a record whose stored form can be older than what it decodes to. */
    @Synchronized
    fun edit(
        prefs: SharedPreferences,
        decode: (SharedPreferences) -> T?,
        update: (T) -> T?,
        rewriteUnchanged: Boolean,
        write: SharedPreferences.Editor.(before: T?, after: T) -> Unit
    ): Edit<T> {
        val before = read(prefs, decode) ?: return Edit(false, null)
        val after = update(before) ?: return Edit(false, before)
        val repair = prefs in unconfirmed
        if (after == before && !repair && !rewriteUnchanged) return Edit(true, before)
        val withheld = whileUnconfirmed(before, after)
        return if (commit(prefs, Unconfirmed(withheld, after)) { write(before.takeUnless { repair }, after) }) Edit(true, after)
        else Edit(false, withheld)
    }

    private fun commit(prefs: SharedPreferences, otherwise: Unconfirmed<T>, change: SharedPreferences.Editor.() -> Unit): Boolean {
        val saved = try { prefs.edit().apply(change).commit() } catch (_: RuntimeException) { false }
        if (saved) unconfirmed.remove(prefs) else unconfirmed[prefs] = otherwise
        return saved
    }
}
