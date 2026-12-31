package io.github.gamesbyian.chunks.storage

import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/** Android reports physical allocation in 512-byte blocks. An unrepresentable count is unknown. */
internal fun StructStat.reportedAllocatedBytes(): Long? =
    st_blocks.takeIf { it in 0..Long.MAX_VALUE / 512 }?.times(512L)

/** Android admission for an existing regular file. Callers own the descriptor and feature-specific identity checks. */
internal object PinnedRegularFile {
    class NotRegular : IOException(tr("storage.pinned_regular_file.read_source_is_not_a_regular_file", "Read source is not a regular file"))

    fun open(file: File): FileDescriptor = open(file, closeAfterRead = false) { fd, _ -> fd }

    inline fun <T> inspect(file: File, read: (FileDescriptor, StructStat) -> T): T =
        open(file, closeAfterRead = true, read)

    /** Fill one range through the caller's descriptor without changing its stream offset. */
    fun readExactly(fd: FileDescriptor, position: Long, target: ByteArray, offset: Int, length: Int) {
        require(offset in 0..target.size && length in 0..target.size - offset)
        require(position in 0..Long.MAX_VALUE - length)
        var done = 0
        while (done < length) {
            val remaining = length - done
            val count = Os.pread(fd, target, offset + done, remaining, position + done)
            if (count !in 1..remaining) throw IOException(tr("storage.pinned_regular_file.source_ended_or_stopped_making_progress",
                "Source ended or stopped making progress"))
            done += count
        }
    }

    /** Read exactly one file through a borrowed descriptor without moving its offset. */
    inline fun forEachExactChunk(
        fd: FileDescriptor, length: Long, buffer: ByteArray, cancelled: () -> Boolean,
        consume: (position: Long, count: Int) -> Unit
    ) {
        require(length >= 0 && buffer.isNotEmpty())
        var position = 0L
        while (position < length) {
            if (cancelled()) throw IOException(tr("common.read_cancelled", "Read cancelled"))
            val want = minOf(buffer.size.toLong(), length - position).toInt()
            val count = Os.pread(fd, buffer, 0, want, position)
            if (count !in 1..want) throw IOException(tr("storage.pinned_regular_file.source_ended_or_stopped_making_progress",
                "Source ended or stopped making progress"))
            consume(position, count)
            position += count
        }
        if (cancelled()) throw IOException(tr("common.read_cancelled", "Read cancelled"))
        if (Os.pread(fd, buffer, 0, 1, length) != 0) throw IOException(tr("storage.pinned_regular_file.source_exceeds_the_expected_length",
            "Source exceeds the expected length"))
        if (cancelled()) throw IOException(tr("common.read_cancelled", "Read cancelled"))
    }

    fun digest(fd: FileDescriptor, length: Long, cancelled: () -> Boolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(length.coerceIn(1, 32L * 1024).toInt())
        forEachExactChunk(fd, length, buffer, cancelled) { _, count -> digest.update(buffer, 0, count) }
        return digest.digest().toHexString()
    }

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
