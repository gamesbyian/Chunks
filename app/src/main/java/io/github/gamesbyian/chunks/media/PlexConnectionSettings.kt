package io.github.gamesbyian.chunks.media

import android.content.SharedPreferences
import android.util.Base64
import io.github.gamesbyian.chunks.AndroidKeystoreSealingKeys
import io.github.gamesbyian.chunks.SealedBlob
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** A remembered Plex sign-in belongs to its verified origin and machine, independent of engine credentials. */
internal class PlexConnectionSettings(
    private val preferences: SharedPreferences,
    private val keys: (UUID) -> SealingKeys = { AndroidKeystoreSealingKeys(ALIAS + it) }
) {
    enum class Status { EMPTY, SAVED, HELD, UNREADABLE }

    data class Review(val id: UUID?, val status: Status)

    class SignIn internal constructor(
        val endpoint: String,
        val serverId: String,
        val token: String,
        private val generation: Long
    ) {
        fun current(): Boolean = synchronized(lock) { generation == changes.value }
        override fun toString() = "Plex sign-in (private)"
    }

    private data class Record(val id: UUID, val ciphertext: String)

    fun review(): Review = synchronized(lock) {
        try {
            val record = stored() ?: return@synchronized Review(null, Status.EMPTY)
            Review(record.id, if (record.ciphertext.isEmpty() || record.id in held) Status.HELD else Status.SAVED)
        } catch (_: Exception) {
            Review(null, Status.UNREADABLE)
        }
    }

    /** Opening a saved sign-in never creates a key or contacts Plex. */
    fun open(expected: Review): SignIn? = synchronized(lock) {
        if (expected.status != Status.SAVED || expected != review()) return@synchronized null
        try {
            val record = requireNotNull(stored())
            val key = keys(record.id).decryptionKey() ?: return@synchronized null
            val clear = SealedBlob.open(key, Base64.decode(record.ciphertext, Base64.NO_WRAP))
            val row = ExactRpcJson.objectBody(clear.decodeToString(throwOnInvalidSequence = true))
            val endpoint = row.get("endpoint") as String
            val server = row.get("server") as String
            val token = row.get("token") as String
            if (row.length() != 4 || row.get("id") != record.id.toString() ||
                PlexLibraryScan.endpoint(endpoint) != endpoint || !PlexLibraryScan.validServerId(server) ||
                token != token.trim() || !PlexLibraryScan.validToken(token)) return@synchronized null
            SignIn(endpoint, server, token, changes.value)
        } catch (_: Exception) {
            null
        }
    }

    /** The caller supplies a fresh, explicitly reviewed Plex identity observed using this sign-in. */
    fun remember(verified: PlexLibraryScan.Snapshot, inputToken: String, authorized: () -> Boolean): Boolean =
        synchronized(lock) {
            val token = inputToken.trim()
            if (review().status != Status.EMPTY || PlexLibraryScan.endpoint(verified.endpoint) != verified.endpoint ||
                !PlexLibraryScan.validServerId(verified.serverId) || !PlexLibraryScan.validToken(token) || !authorized())
                return@synchronized false
            val id = UUID.randomUUID()
            val key = keys(id)
            val committed = try {
                val clear = JSONObject().put("id", id.toString()).put("endpoint", verified.endpoint)
                    .put("server", verified.serverId).put("token", token).toString().encodeToByteArray()
                val packed = Base64.encodeToString(SealedBlob.seal(key.encryptionKey(), clear), Base64.NO_WRAP)
                authorized() && preferences.edit().putString(RECORD, "$id:$packed").commit() &&
                    stored() == Record(id, packed)
            } catch (_: Exception) { false }
            if (!committed || !authorized()) {
                // A failed commit can update the preferences cache. Any later successful write
                // must not turn it into a sign-in that the original action did not confirm.
                if (review().id == id) holdAndErase(id) else eraseKey(key)
                changes.value++
                return@synchronized false
            }
            changes.value++
            true
        }

    fun forget(expected: Review): Boolean = synchronized(lock) {
        val id = expected.id ?: return@synchronized false
        if (expected != review()) return@synchronized false
        changes.value++
        holdAndErase(id)
    }

    private fun holdAndErase(id: UUID): Boolean {
        held += id
        val erased = eraseKey(keys(id))
        // Keep a credential-free record naming the exact key if deletion could not be confirmed.
        val saved = try {
            val edit = preferences.edit()
            if (erased) edit.remove(RECORD) else edit.putString(RECORD, "$id:")
            edit.commit() && (if (erased) stored() == null else stored() == Record(id, ""))
        } catch (_: Exception) { false }
        if (erased && saved) held.remove(id)
        return erased && saved
    }

    private fun eraseKey(key: SealingKeys): Boolean {
        try { key.erase() } catch (_: Exception) { /* Verify the actual state below. */ }
        return try { key.decryptionKey() == null } catch (_: Exception) { false }
    }

    private fun stored(): Record? {
        val raw = preferences.getString(RECORD, null) ?: return null
        require(raw.length in 37..16_384 && raw[36] == ':')
        val id = UUID.fromString(raw.substring(0, 36))
        require(id.toString() == raw.substring(0, 36))
        return Record(id, raw.substring(37))
    }

    companion object {
        internal const val RECORD = "plex_sign_in_v1"
        internal const val ALIAS = "chunks_plex_sign_in_v1_"
        private val lock = Any()
        private val held = mutableSetOf<UUID>()
        private val changes = MutableStateFlow(0L)
        val revision = changes.asStateFlow()
    }
}
