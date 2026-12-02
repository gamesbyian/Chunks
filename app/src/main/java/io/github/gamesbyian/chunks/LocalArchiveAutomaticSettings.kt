package io.github.gamesbyian.chunks

import android.content.Context
import java.security.MessageDigest

/** Persistent Local-only timing preferences. The caller still needs an exact output approval. */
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
    fun automaticApproval(infoHash: String, savePath: String): Approval? {
        val key = approvalKey(infoHash, savePath) ?: return null
        return synchronized(writes) {
            val values = read()
            if (!values.enabled || !approvedLocked(key)) return@synchronized null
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

    /** The current transfer and its exact save path, with no raw path stored in the rule. */
    fun approved(infoHash: String, savePath: String): Boolean {
        val key = approvalKey(infoHash, savePath) ?: return false
        return synchronized(writes) { approvedLocked(key) }
    }

    private fun approvedLocked(key: String): Boolean =
        !approvalsUnconfirmed && try { key in approvals() } catch (_: RuntimeException) { false }

    fun setApproved(infoHash: String, savePath: String, approved: Boolean): Boolean {
        val key = approvalKey(infoHash, savePath) ?: return false
        return synchronized(writes) {
            val saved = try {
                val before = confirmedApprovals ?: approvals().toSet().also { confirmedApprovals = it }
                if (approved && key !in before && before.size >= 64) return@synchronized false
                val next = if (approved) before + key else before - key
                activeApprovals = activeApprovals - key
                store.edit().putStringSet(APPROVED, next).commit().also {
                    if (it) confirmedApprovals = next
                }
            } catch (_: RuntimeException) { false }
            approvalsUnconfirmed = !saved
            if (!saved) activeApprovals = emptyMap()
            saved
        }
    }

    private fun approvals(): Set<String> = store.getStringSet(APPROVED, emptySet()).orEmpty()

    private fun approvalKey(infoHash: String, savePath: String): String? {
        if (!infoHash.matches(INFO_HASH) || !savePath.startsWith('/') ||
            savePath.length > 4096 || '\u0000' in savePath) return null
        val bytes = "$infoHash\u0000$savePath".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private companion object {
        const val ENABLED = "automatic-enabled"
        const val EARLY = "early-verified-archive-sets"
        const val APPROVED = "approved-transfer-and-save-location"
        val INFO_HASH = Regex("[0-9a-f]{40}")
        val writes = Any()
        var timingUnconfirmed = false
        var approvalsUnconfirmed = false
        var confirmedApprovals: Set<String>? = null
        @Volatile var activeApprovals: Map<String, Any> = emptyMap()
    }
}
