package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TorrentIdentity
import android.content.Context
import java.security.MessageDigest

/** Saved timing preferences and one-process consent for an exact native Local registration. */
internal class LocalArchiveAutomaticSettings(context: Context) {
    private val store = context.applicationContext.getSharedPreferences("local-archive-automatic",
        Context.MODE_PRIVATE)

    data class Values(val enabled: Boolean = false, val early: Boolean = false) {
        fun allows(review: LocalArchiveInventory.Review) =
            enabled && (early || (review.allFilesVerified && review.torrentProgressPpm == 1_000_000))
    }

    class Approval internal constructor(
        val values: Values, internal val key: String, internal val generation: Any
    )

    /** Admission for one exact Local transfer under the current timing settings. */
    fun automaticApproval(infoHash: String, savePath: String, nativeToken: String, full: TorrentIdentity? = null): Approval? {
        val key = approvalKey(infoHash, savePath, full) ?: return null
        return synchronized(writes) {
            val values = read()
            if (!values.enabled || registrations[key] != nativeToken) return@synchronized null
            val generation = activeApprovals[key] ?: Any().also { activeApprovals = activeApprovals + (key to it) }
            Approval(values, key, generation)
        }
    }

    /** A retired approval cannot regain authority when the same setting is enabled again. */
    fun stillApproved(approval: Approval): Boolean = activeApprovals[approval.key] === approval.generation

    fun read(): Values = synchronized(writes) {
        if (timingUnconfirmed) return@synchronized Values()
        try {
            val snapshot = store.all
            Values(snapshot[ENABLED] == true, snapshot[EARLY] == true)
        } catch (_: RuntimeException) { Values() }
    }

    fun save(values: Values): Boolean = synchronized(writes) {
        activeApprovals = emptyMap()
        val saved = try {
            store.edit().putBoolean(ENABLED, values.enabled).putBoolean(EARLY, values.early).commit()
        } catch (_: RuntimeException) { false }
        timingUnconfirmed = !saved
        saved
    }

    /** No consent from a retired native registration transfers to the next registration. */
    fun approved(infoHash: String, savePath: String, nativeToken: String, full: TorrentIdentity? = null): Boolean {
        val key = approvalKey(infoHash, savePath, full) ?: return false
        return synchronized(writes) { registrations[key] == nativeToken }
    }

    val revocation get() = epoch.value

    fun revokeAll() = synchronized(writes) {
        activeApprovals = emptyMap()
        registrations.clear()
        epoch.value = Any()
    }

    fun setApproved(infoHash: String, savePath: String, nativeToken: String, approved: Boolean, full: TorrentIdentity? = null, reviewedEpoch: Any = revocation): Boolean {
        val key = approvalKey(infoHash, savePath, full) ?: return false
        if (nativeToken.isBlank() || nativeToken.length > 256) return false
        return synchronized(writes) {
            if (reviewedEpoch !== epoch.value) return@synchronized false
            if (approved) {
                if (key !in registrations && registrations.size >= 64) return@synchronized false
                if (registrations[key] != nativeToken) {
                    activeApprovals = activeApprovals - key
                    registrations[key] = nativeToken
                }
            } else if (registrations[key] == nativeToken) {
                activeApprovals = activeApprovals - key
                registrations.remove(key)
            }
            true
        }
    }

    private fun approvalKey(infoHash: String, savePath: String, full: TorrentIdentity?): String? {
        if (!infoHash.matches(INFO_HASH) || !savePath.startsWith('/') ||
            savePath.length > 4096 || '\u0000' in savePath) return null
        if (full != null && (full.v2 == null || full.legacyLocator() != infoHash)) return null
        val bytes = "${full?.encode() ?: infoHash}\u0000$savePath".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private companion object {
        const val ENABLED = "automatic-enabled"
        const val EARLY = "early-verified-archive-sets"
        val INFO_HASH = Regex("[0-9a-f]{40}")
        val writes = Any()
        val epoch = androidx.compose.runtime.mutableStateOf(Any())
        var timingUnconfirmed = false
        // The legacy disk key identifies only the hash and path. It grants no authority here.
        val registrations = mutableMapOf<String, String>()
        @Volatile var activeApprovals: Map<String, Any> = emptyMap()
    }
}
