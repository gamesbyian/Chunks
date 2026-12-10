package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.rpc.StoppedRemoteAddPlan
import java.security.MessageDigest
import org.json.JSONArray

/**
 * Only locations of *verified successful custom Adds*, never guessed or failed
 * targets. A recent is a suggestion, not proof that the host path still exists
 * or permits writes today. Using it still requires the regular Add readback.
 *
 * Scope includes the current endpoint and authenticated account, then is
 * irreversibly fingerprinted before becoming a preference key. Paths are
 * device-private Chunks UI metadata; no passwords, magnets or torrent names.
 */
internal class RecentRemotePlaceStore(
    context: Context,
    private val validParent: (String) -> Boolean = { isValidParent(it) }
) {
    companion object {
        const val MAX_RECENT = 8
        private val lock = Any()
        private val failedPinCommits = mutableMapOf<String, String?>()
        private const val PREFS = "chunks_recent_remote_places_v1"
        private const val VALIDATION_MAGNET =
            "magnet:?xt=urn:btih:0000000000000000000000000000000000000000"

        /** The one rule for an acceptable remote parent folder (recent, saved default, typed). */
        fun isValidParent(value: String): Boolean =
            runCatching { StoppedRemoteAddPlan.fromMagnet(VALIDATION_MAGNET, value) }.isSuccess
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun places(scope: String): List<String> = synchronized(lock) {
        try { decode(prefs.getString(key(scope), null)) } catch (_: ClassCastException) { emptyList() }
    }

    fun pinned(scope: String): String? = synchronized(lock) {
        val prefKey = key(scope) + "_pin"
        if (failedPinCommits.containsKey(prefKey)) failedPinCommits[prefKey]
        else try { prefs.getString(prefKey, null)?.takeIf(validParent) } catch (_: ClassCastException) { null }
    }

    /** A favorite must come from this account's independently verified recent folders. */
    fun replacePin(scope: String, expected: String?, parent: String?, authorized: () -> Boolean): Boolean =
        synchronized(lock) {
            if (pinned(scope) != expected || (parent != null && parent !in places(scope)) || !authorized()) return false
            val prefKey = key(scope) + "_pin"
            val editor = prefs.edit()
            if (parent == null) editor.remove(prefKey) else editor.putString(prefKey, parent)
            val committed = try { editor.commit() } catch (_: SecurityException) { false }
            if (!committed) {
                failedPinCommits[prefKey] = expected
                return false
            }
            failedPinCommits.remove(prefKey)
            pinned(scope) == parent
        }

    /** Clear only this account's recent suggestions. Its saved default has a separate key. */
    fun clearRecent(scope: String, authorized: () -> Boolean = { true }): Boolean = synchronized(lock) {
        val prefKey = key(scope)
        if (!authorized()) return false
        try {
            prefs.edit().remove(prefKey).commit() && !prefs.contains(prefKey)
        } catch (_: SecurityException) {
            false
        }
    }

    /** The Forget flow has confirmed removal of this exact account's saved login. */
    fun clearForgottenAccountShortcuts(scope: String): Boolean = synchronized(lock) {
        val recent = key(scope)
        val pin = recent + "_pin"
        val saved = try { prefs.edit().remove(recent).remove(pin).commit() }
            catch (_: SecurityException) { false }
        if (!saved) return false
        failedPinCommits.remove(pin)
        !prefs.contains(recent) && !prefs.contains(pin)
    }

    /**
     * Called only after exact-hash/destination readback of a custom Add.
     * Return false on persistence failure; no optimistic phantom recent.
     */
    fun recordVerifiedCustom(scope: String, parent: String, authorized: () -> Boolean = { true }): Boolean = synchronized(lock) {
        require(validParent(parent)) { "Invalid remote parent Place" }
        if (!authorized()) return false
        val prefKey = key(scope)
        try {
            val newList = (listOf(parent) + decode(prefs.getString(prefKey, null)))
                .distinct().take(MAX_RECENT)
            val packed = JSONArray().apply { newList.forEach { put(it) } }.toString()
            prefs.edit().putString(prefKey, packed).commit()
        } catch (_: ClassCastException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /**
     * The person's saved default Add folder for this exact account, used when they leave
     * the per-Add folder empty. It outranks rTorrent's own `directory.default` and is still
     * sent as an explicit `d.directory.set` with the ordinary exact readback.
     */
    fun savedDefault(scope: String): String? = synchronized(lock) {
        prefs.getString(key(scope) + "_default", null)?.takeIf(validParent)
    }

    /** Null clears it. Returns false on an invalid path or persistence failure. */
    fun setSavedDefault(scope: String, parent: String?): Boolean = synchronized(lock) {
        val prefKey = key(scope) + "_default"
        if (parent == null) prefs.edit().remove(prefKey).commit()
        else if (!validParent(parent)) false
        else prefs.edit().putString(prefKey, parent).commit()
    }

    private fun decode(value: String?): List<String> {
        if (value == null || value.length !in 2..(MAX_RECENT * (4096 * 6 + 4) + 2)) return emptyList()
        return try {
            val array = JSONArray(value)
            if (array.length() > 64) emptyList()
            else (0 until array.length()).mapNotNull { index ->
                array.optString(index).takeIf(validParent)
            }.distinct().take(MAX_RECENT)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun key(scope: String): String {
        require(scope.isNotBlank() && scope.length <= 8192) { "Invalid remote profile scope" }
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(scope.toByteArray(Charsets.UTF_8))
        return "scope_" + bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
