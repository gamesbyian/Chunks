package io.github.gamesbyian.chunks

import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.storage.openAnonymousDiskFile
import java.io.File
import java.io.FileDescriptor
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.Semaphore

/** Private output boundary for a synchronous, bounded decoder. No publication or extraction authority.
 * The decoder owner MUST close all transferred writers and establish worker retirement before returning
 * its manifest; a timeout, uncertain retirement or decoder refusal must return null. The callback must
 * enforce the byte budget while writing (this boundary independently verifies the final size).
 */
internal object LocalArchiveOutputStage {
    private val active = Semaphore(1)
    /** Another extraction holds the one private output, so a refusal now says nothing about an archive. */
    val busy get() = active.availablePermits() == 0
    private const val FREE_SPACE_FLOOR = 32L * 1024 * 1024

    /** The consumer receives only verified read-only bytes, during this call. No named output is created. */
    fun <T : Any> withVerifiedOutput(
        privateCache: File, budget: Long, cancelled: () -> Boolean,
        decodeAndRetire: (ParcelFileDescriptor, Long) -> String?,
        consume: (LocalArchiveOutputManifest.Manifest, InputStream) -> T?
    ): T? {
        if (budget !in 1..LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES || cancelled() ||
            Thread.currentThread().isInterrupted || !active.tryAcquire()) return null
        var retained: FileDescriptor? = null
        try {
            if (!privateCache.isDirectory || Files.isSymbolicLink(privateCache.toPath()) ||
                StatFs(privateCache.absolutePath).availableBytes < budget + FREE_SPACE_FLOOR) return null
            val original = openAnonymousDiskFile(privateCache)
            retained = original
            val initial = Os.fstat(original)
            if (!OsConstants.S_ISREG(initial.st_mode) || initial.st_nlink != 0L || initial.st_size != 0L) return null

            // Hold the capability path open until the independent writer and reader exist.
            ParcelFileDescriptor.dup(original).use { pinned ->
                val path = "/proc/self/fd/" + pinned.fd
                val rawWriter = Os.open(path, OsConstants.O_WRONLY or OsConstants.O_CLOEXEC, 0)
                val wire = try {
                    val stat = Os.fstat(rawWriter)
                    if (stat.st_dev != initial.st_dev || stat.st_ino != initial.st_ino ||
                        Os.fcntlInt(rawWriter, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE != OsConstants.O_WRONLY ||
                        cancelled()) return null
                    ParcelFileDescriptor.dup(rawWriter).use { decodeAndRetire(it, budget) }
                } finally { Os.close(rawWriter) } ?: return null
                val manifest = LocalArchiveOutputManifest.parse(wire, budget) ?: return null
                if (cancelled() || Thread.currentThread().isInterrupted) return null
                Os.fsync(original)
                val read = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
                try {
                    val stat = Os.fstat(read)
                    if (stat.st_dev != initial.st_dev || stat.st_ino != initial.st_ino ||
                        !OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 0L ||
                        stat.st_size != manifest.size ||
                        Os.fcntlInt(read, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE != OsConstants.O_RDONLY)
                        return null
                    // Close every parent writable description before independent readback.
                    Os.close(original)
                    retained = null
                    // pinned is also a writable dup; close it now before checking bytes.
                    pinned.close()
                    val verified = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(read)).use {
                        LocalArchiveOutputManifest.verify(manifest, it, cancelled)
                    }
                    if (!verified || cancelled() || Thread.currentThread().isInterrupted ||
                        Os.fstat(read).st_size != manifest.size ||
                        Os.lseek(read, 0L, OsConstants.SEEK_SET) != 0L) return null
                    return ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(read)).use {
                        consume(manifest, it)
                    }
                } finally { Os.close(read) }
            }
        } catch (_: Exception) {
            return null
        } finally {
            retained?.let { runCatching { Os.close(it) } }
            active.release()
        }
    }
}
