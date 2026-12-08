package io.github.gamesbyian.chunks

import android.content.Context
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Private, device-local user notes. Exact authenticated account scope + verified
 * infohash; no transfer metadata, engine, tracker, file or provider mutation.
 * A note is a separate Chunks field. Sharing requires an enabled exact owner and a fresh review of the note.
 */
internal class TransferNotesStore(context: Context) {
    companion object {
        const val MAX_LENGTH = 4_000
        private val lock = Any()
        // commit(false) can change SharedPreferences' process-memory cache. Keep that
        // exact key fenced across editor/store instances until an explicit successful
        // commit. A fresh process instead reads the actual persisted preference.
        private val unverifiedKeys = mutableSetOf<String>()
        private val hashPattern = Regex("(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})")
        private val exportEpoch = MutableStateFlow(0L)
        val exportRevision = exportEpoch.asStateFlow()
    }

    enum class SaveStatus { VERIFIED, CONFLICT, UNVERIFIED }
    data class SaveResult(val status: SaveStatus, val observed: String)
    data class Observation(val text: String, val writeUnverified: Boolean)

    private val prefs = context.applicationContext.getSharedPreferences(
        "chunks_private_transfer_notes_v1", Context.MODE_PRIVATE
    )

    /** Missing is empty. Unreadable or invalid stored data must not become a writable empty note. */
    fun read(scope: String, hash: String): Observation = synchronized(lock) {
        val key = key(scope, hash)
        Observation(readKey(key), key in unverifiedKeys)
    }

    fun sharingAllowed(scope: String): Boolean = synchronized(lock) {
        val key = sharingKey(scope)
        key !in unverifiedKeys && prefs.getBoolean(key, false)
    }

    fun setSharingAllowed(scope: String, allowed: Boolean): Boolean = synchronized(lock) {
        val key = sharingKey(scope)
        exportEpoch.value++
        unverifiedKeys.add(key)
        val editor = prefs.edit()
        if (allowed) editor.putBoolean(key, true) else editor.remove(key)
        val verified = editor.commit() && prefs.getBoolean(key, false) == allowed
        if (verified) unverifiedKeys.remove(key)
        verified
    }

    /** The bytes contain exactly the user's reviewed saved text, with no transfer or account metadata added. */
    fun reviewedShareBytes(scope: String, hash: String, reviewed: String): ByteArray? = synchronized(lock) {
        if (matchesReviewedExport(scope, hash, reviewed)) reviewed.toByteArray(Charsets.UTF_8) else null
    }

    /** Store proof is gathered off the UI thread. A new note or permission write revokes it before committing. */
    fun reviewedClipboardRevision(scope: String, hash: String, reviewed: String): Long? = synchronized(lock) {
        exportEpoch.value.takeIf { matchesReviewedExport(scope, hash, reviewed) }
    }

    private fun matchesReviewedExport(scope: String, hash: String, reviewed: String): Boolean {
        if (reviewed.isEmpty() || !sharingAllowed(scope) || !Charsets.UTF_8.newEncoder().canEncode(reviewed)) return false
        val note = read(scope, hash)
        return !note.writeUnverified && note.text == reviewed
    }

    /** Compare the last reviewed value, commit explicitly, then observe the same key. */
    fun save(scope: String, hash: String, expected: String, proposed: String): SaveResult =
        synchronized(lock) {
            require(valid(proposed)) { "Invalid note" }
            val key = key(scope, hash)
            val before = readKey(key)
            if (before != expected) return@synchronized SaveResult(SaveStatus.CONFLICT, before)
            if (before == proposed && key !in unverifiedKeys)
                return@synchronized SaveResult(SaveStatus.VERIFIED, before)
            // Explicit same-value recovery must actually re-commit; no cached no-op
            // may clear an uncertain write. Exceptions after this point retain the fence.
            exportEpoch.value++
            unverifiedKeys.add(key)
            val editor = prefs.edit()
            if (proposed.isEmpty()) editor.remove(key) else editor.putString(key, proposed)
            val committed = editor.commit()
            val observed = readKey(key)
            val verified = committed && observed == proposed
            if (verified) unverifiedKeys.remove(key)
            SaveResult(if (verified) SaveStatus.VERIFIED else SaveStatus.UNVERIFIED, observed)
        }

    private fun readKey(key: String): String {
        val value = prefs.getString(key, null).orEmpty()
        check(valid(value)) { "Stored note is invalid" }
        return value
    }

    private fun valid(value: String): Boolean = value.length <= MAX_LENGTH && '\u0000' !in value

    private fun key(scope: String, hash: String): String {
        require(scope.isNotBlank() && scope.length <= 8192 && hashPattern.matches(hash)) {
            "Invalid exact transfer identity"
        }
        return "note_" + digest(scope + "\u0000" + hash.uppercase(Locale.ROOT))
    }

    private fun sharingKey(scope: String): String {
        require(scope.isNotBlank() && scope.length <= 8192) { "Invalid exact client scope" }
        return "note_share_" + digest(scope)
    }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
