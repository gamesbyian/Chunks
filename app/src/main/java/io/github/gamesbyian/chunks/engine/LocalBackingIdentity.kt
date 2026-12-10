package io.github.gamesbyian.chunks.engine

import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Device, inode and length of one regular file, observed without following a final symbolic
 * link. Carried from the last check of a selected descriptor to the engine's commit boundary,
 * so a path replaced in between is refused rather than durably bound. Null when unobservable.
 * Shipping Android uses the kernel's lstat/fstat; JVM tests (SDK_INT == 0) use the JDK "unix"
 * attribute view of the same syscall.
 */
internal data class LocalBackingIdentity(val device: Long, val inode: Long, val size: Long) {
    companion object {
        fun of(path: Path): LocalBackingIdentity? {
            if (Build.VERSION.SDK_INT != 0) try {
                val stat = Os.lstat(path.toString())
                return if (OsConstants.S_ISREG(stat.st_mode)) LocalBackingIdentity(stat.st_dev, stat.st_ino, stat.st_size) else null
            } catch (_: Throwable) { /* fall through to the JDK view of lstat */ }
            return try {
                val attributes = Files.readAttributes(path, "unix:dev,ino,size,mode", LinkOption.NOFOLLOW_LINKS)
                val mode = (attributes["mode"] as Number).toInt()
                if (mode and 0xF000 != 0x8000) null else LocalBackingIdentity(
                    (attributes["dev"] as Number).toLong(), (attributes["ino"] as Number).toLong(),
                    (attributes["size"] as Number).toLong())
            } catch (_: Throwable) { null }
        }

        fun of(descriptor: FileDescriptor): LocalBackingIdentity? = try {
            val stat = Os.fstat(descriptor)
            if (OsConstants.S_ISREG(stat.st_mode)) LocalBackingIdentity(stat.st_dev, stat.st_ino, stat.st_size) else null
        } catch (_: Throwable) { null }
    }
}
