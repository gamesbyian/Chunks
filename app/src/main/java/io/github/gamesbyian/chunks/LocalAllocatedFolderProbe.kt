package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.LocalInodeAccounting
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.model.BoundedStorageWalk
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.CancellationException

/**
 * An observational snapshot of an app-owned POSIX download directory.
 *
 * st_blocks counts 512-byte disk blocks, not logical file length. Repeated
 * (device,inode) hardlinks inside the folder contribute allocation just once.
 * This is NOT a deletion authorization or a guarantee of reclaimable blocks:
 * providers, concurrent writers, reflinks, filesystem compression and links
 * elsewhere may change the true physical accounting.
 */
internal data class LocalAllocatedInventory(
    val allocatedBytes: Long?,
    val logicalBytes: Long?,
    val regularPaths: Int,
    val uniqueInodes: Int,
    val complete: Boolean,
    val externalHardlinkPossible: Boolean
)

internal object LocalAllocatedFolderProbe {
    const val MAX_ENTRIES = 50_000

    fun measure(folder: File?, maxEntries: Int = MAX_ENTRIES, checkCurrent: () -> Unit = {}): LocalAllocatedInventory =
        measureRoots(listOfNotNull(folder), maxEntries, checkCurrent)

    /** One entry budget and one device/inode ledger across all disjoint roots. */
    fun measureRoots(folders: List<File>, maxEntries: Int = MAX_ENTRIES,
                     checkCurrent: () -> Unit = {}): LocalAllocatedInventory {
        val walk = BoundedStorageWalk(maxEntries, checkCurrent)
        val empty = LocalAllocatedInventory(null, null, 0, 0, false, false)
        if (folders.isEmpty() || folders.any { !Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }) return empty
        var paths = 0
        var complete = true
        val accounting = LocalInodeAccounting()
        try {
            for (folder in folders) {
                checkCurrent()
                if (!walk.remaining) { complete = false; break }
                val root = folder.toPath()
                val initial = Os.lstat(root.toString())
                require(OsConstants.S_ISDIR(initial.st_mode))
                val rootDevice = initial.st_dev
                val scanned = walk.measure(root, directoryCurrent = { dir ->
                    dir == root || observed {
                        val stat = Os.lstat(dir.toString())
                        OsConstants.S_ISDIR(stat.st_mode) && stat.st_dev == rootDevice
                    }
                }) { file, attrs ->
                    paths++
                    observed {
                        val stat = Os.lstat(file.toString())
                        OsConstants.S_ISREG(stat.st_mode) && stat.st_dev == rootDevice &&
                            stat.st_size >= 0L && stat.st_blocks >= 0L && stat.st_nlink >= 1L &&
                            attrs.size() == stat.st_size && accounting.add(stat.st_dev, stat.st_ino,
                                stat.st_size, stat.st_blocks, stat.st_nlink)
                    }
                }
                val after = Os.lstat(root.toString())
                if (!scanned || after.st_dev != rootDevice || after.st_ino != initial.st_ino ||
                    !OsConstants.S_ISDIR(after.st_mode)) complete = false
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            complete = false
        }
        // st_nlink can also include links outside the measured folders.
        return LocalAllocatedInventory(accounting.allocatedBytes, accounting.logicalBytes, paths,
            accounting.uniqueInodes, complete, accounting.outsideHardlinksPossible)
    }

    private inline fun observed(probe: () -> Boolean): Boolean = try {
        probe()
    } catch (_: Exception) {
        false
    }
}
