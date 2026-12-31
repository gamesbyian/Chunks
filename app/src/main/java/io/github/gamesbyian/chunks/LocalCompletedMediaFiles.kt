package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.PinnedRegularFile
import android.system.Os
import android.system.OsConstants
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.MediaFileHint
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.io.File
import java.io.IOException
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Bounded read-only evidence from the exact completed file row in a Local
 * inventory. No remote reads, filesystem mutations or native piece recheck.
 * Never return a pathname-only reader: every range checks the same physical
 * observation on a nonblocking, no-follow, regular-file descriptor.
 */
internal class LocalCompletedMediaFiles(private val savePath: String, private val files: List<LocalTransferFile>,
    private val io: LocalMediaReadPort = AndroidLocalMediaReadPort) {
    private val byPath by lazy { eligible(files) }

    /** Hints for recognition and cover discovery: every listed file, completed or not. */
    val hints: List<MediaFileHint> by lazy { files.map { MediaFileHint(it.path, it.sizeBytes) } }

    private fun row(hint: MediaFileHint): LocalTransferFile? =
        byPath[hint.path]?.takeIf { hint.sizeBytes == null || hint.sizeBytes == it.sizeBytes }

    private fun root(): File? = LocalFileDiskCheck.canonicalRoot(File(savePath))?.toFile()

    private fun present(root: File, file: LocalTransferFile): Boolean =
        LocalFileDiskCheck.classify(file, LocalFileDiskCheck.observe(root.toPath(), file.path)) ==
            LocalFileDiskCheck.Status.PRESENT

    /** Bounded whole-file read for a small cover. Never File.readBytes(),
     * which can allocate beyond the reviewed limit if the file grows. */
    fun read(hint: MediaFileHint, limit: Int = MAX_COVER_BYTES): ByteArray? {
        val row = row(hint) ?: return null
        if (limit !in 1..MAX_COVER_BYTES || row.sizeBytes > limit) return null
        return try {
            val source = openPhysical(row) ?: return null
            source.read(0, row.sizeBytes.toInt()).takeIf { it.size.toLong() == row.sizeBytes }
        } catch (_: Exception) { null }
    }

    fun open(hint: MediaFileHint): MediaByteSource? {
        val file = row(hint) ?: return null
        return openPhysical(file)
    }

    private val pieceBoundaryFiles by lazy {
        val indices = HashSet<Int>()
        val paths = HashSet<String>()
        val repeatedPaths = HashSet<String>()
        val rows = HashMap<Int, LocalTransferFile>()
        for (file in files) {
            if (!paths.add(file.path)) repeatedPaths += file.path
            if (!indices.add(file.index)) rows.remove(file.index)
            else if (file.wanted && file.sizeBytes > 0) rows[file.index] = file
        }
        if (repeatedPaths.isNotEmpty()) rows.values.removeAll { it.path in repeatedPaths }
        rows
    }

    /** Only for independently metainfo-hashed piece reads. A wanted
     * boundary file can be incomplete; physical identity is not verification. */
    internal fun openPieceBoundary(file: LocalTransferFile): MediaByteSource? =
        pieceBoundaryFiles[file.index]?.takeIf { it == file }?.let(::openPhysical)

    private fun openPhysical(file: LocalTransferFile): MediaByteSource? {
        val root = root() ?: return null
        if (!present(root, file)) return null
        val path = File(root, file.path)
        return try {
            val identity = io.named(path)
            if (identity.size != file.sizeBytes) return null
            val source = ReviewedSource(root, file, path, identity)
            source.prove()
            source
        } catch (_: Exception) { null }
    }

    private inner class ReviewedSource(
        private val reviewedRoot: File,
        private val file: LocalTransferFile,
        private val path: File,
        private val identity: LocalPinnedReadIdentity
    ) : MediaByteSource {
        override val size = identity.size
        private var refused = false

        private fun current(): Boolean =
            root() == reviewedRoot && present(reviewedRoot, file) &&
                io.named(path) == identity

        private fun <T> pinned(block: (LocalMediaReadPort.Pinned) -> T): T {
            if (refused) throw IOException(tr("local_completed_media_files.media_observation_expired", "Media observation expired"))
            try {
                if (!current()) throw IOException(tr("local_completed_media_files.media_source_changed", "Media source changed"))
                return io.withPinned(path) { fd ->
                    if (fd.identity() != identity || !current())
                        throw IOException(tr("local_completed_media_files.media_source_changed_before_reading",
                            "Media source changed before reading"))
                    val result = block(fd)
                    if (fd.identity() != identity || !current())
                        throw IOException(tr("local_completed_media_files.media_source_changed_during_reading",
                            "Media source changed during reading"))
                    result
                }
            } catch (_: Exception) {
                // Even if the original path later reappears, a partially
                // consumed observation must never silently rebind.
                refused = true
                throw IOException(tr("local_completed_media_files.media_source_identity_or_read_could_not",
                    "Media source identity or read could not be confirmed"))
            }
        }

        @Synchronized
        fun prove() = pinned { Unit }

        private fun readableBytes(offset: Long, length: Int): Int {
            if (offset < 0 || length !in 0..MAX_RANGE_BYTES)
                throw IOException(tr("local_completed_media_files.invalid_or_excessive_media_range", "Invalid or excessive media range"))
            return if (offset >= size) 0 else minOf(length.toLong(), size - offset).toInt()
        }

        private fun fill(fd: LocalMediaReadPort.Pinned, offset: Long, bytes: ByteArray, start: Int, count: Int) {
            var filled = 0
            while (filled < count) {
                val n = fd.read(bytes, start + filled, count - filled, offset + filled)
                if (n <= 0 || n > count - filled) throw IOException(tr("local_completed_media_files.incomplete_media_read",
                    "Incomplete media read"))
                filled += n
            }
        }

        @Synchronized
        override fun read(offset: Long, length: Int): ByteArray {
            val count = readableBytes(offset, length)
            return pinned { fd -> ByteArray(count).also { fill(fd, offset, it, 0, count) } }
        }

        @Synchronized
        override fun readInto(offset: Long, target: ByteArray, start: Int, length: Int): Int {
            require(start >= 0 && length >= 0 && length <= target.size - start)
            val count = readableBytes(offset, length)
            return pinned { fd ->
                fill(fd, offset, target, start, count)
                count
            }
        }
    }

    /** Exact completed rows of formats the bounded header reader can inspect. */
    val inspectableFiles: List<MediaFileHint> by lazy {
        byPath.values.mapNotNull { file ->
            if (file.wanted && file.path.substringAfterLast('.', "").lowercase(Locale.ROOT) in INSPECTABLE)
                MediaFileHint(file.path, file.sizeBytes)
            else null
        }
    }

    companion object {
        const val MAX_COVER_BYTES = 6 * 1024 * 1024
        private const val MAX_RANGE_BYTES = 8 * 1024 * 1024
        val INSPECTABLE = setOf("mkv", "mka", "webm", "mp4", "m4v", "m4a", "m4b", "mov", "flac", "wav", "wave", "ogg", "opus", "oga", "mp3", "aif", "aiff")

        internal fun eligible(files: List<LocalTransferFile>): Map<String, LocalTransferFile> {
            val indices = HashSet<Int>()
            val rows = LinkedHashMap<String, LocalTransferFile>()
            for (file in files) {
                if (!indices.add(file.index) || rows.putIfAbsent(file.path, file) != null) return emptyMap()
            }
            rows.values.removeAll { it.sizeBytes <= 0 || it.doneBytes != it.sizeBytes }
            return rows
        }
    }
}

/** Explicit OS boundary for UI tests. Production has exactly one adapter;
 * no device detection, exception fallback or pathname-based production read. */
internal interface LocalMediaReadPort {
    interface Pinned {
        fun identity(): LocalPinnedReadIdentity
        fun read(bytes: ByteArray, start: Int, count: Int, offset: Long): Int
    }
    fun named(path: File): LocalPinnedReadIdentity
    fun <T> withPinned(path: File, block: (Pinned) -> T): T
}

internal object AndroidLocalMediaReadPort : LocalMediaReadPort {
    private fun identity(stat: android.system.StructStat): LocalPinnedReadIdentity {
        if (!OsConstants.S_ISREG(stat.st_mode)) throw IOException(tr("local_completed_media_files.media_source_is_not_regular",
            "Media source is not regular"))
        return LocalPinnedReadIdentity.from(stat)
    }

    override fun named(path: File) = identity(Os.lstat(path.absolutePath))

    override fun <T> withPinned(path: File, block: (LocalMediaReadPort.Pinned) -> T): T {
        val fd = PinnedRegularFile.open(path)
        try {
            return block(object : LocalMediaReadPort.Pinned {
                override fun identity() = this@AndroidLocalMediaReadPort.identity(Os.fstat(fd))
                override fun read(bytes: ByteArray, start: Int, count: Int, offset: Long) =
                    Os.pread(fd, bytes, start, count, offset)
            })
        } finally { Os.close(fd) }
    }
}

internal val LocalMediaReadIO = staticCompositionLocalOf<LocalMediaReadPort> { AndroidLocalMediaReadPort }

@Composable
internal fun rememberLocalCompletedMediaFiles(savePath: String, files: List<LocalTransferFile>): LocalCompletedMediaFiles {
    val io = LocalMediaReadIO.current
    return remember(savePath, files, io) { LocalCompletedMediaFiles(savePath, files, io) }
}
