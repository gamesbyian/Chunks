package io.github.gamesbyian.chunks

import android.os.Environment
import android.system.Os
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval

/** Owned Downloads publications are limited to the primary external volume.
 * Measure blocks after the provider has closed the file and the row is confirmed absent. */
internal data class DownloadsSpaceChange(
    val device: Long, val blockSize: Long, val blocks: Long, val free: Long
) {
    private fun valid() = blockSize > 0 && blocks > 0 && free in 0..blocks

    fun delta(after: DownloadsSpaceChange): Long? {
        if (!valid() || !after.valid() || device != after.device ||
            blockSize != after.blockSize || blocks != after.blocks) return null
        return try { Math.multiplyExact(after.free - free, blockSize) }
        catch (_: ArithmeticException) { null }
    }

    companion object {
        @Suppress("DEPRECATION")
        fun sample(): DownloadsSpaceChange? = try {
            val path = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
            val device = Os.stat(path).st_dev
            val fs = Os.statvfs(path)
            DownloadsSpaceChange(device, fs.f_frsize, fs.f_blocks, fs.f_bfree).takeIf { Os.stat(path).st_dev == device }
        } catch (_: Exception) { null }

        fun report(result: OwnedMediaStoreCopyRemoval.Result, before: DownloadsSpaceChange?,
                   after: DownloadsSpaceChange?): OwnedMediaStoreCopyRemoval.Result {
            if (result.outcome != OwnedMediaStoreCopyRemoval.Outcome.REMOVED) return result
            val bytes = if (after == null) null else before?.delta(after)
            val text = when {
                bytes == null || bytes == Long.MIN_VALUE -> "Free space change unavailable."
                bytes == 0L -> "No immediate change in free space."
                bytes > 0 -> "Free space increased by $bytes bytes."
                else -> "Free space decreased by ${-bytes} bytes."
            }
            return result.copy(message = result.message + "\n$text This measures the whole Downloads volume. Other activity and delayed cleanup can affect it.")
        }
    }
}
