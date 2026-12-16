package io.github.gamesbyian.chunks

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Semaphore

/** Exact ordered read-only archive inputs lent to one synchronous decoder. */
internal interface LocalArchiveInputStage : Closeable {
    val sha256: List<String>
    fun <T> withReadOnlyVolumes(consume: (List<LocalArchiveDiskStage.ReadOnlyVolume>) -> T): T?
    /** The physical inputs are still the files whose bytes were verified. */
    fun intact(): Boolean = true
}

/**
 * Large completed volumes, pinned in place instead of copied. Each file is opened once
 * without following links, must be a single-link regular file, and is hashed against the
 * torrent's verified pieces through that same descriptor. The decoder later receives fresh
 * read-only descriptions of the same inodes. Identity (device, inode, size, link count,
 * modification and change times) is re-checked after verification, at each handoff and
 * before any publication. This is a bounded observation: the decoder's own archive
 * checksums and the parent's independent output verification remain mandatory.
 */
internal class LocalArchivePinnedStage private constructor(
    private val volumes: List<Pinned>, override val sha256: List<String>
) : LocalArchiveInputStage {
    private class Pinned(val descriptor: ParcelFileDescriptor, val path: File,
                         val identity: LocalPinnedReadIdentity, val links: Long, val times: List<Long>)

    private val lifecycle = Any()
    private var closed = false
    private var lending = false

    override fun close() {
        synchronized(lifecycle) {
            if (closed) return
            closed = true
            if (!lending) closeStage()
        }
    }

    override fun intact(): Boolean = try {
        synchronized(lifecycle) { !closed } && volumes.all { unchanged(it) }
    } catch (_: Exception) { false }

    override fun <T> withReadOnlyVolumes(consume: (List<LocalArchiveDiskStage.ReadOnlyVolume>) -> T): T? {
        synchronized(lifecycle) {
            if (closed || lending || Thread.currentThread().isInterrupted) return null
            lending = true
        }
        val borrowed = mutableListOf<ParcelFileDescriptor>()
        try {
            val views = volumes.mapIndexed { index, volume ->
                if (Thread.currentThread().isInterrupted || !unchanged(volume)) return null
                val view = reopen(volume) ?: return null
                borrowed += view
                LocalArchiveDiskStage.ReadOnlyVolume(view, volume.identity.size, sha256[index])
            }
            return consume(views)
        } catch (_: Exception) {
            return null
        } finally {
            borrowed.forEach { runCatching { it.close() } }
            synchronized(lifecycle) {
                lending = false
                if (closed) closeStage()
            }
        }
    }

    private fun closeStage() {
        volumes.forEach { runCatching { it.descriptor.close() } }
        active.release()
    }

    companion object {
        private val active = Semaphore(1)
        private const val READ_BYTES = 1024 * 1024

        private fun unchanged(volume: Pinned): Boolean {
            val held = Os.fstat(volume.descriptor.fileDescriptor)
            val named = Os.lstat(volume.path.absolutePath)
            return volume.identity.matches(held) && volume.identity.matches(named) &&
                held.st_nlink == volume.links && named.st_nlink == volume.links &&
                times(held) == volume.times && times(named) == volume.times
        }

        // Whole-second identity alone could miss a same-second rewrite after hashing.
        private fun times(stat: android.system.StructStat) =
            listOf(stat.st_mtim.tv_sec, stat.st_mtim.tv_nsec, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec)

        private fun reopen(volume: Pinned): ParcelFileDescriptor? {
            val view = ParcelFileDescriptor.open(File("/proc/self/fd/" + volume.descriptor.fd),
                ParcelFileDescriptor.MODE_READ_ONLY)
            var accepted = false
            try {
                val fd = view.fileDescriptor
                accepted = volume.identity.matches(Os.fstat(fd)) &&
                    Os.fcntlInt(fd, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE == OsConstants.O_RDONLY
                return if (accepted) view else null
            } finally {
                if (!accepted) view.close()
            }
        }

        /**
         * [boundary] opens neighbouring files whose bytes share a v1 piece with a volume;
         * those bytes are hashed but never lent to the decoder.
         */
        fun stage(root: File, plan: LocalArchivePiecePlan,
                  boundary: (LocalTransferFile) -> MediaByteSource?,
                  cancelled: () -> Boolean): LocalArchivePinnedStage? {
            if (!root.isAbsolute || plan.selected.isEmpty() || !active.tryAcquire()) return null
            val pinned = mutableListOf<Pinned>()
            var success = false
            try {
                val canonical = root.canonicalFile
                for (file in plan.selected) {
                    if (cancelled()) return null
                    val path = File(canonical, file.path)
                    if (path.canonicalFile.path != path.path) return null
                    val raw = LocalSingleLibraryMediaStoreCopy.openPinnedRegularSource(path)
                    val descriptor = try { ParcelFileDescriptor.dup(raw) } finally { Os.close(raw) }
                    val stat = Os.fstat(descriptor.fileDescriptor)
                    val volume = Pinned(descriptor, path, LocalPinnedReadIdentity.from(stat), stat.st_nlink, times(stat))
                    pinned += volume
                    if (stat.st_nlink != 1L || stat.st_size != file.sizeBytes || !unchanged(volume)) return null
                }
                val byIndex = plan.selected.withIndex().associate { it.value.index to pinned[it.index] }
                val digests = plan.selected.associate { it.index to MessageDigest.getInstance("SHA-256") }
                val verified = LocalArchiveByteSnapshot.capturePieces(plan, { file ->
                    byIndex[file.index]?.let { source(it) } ?: boundary(file)
                }, cancelled) { file, _, chunk -> digests.getValue(file.index).update(chunk) }
                if (!verified || cancelled() || pinned.any { !unchanged(it) }) return null
                val hashes = plan.selected.map { file ->
                    digests.getValue(file.index).digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                }
                return LocalArchivePinnedStage(pinned.toList(), hashes).also { success = true }
            } catch (_: Exception) {
                return null
            } finally {
                if (!success) {
                    pinned.forEach { runCatching { it.descriptor.close() } }
                    active.release()
                }
            }
        }

        /** Reads only through the pinned descriptor; never reopens the name. */
        private fun source(volume: Pinned) = object : MediaByteSource {
            override val size = volume.identity.size
            override fun read(offset: Long, length: Int): ByteArray {
                if (offset < 0 || length < 0 || offset > size) throw IOException("Archive read outside volume")
                val count = minOf(length.toLong(), size - offset).toInt()
                val bytes = ByteArray(count)
                var done = 0
                while (done < count) {
                    val n = Os.pread(volume.descriptor.fileDescriptor, bytes, done,
                        minOf(READ_BYTES, count - done), offset + done)
                    if (n <= 0) throw IOException("Short archive read")
                    done += n
                }
                return bytes
            }
        }
    }
}
