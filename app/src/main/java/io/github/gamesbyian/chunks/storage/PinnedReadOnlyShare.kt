package io.github.gamesbyian.chunks.storage

import android.database.Cursor
import android.database.MatrixCursor
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException

/** Read-side file evidence for a share whose provider has already validated its URI and private root. */
internal class PinnedReadOnlyShare private constructor(
    val name: String,
    private val size: Long,
    val descriptor: ParcelFileDescriptor
) : Closeable {
    override fun close() = descriptor.close()

    fun query(projection: Array<out String>?): Cursor = use {
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        MatrixCursor(columns).apply {
            addRow(columns.map { column ->
                when (column) {
                    OpenableColumns.DISPLAY_NAME -> name
                    OpenableColumns.SIZE -> size
                    else -> null
                }
            }.toTypedArray())
        }
    }

    companion object {
        /** Pin before inspecting the type, so an unexpected pipe cannot block a provider thread. */
        fun open(file: File): PinnedReadOnlyShare {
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
                return PinnedReadOnlyShare(file.name, stat.st_size, ParcelFileDescriptor.dup(fd))
            } catch (failure: ErrnoException) {
                throw FileNotFoundException("Shared file identity could not be verified").apply { initCause(failure) }
            } finally {
                Os.close(fd)
            }
        }
    }
}
