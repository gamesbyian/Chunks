package io.github.gamesbyian.chunks

import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.storage.IndependentReadbackWitness
import io.github.gamesbyian.chunks.storage.openAnonymousDiskFile
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Semaphore

/** Owns one private, independently re-read roster of anonymous read-only files. */
internal class LocalArchiveDiskStage private constructor(
    private val volumes: List<Volume>, override val sha256: List<String>
) : LocalArchiveInputStage {
    private data class Volume(val descriptor: ParcelFileDescriptor, val size: Long)
    internal data class ReadOnlyVolume(val descriptor: ParcelFileDescriptor, val size: Long, val sha256: String)
    private data class Writer(val descriptor: ParcelFileDescriptor, val digest: MessageDigest)

    private val lifecycle = Any()
    private var closed = false
    private var lending = false
    val sizeBytes: Long get() = volumes.sumOf { it.size }

    override fun close() {
        synchronized(lifecycle) {
            if (closed) return
            closed = true
            if (!lending) closeStage()
        }
    }

    /**
     * Lend one exact ordered roster for a synchronous consumer. Each view
     * opens a new file description so seeking cannot change a retained offset.
     * The consumer must finish descriptor use before returning.
     */
    override fun <T> withReadOnlyVolumes(consume: (List<ReadOnlyVolume>) -> T): T? {
        synchronized(lifecycle) {
            if (closed || lending || Thread.currentThread().isInterrupted) return null
            lending = true
        }
        val borrowed = mutableListOf<ReadOnlyVolume>()
        try {
            for ((index, volume) in volumes.withIndex()) {
                if (Thread.currentThread().isInterrupted) return null
                val descriptor = reopenForHandoff(volume) ?: return null
                borrowed += ReadOnlyVolume(descriptor, volume.size, sha256[index])
            }
            if (Thread.currentThread().isInterrupted) return null
            return consume(borrowed.toList())
        } finally {
            closeAll(borrowed.map { it.descriptor })
            synchronized(lifecycle) {
                lending = false
                if (closed) closeStage()
            }
        }
    }

    private fun closeStage() {
        closeAll(volumes.map { it.descriptor })
        active.release()
    }

    private fun reopenForHandoff(volume: Volume): ParcelFileDescriptor? {
        return try {
            val retained = Os.fstat(volume.descriptor.fileDescriptor)
            val view = ParcelFileDescriptor.open(File("/proc/self/fd/" + volume.descriptor.fd),
                ParcelFileDescriptor.MODE_READ_ONLY)
            var accepted = false
            try {
                val fd = view.fileDescriptor
                val observed = Os.fstat(fd)
                val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
                accepted = observed.st_dev == retained.st_dev && observed.st_ino == retained.st_ino &&
                    OsConstants.S_ISREG(observed.st_mode) && observed.st_nlink == 0L &&
                    observed.st_size == volume.size && flags and OsConstants.O_ACCMODE == OsConstants.O_RDONLY
                if (accepted) view else null
            } finally {
                if (!accepted) view.close()
            }
        } catch (_: android.system.ErrnoException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    companion object {
        private val active = Semaphore(1)
        private const val FREE_SPACE_FLOOR = 32L * 1024 * 1024

        /** All sinks remain private and are closed unless the full source and staged byte proof succeeds. */
        fun stage(privateCache: File, plan: LocalArchivePiecePlan,
                  open: (LocalTransferFile) -> MediaByteSource?,
                  cancelled: () -> Boolean,
                  writeChunk: (FileDescriptor, ByteArray, Int, Int, Long) -> Int = Os::pwrite): LocalArchiveDiskStage? {
            val bytes = plan.selected.sumOf { it.sizeBytes }
            if (bytes !in 1..LocalArchivePiecePlan.CaptureBudget.DISK.selectedBytes ||
                !active.tryAcquire()) return null
            val writers = mutableMapOf<Int, Writer>()
            val readers = mutableListOf<Volume>()
            var success = false
            try {
                if (cancelled() || !privateCache.isDirectory || Files.isSymbolicLink(privateCache.toPath()) ||
                    StatFs(privateCache.absolutePath).availableBytes < bytes + FREE_SPACE_FLOOR) return null
                for (file in plan.selected) {
                    if (cancelled()) return null
                    val digest = MessageDigest.getInstance("SHA-256")
                    val raw = openAnonymousDiskFile(privateCache)
                    val descriptor = try { ParcelFileDescriptor.dup(raw) } finally { Os.close(raw) }
                    writers[file.index] = Writer(descriptor, digest)
                }
                val verified = LocalArchiveByteSnapshot.capturePieces(plan, open, cancelled) { file, offset, chunk ->
                    val writer = writers.getValue(file.index)
                    writer.digest.update(chunk)
                    var written = 0
                    while (written < chunk.size) {
                        if (cancelled()) throw IOException("Archive staging was interrupted")
                        val n = writeChunk(writer.descriptor.fileDescriptor, chunk, written,
                            chunk.size - written, offset + written)
                        if (n !in 1..(chunk.size - written)) throw IOException("Archive staging write failed")
                        written += n
                    }
                }
                if (!verified) return null

                // Open each independent view, then close every writable descriptor before readback.
                for (file in plan.selected) {
                    if (cancelled()) return null
                    val writer = writers.getValue(file.index).descriptor
                    Os.fsync(writer.fileDescriptor)
                    val stat = Os.fstat(writer.fileDescriptor)
                    if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 0L || stat.st_size != file.sizeBytes)
                        return null
                    val raw = Os.open("/proc/self/fd/" + writer.fd,
                        OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
                    try {
                        val observed = Os.fstat(raw)
                        val flags = Os.fcntlInt(raw, OsConstants.F_GETFL, 0)
                        if (observed.st_dev != stat.st_dev || observed.st_ino != stat.st_ino ||
                            observed.st_nlink != 0L || observed.st_size != file.sizeBytes ||
                            flags and OsConstants.O_ACCMODE != OsConstants.O_RDONLY) return null
                        readers += Volume(ParcelFileDescriptor.dup(raw), file.sizeBytes)
                    } finally { Os.close(raw) }
                }
                for (writer in writers.values) writer.descriptor.close()
                val hashes = readers.mapIndexed { index, volume ->
                    val expected = writers.getValue(plan.selected[index].index).digest.digest()
                        .joinToString("") { "%02x".format(it.toInt() and 255) }
                    val fd = volume.descriptor.fileDescriptor
                    val readback = IndependentReadbackWitness.read(volume.size, {
                        ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fd))
                    }, cancelled) ?: return null
                    val stat = Os.fstat(fd)
                    if (readback.sha256 != expected || stat.st_size != volume.size || stat.st_nlink != 0L ||
                        Os.lseek(fd, 0L, OsConstants.SEEK_SET) != 0L) return null
                    readback.sha256
                }
                if (cancelled()) return null
                val staged = LocalArchiveDiskStage(readers.toList(), hashes)
                success = true
                return staged
            } catch (_: Exception) {
                return null
            } finally {
                closeAll(writers.values.map { it.descriptor })
                if (!success) {
                    closeAll(readers.map { it.descriptor })
                    active.release()
                }
            }
        }

        private fun closeAll(descriptors: List<ParcelFileDescriptor>) {
            for (descriptor in descriptors) runCatching { descriptor.close() }
        }
    }
}
