package io.github.gamesbyian.chunks.storage

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.IOException

/** How a file is open, asked of the system itself: O_RDONLY, O_WRONLY or O_RDWR. */
internal object OpenFileAccess {
    /** Equal to no access mode, so that every comparison refuses a file whose mode cannot be read. */
    const val UNKNOWN = -1

    fun of(file: FileDescriptor): Int = if (Build.VERSION.SDK_INT >= 30)
        Os.fcntlInt(file, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE
    else try {
        // Android 10 does not offer fcntlInt to apps. A duplicate shares the open file, and so its mode.
        ParcelFileDescriptor.dup(file).use { parse(File("/proc/self/fdinfo/${it.fd}").readText()) }
    } catch (_: IOException) {
        UNKNOWN
    }

    /** The access mode in one /proc fdinfo record, whose flags are written in octal. */
    fun parse(info: String): Int {
        val flags = info.lineSequence().filter { it.startsWith("flags:") }.toList()
        // The two lowest bits are the access mode on every Linux architecture; 3 is not one.
        val mode = flags.singleOrNull()?.substringAfter(':')?.trim()?.toLongOrNull(8)?.and(3L)?.toInt()
        return mode?.takeIf { it <= 2 } ?: UNKNOWN
    }
}
