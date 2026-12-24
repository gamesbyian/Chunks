package io.github.gamesbyian.chunks

import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReceipt
import io.github.gamesbyian.chunks.model.Units
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** O104: what deleting one transfer's own files should free, and what the volume then showed. Reads only. */
internal object LocalDeleteSpace {
    /** Blocks these exact files hold. Files not on disk yet hold none. Null unless every other file could be counted once. */
    fun allocated(files: List<File>): Long? = allocated(files) { file, totals ->
        val stat = Os.lstat(file.path)
        OsConstants.S_ISREG(stat.st_mode) && stat.st_ino > 0L &&
            totals.add(stat.st_dev, stat.st_ino, stat.st_size, stat.st_blocks, stat.st_nlink)
    }

    fun allocated(files: List<File>, record: (File, LocalInodeAccounting) -> Boolean): Long? = try {
        val totals = LocalInodeAccounting()
        val counted = files.all { Files.notExists(it.toPath(), LinkOption.NOFOLLOW_LINKS) || record(it, totals) }
        // Another name for the same file keeps its blocks in use.
        totals.allocatedBytes.takeIf { counted && !totals.outsideHardlinksPossible }
    } catch (_: Exception) { null }

    fun describe(allocated: Long?) = if (allocated == null) "The space this frees could not be measured."
        else "These files use about ${Units.bytes(allocated)} of storage; the space freed can differ."

    /** The volume holding [files]. A deleted folder's nearest remaining parent is on the same one, or the readings do not compare. */
    fun volume(files: List<File>): DownloadsSpaceChange? {
        val folder = generateSequence(files.firstOrNull()?.parentFile) { it.parentFile }.firstOrNull { it.isDirectory } ?: return null
        return DownloadsSpaceChange.at(folder)
    }

    /** Only after the files are confirmed absent. Null when no reading was taken before the deletion. */
    fun result(receipt: LocalDeleteDataReceipt): String? = receipt.volumeBefore?.let {
        DownloadsSpaceChange.describe(it, receipt.volumeAfter, "storage")
    }
}
