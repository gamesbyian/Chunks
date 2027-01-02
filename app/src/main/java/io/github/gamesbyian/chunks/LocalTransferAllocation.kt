package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.LocalInodeAccounting
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import java.io.File
import java.nio.file.Path

internal fun checkLocalAllocation(root: File, files: List<LocalTransferFile>) =
    inspectLocalAllocation(root, files) { path, length, totals ->
        val stat = Os.lstat(path.toString())
        OsConstants.S_ISREG(stat.st_mode) && stat.st_size == length && stat.st_ino > 0L &&
            totals.add(stat.st_dev, stat.st_ino, length, stat.st_blocks, stat.st_nlink)
    }

/** The disk check has already rejected unsafe path components. No directory traversal or payload reads. */
internal fun inspectLocalAllocation(root: File, files: List<LocalTransferFile>,
    record: (Path, Long, LocalInodeAccounting) -> Boolean): LocalFileDiskCheck.Report {
    val totals = LocalInodeAccounting()
    var complete = true
    val report = LocalFileDiskCheck.inspect(root, files) { path, length ->
        if (complete) complete = try { record(path, length, totals) } catch (_: Exception) { false }
    }
    if (!complete || report.results.any {
        when (it.status) {
            LocalFileDiskCheck.Status.UNSAFE_PATH, LocalFileDiskCheck.Status.UNREADABLE,
            LocalFileDiskCheck.Status.FOLDER_UNAVAILABLE, LocalFileDiskCheck.Status.NOT_A_FILE -> true
            else -> false
        }
    }) return report
    return report.copy(allocation = LocalFileDiskCheck.Allocation(totals.logicalBytes ?: return report,
        totals.allocatedBytes ?: return report, totals.uniqueInodes, totals.outsideHardlinksPossible))
}
