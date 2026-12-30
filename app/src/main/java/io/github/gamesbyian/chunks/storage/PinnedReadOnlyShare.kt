package io.github.gamesbyian.chunks.storage

import android.database.Cursor
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.FileNotFoundException

/** Read-side file evidence for a share whose provider has already validated its URI and private root. */
internal object PinnedReadOnlyShare {
    fun open(file: File): ParcelFileDescriptor = inspect(file) { fd, _ -> ParcelFileDescriptor.dup(fd) }

    fun query(file: File, projection: Array<out String>?): Cursor = inspect(file) { _, size ->
        openableDocumentCursor(projection, file.name, size)
    }

    fun verifiedName(file: File): String = inspect(file) { _, _ -> file.name }

    /** Pin before inspecting the type, so an unexpected pipe cannot block a provider thread. */
    private inline fun <T> inspect(file: File, verified: (FileDescriptor, Long) -> T): T {
        val fd = try {
            Os.open(file.absolutePath,
                OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC,
                0)
        } catch (failure: ErrnoException) {
            throw FileNotFoundException("Shared file is unavailable").apply { initCause(failure) }
        }
        try {
            val stat = Os.fstat(fd)
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L || stat.st_size < 0L)
                throw FileNotFoundException("Shared file is not a unique regular file")
            return verified(fd, stat.st_size)
        } catch (failure: ErrnoException) {
            throw FileNotFoundException("Shared file identity could not be verified").apply { initCause(failure) }
        } finally {
            Os.close(fd)
        }
    }
}
