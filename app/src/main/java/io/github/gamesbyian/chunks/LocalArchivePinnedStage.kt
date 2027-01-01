package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.PinnedRegularFile
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Semaphore
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.storage.OpenFileAccess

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
) : LocalArchiveInputStage() {
    private class Pinned(val descriptor: ParcelFileDescriptor, val path: File,
                         val identity: LocalPinnedReadIdentity, val links: Long, val times: List<Long>)

    override fun intact(): Boolean = try {
        isOpen() && volumes.all { unchanged(it) }
    } catch (_: Exception) { false }

    override fun <T> withReadOnlyVolumes(consume: (List<ArchiveReadOnlyVolume>) -> T): T? = try {
        super.withReadOnlyVolumes(consume)
    } catch (_: Exception) { null }

    override fun openVolume(index: Int): ArchiveReadOnlyVolume? {
        val volume = volumes[index]
        if (!unchanged(volume)) return null
        val descriptor = reopen(volume) ?: return null
        return ArchiveReadOnlyVolume(descriptor, volume.identity.size, sha256[index])
    }

    override fun release() {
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
                    OpenFileAccess.of(fd) == OsConstants.O_RDONLY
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
                    val raw = PinnedRegularFile.open(path)
                    val descriptor = try { ParcelFileDescriptor.dup(raw) } finally { Os.close(raw) }
                    val stat = try {
                        Os.fstat(descriptor.fileDescriptor)
                    } catch (failure: Exception) {
                        runCatching { descriptor.close() }
                        throw failure
                    }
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
                    digests.getValue(file.index).digest().toHexString()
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
                if (offset < 0 || length < 0 || offset > size) throw IOException(tr("local_archive_pinned_stage.archive_read_outside_volume",
                    "Archive read outside volume"))
                val count = minOf(length.toLong(), size - offset).toInt()
                val bytes = ByteArray(count)
                var done = 0
                while (done < count) {
                    val n = Os.pread(volume.descriptor.fileDescriptor, bytes, done,
                        minOf(READ_BYTES, count - done), offset + done)
                    if (n <= 0) throw IOException(tr("common.short_archive_read", "Short archive read"))
                    done += n
                }
                return bytes
            }
        }
    }
}
