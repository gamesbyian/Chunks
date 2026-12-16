package io.github.gamesbyian.chunks

import android.system.OsConstants
import android.system.StructStat

/** Point-in-time physical identity shared by bounded Local byte readers.
 * Include nanoseconds where the filesystem supplies them. This is not a
 * cryptographic byte identity or protection from every concurrent writer.
 */
internal data class LocalPinnedReadIdentity(
    val dev: Long, val inode: Long, val size: Long,
    val modified: Long, val changed: Long,
    val modifiedNanos: Long = 0, val changedNanos: Long = 0
) {
    fun matches(stat: StructStat): Boolean =
        OsConstants.S_ISREG(stat.st_mode) && from(stat) == this

    companion object {
        fun from(stat: StructStat) = LocalPinnedReadIdentity(
            stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime, stat.st_ctime,
            stat.st_mtim.tv_nsec, stat.st_ctim.tv_nsec)
    }
}
