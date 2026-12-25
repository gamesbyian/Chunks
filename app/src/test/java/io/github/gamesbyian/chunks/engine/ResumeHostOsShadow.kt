package io.github.gamesbyian.chunks.engine

import android.system.Os
import android.system.StructStat
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.IdentityHashMap
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Robolectric's ShadowLinux cannot open directories and reports nlink=0.
 * Bridge just these calls to the HOST filesystem to exercise real SQLite and
 * migration logic. This is explicitly not Android descriptor/fsync evidence;
 * the instrumented suite executes the actual Android Os calls unchanged.
 */
@Implements(Os::class)
class ResumeHostOsShadow {
    companion object {
        private val channels = IdentityHashMap<FileDescriptor, Pair<Path, FileChannel>>()

        @Implementation @JvmStatic fun open(path: String, flags: Int, mode: Int): FileDescriptor {
            val target = Path.of(path)
            if (mode == RESERVATION_MODE) return reserve(target)
            val channel = FileChannel.open(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            // A regular file also gets a real host descriptor, so ParcelFileDescriptor can duplicate it.
            val fd = if (Files.isRegularFile(target)) RandomAccessFile(path, "r").fd else FileDescriptor()
            return fd.also { channels[it] = target to channel }
        }

        /** A descriptor a document provider opened is not in [channels]; the host still knows which file it is. */
        private fun opened(fd: FileDescriptor): Pair<Path, FileChannel> = channels[fd] ?: run {
            val number = FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }.getInt(fd)
            val path = Path.of("/proc/self/fd/$number").toRealPath()
            path to FileChannel.open(path, StandardOpenOption.READ).also { provided += it }
        }
        private val provided = ArrayList<FileChannel>()

        @Implementation @JvmStatic fun fsync(fd: FileDescriptor) { channels.getValue(fd).second.force(true) }
        @Implementation @JvmStatic fun close(fd: FileDescriptor) { reserved.remove(fd); channels.remove(fd)!!.second.close() }
        @Implementation @JvmStatic fun pread(fd: FileDescriptor, bytes: ByteArray, offset: Int, count: Int,
                                            position: Long): Int =
            opened(fd).second.read(ByteBuffer.wrap(bytes, offset, count), position).let { if (it == -1) 0 else it } // POSIX pread returns zero at EOF.

        @Implementation @JvmStatic fun fstat(fd: FileDescriptor): StructStat {
            val (path, channel) = opened(fd)
            val created = reserved[fd] ?: return stat(path)
            // A replaced reservation has no name left: report the open file itself, unlinked.
            return stat(path).takeIf { it.st_ino == created.st_ino } ?: StructStat(created.st_dev, created.st_ino,
                created.st_mode, 0, created.st_uid, created.st_gid, created.st_rdev, channel.size(), 0, 0, 0, 4096, 0)
        }
        @Implementation @JvmStatic fun lstat(path: String): StructStat = stat(Path.of(path))

        /** The mode Local rename reserves a new name with (O_CREAT | O_EXCL). */
        private const val RESERVATION_MODE = 384
        private val reserved = IdentityHashMap<FileDescriptor, StructStat>()

        private fun reserve(target: Path): FileDescriptor {
            val channel = try {
                FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                throw android.system.ErrnoException("open", android.system.OsConstants.EEXIST)
            }
            return FileDescriptor().also { channels[it] = target to channel; reserved[it] = stat(target) }
        }

        @Implementation @JvmStatic fun rename(from: String, to: String) {
            Files.move(Path.of(from), Path.of(to), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }
        @Implementation @JvmStatic fun mkdir(path: String, mode: Int) {
            try { Files.createDirectory(Path.of(path)) } catch (_: java.nio.file.FileAlreadyExistsException) {
                throw android.system.ErrnoException("mkdir", android.system.OsConstants.EEXIST)
            }
        }
        @Implementation @JvmStatic fun remove(path: String) = Files.delete(Path.of(path))

        private fun stat(path: Path): StructStat {
            val attributes = Files.readAttributes(path, "unix:*", LinkOption.NOFOLLOW_LINKS)
            fun number(key: String) = attributes.getValue(key) as Number
            return StructStat(number("dev").toLong(), number("ino").toLong(), number("mode").toInt(),
                number("nlink").toLong(), number("uid").toInt(), number("gid").toInt(),
                number("rdev").toLong(), number("size").toLong(), 0, 0, 0, 4096, 0)
        }
    }
}
