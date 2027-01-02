package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.storage.readAllocatedFileStat
import io.github.gamesbyian.chunks.storage.LocalInodeAccounting
import io.github.gamesbyian.chunks.storage.DownloadsSpaceChange
import io.github.gamesbyian.chunks.model.Units
import java.io.File
import io.github.gamesbyian.chunks.l10n.tr

/** O104: what deleting one transfer's own files should free, and what the volume then showed. Reads only. */
internal object LocalDeleteSpace {
    /** Blocks these exact files hold. Files not on disk yet hold none. Null unless every other file could be counted once. */
    fun allocated(files: List<File>): Long? = allocated(files) { file, totals ->
        val stat = file.readAllocatedFileStat() ?: return@allocated true
        totals.add(stat.st_dev, stat.st_ino, stat.st_size, stat.st_blocks, stat.st_nlink)
    }

    fun allocated(files: List<File>, record: (File, LocalInodeAccounting) -> Boolean): Long? = try {
        val totals = LocalInodeAccounting()
        val counted = files.all { record(it, totals) }
        // Another name for the same file keeps its blocks in use.
        totals.allocatedBytes.takeIf { counted && !totals.outsideHardlinksPossible }
    } catch (_: Exception) { null }

    fun describe(allocated: Long?) = if (allocated == null) tr("common.the_space_this_frees_could_not_be",
        "The space this frees could not be measured.")
        else tr("local_delete_space.these_files_use_about_of_storage_the",
            "These files use about {allocated} of storage; the space freed can differ.",
            Units.bytes(allocated))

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
