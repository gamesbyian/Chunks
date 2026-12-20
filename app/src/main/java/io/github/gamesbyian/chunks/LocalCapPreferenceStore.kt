package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.StorageBudget
import io.github.gamesbyian.chunks.model.StorageWarning
import io.github.gamesbyian.chunks.model.StorageWarningHysteresis
import java.io.File
import java.security.MessageDigest

/**
 * Opt-in *advisory* limit for one app-specific local download root.
 *
 * The fingerprinted canonical root prevents silently applying an old setting
 * to a different mounted volume. No transfer pausing, notifications, physical
 * disk-allocation claim, backing-file deletion or remote-server operations.
 */
internal class LocalCapPreferenceStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "chunks-local-cap-v1", Context.MODE_PRIVATE
    )

    private fun key(root: File): String? {
        val path = try { root.canonicalPath } catch (_: Exception) { return null }
        if (!java.nio.file.Files.isDirectory(root.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun get(root: File?): Long? {
        return readCap(root?.let(::key) ?: return null)
    }

    fun volume(id: java.util.UUID) = readCap("volume_$id")

    fun percent(root: File?) = root?.let(::key)?.let(::readPercent)
    fun volumePercent(id: java.util.UUID) = readPercent("volume_$id")
    private fun readPercent(id: String) = try {
        preferences.getInt("percent_$id", 0).takeIf { it in 1..99 }
    } catch (_: ClassCastException) { null }

    private fun readCap(id: String): Long? {
        val raw = try { preferences.getLong("cap_" + id, 0L) }
            catch (_: ClassCastException) { 0L }
        return raw.takeIf { it > 0L }
    }

    /** Commit failure must be shown as a failed setting save. */
    fun set(root: File?, bytes: Long?, percent: Int? = null): Boolean {
        return saveCap(root?.let(::key) ?: return false, bytes, percent)
    }

    fun setVolume(id: java.util.UUID, bytes: Long?, percent: Int? = null) = saveCap("volume_$id", bytes, percent)

    private fun saveCap(id: String, bytes: Long?, percent: Int?): Boolean {
        if (bytes != null && bytes <= 0L) return false
        if (percent != null && percent !in 1..99) return false
        val edit = preferences.edit()
        if (bytes == null || percent == null) edit.remove("percent_$id")
        else edit.putInt("percent_$id", percent)
        if (bytes == null) edit.remove("cap_" + id)
        else edit.putLong("cap_" + id, bytes)
        // Threshold history belongs to this cap and resets on explicit edit.
        return edit.remove("latch_" + id).commit()
    }

    /** Only call after a COMPLETE measured scan. No automatic alerts are posted. */
    fun observe(root: File?, capBytes: Long?, usedBytes: Long, freeBytes: Long?): StorageWarning? {
        return observeCap(root?.let(::key) ?: return null, capBytes, usedBytes, freeBytes)
    }

    fun observeVolume(id: java.util.UUID, cap: Long?, used: Long, free: Long?) =
        observeCap("volume_$id", cap, used, free)

    private fun observeCap(id: String, capBytes: Long?, usedBytes: Long, freeBytes: Long?): StorageWarning? {
        if (capBytes == null || usedBytes < 0L || readCap(id) != capBytes) return null
        val old = preferences.getString("latch_" + id, null)?.let {
            runCatching { StorageWarning.valueOf(it) }.getOrNull()
        } ?: StorageWarning.NONE
        val decision = StorageWarningHysteresis.transition(
            StorageBudget(id, capBytes, usedBytes, freeBytes), old
        )
        // A failure to record the latch must not result in claiming a new notice.
        return if (preferences.edit().putString("latch_" + id, decision.nextLatch.name).commit())
            decision.newNotice else null
    }
}
