package io.github.gamesbyian.chunks.storage

import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileDescriptor
import java.io.IOException

/** Android admission for an existing regular file. Callers own the descriptor and feature-specific identity checks. */
internal object PinnedRegularFile {
    class NotRegular : IOException("Read source is not a regular file")

    fun open(file: File): FileDescriptor = open(file, closeAfterRead = false) { fd, _ -> fd }

    inline fun <T> inspect(file: File, read: (FileDescriptor, StructStat) -> T): T =
        open(file, closeAfterRead = true, read)

    private inline fun <T> open(
        file: File, closeAfterRead: Boolean, read: (FileDescriptor, StructStat) -> T
    ): T {
        // Open before classifying the inode, without following a final symlink or waiting on a FIFO.
        val fd = Os.open(file.absolutePath, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or
            OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        var close = true
        try {
            val stat = Os.fstat(fd)
            if (!OsConstants.S_ISREG(stat.st_mode)) throw NotRegular()
            return read(fd, stat).also { close = closeAfterRead }
        } finally {
            if (close) Os.close(fd)
        }
    }
}
