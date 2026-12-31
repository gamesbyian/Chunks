package io.github.gamesbyian.chunks

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.nio.file.LinkOption
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.FileDescriptor
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Random
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Fixed diagnostic codes; UI callers still receive the exact existing messages. */
internal enum class LocalPlaceFailure(private val messageMessage: Message) {
    ROOT_UNAVAILABLE(message("local_place_write_probe.folder_could_not_be_materialized", "Folder could not be materialized")),
    RELATIVE_ROOT(message("local_place_write_probe.folder_path_is_not_absolute", "Folder path is not absolute")),
    SYMLINK_ROOT(message("local_place_write_probe.folder_is_a_symbolic_link", "Folder is a symbolic link")),
    MISSING_ROOT(message("local_place_write_probe.folder_does_not_exist", "Folder does not exist")),
    ROOT_INSPECTION(message("local_place_write_probe.folder_cannot_be_inspected", "Folder cannot be inspected")),
    DESTINATION_OCCUPIED_OR_UNKNOWN(message("local_place_write_probe.probe_destination_is_already_occupied_or_cannot",
        "Probe destination is already occupied or cannot be inspected")),
    EXCLUSIVE_WRITE(message("local_place_write_probe.folder_does_not_accept_exclusive_new_files",
        "Folder does not accept exclusive new files")),
    SOURCE_IDENTITY_AFTER_WRITE(message("local_place_write_probe.probe_source_identity_changed_after_write",
        "Probe source identity changed after write")),
    SOURCE_SIZE_READBACK(message("local_place_write_probe.written_size_did_not_read_back", "Written size did not read back")),
    SOURCE_BYTES_READBACK(message("local_place_write_probe.written_bytes_did_not_read_back_exactly",
        "Written bytes did not read back exactly")),
    SOURCE_READBACK(message("local_place_write_probe.written_file_could_not_be_read_back", "Written file could not be read back")),
    SOURCE_IDENTITY_AFTER_READBACK(message("local_place_write_probe.probe_source_identity_changed_during_readback",
        "Probe source identity changed during readback")),
    SOURCE_IDENTITY_BEFORE_PUBLICATION(message("local_place_write_probe.probe_source_identity_changed_before_publication",
        "Probe source identity changed before publication")),
    SOURCE_OR_DESTINATION_CHANGED(message("local_place_write_probe.probe_source_or_destination_changed_before_publication",
        "Probe source or destination changed before publication")),
    PUBLICATION_IDENTITY(message("local_place_write_probe.probe_source_or_destination_ownership_changed",
        "Probe source or destination ownership changed")),
    PUBLICATION_SIZE_READBACK(message("local_place_write_probe.published_probe_size_could_not_be_verified",
        "Published probe size could not be verified")),
    PUBLICATION_BYTES_READBACK(message("local_place_write_probe.published_probe_bytes_failed_readback",
        "Published probe bytes failed readback")),
    IDENTITY_BEFORE_CLEANUP(message("local_place_write_probe.probe_ownership_changed_before_cleanup",
        "Probe ownership changed before cleanup")),
    EXCLUSIVE_PUBLICATION(message("local_place_write_probe.folder_does_not_allow_exclusive_probe_publication",
        "Folder does not allow exclusive probe publication")),
    PUBLISHED_IDENTITY(message("local_place_write_probe.published_probe_ownership_cannot_be_verified",
        "Published probe ownership cannot be verified")),
    PUBLISHED_IDENTITY_BEFORE_CLEANUP(message("local_place_write_probe.published_probe_identity_changed_before_cleanup",
        "Published probe identity changed before cleanup")),
    OWNED_DELETE(message("local_place_write_probe.folder_does_not_allow_deleting_chunks_owned",
        "Folder does not allow deleting Chunks' owned probe")),
    CLEANUP_ABSENCE(message("local_place_write_probe.probe_cleanup_could_not_be_independently_verified",
        "Probe cleanup could not be independently verified"));
    val message: String get() = messageMessage.text
}

/**
 * Proves that a candidate local download Place accepts the kind of file I/O
 * the native engine performs: a sparse write beyond end-of-file, a write at
 * offset zero, fsync, independent readback, exclusive publication and delete. It never
 * inspects or touches any existing file other than its own hidden probe.
 *
 * Passing this probe is necessary but NOT sufficient to claim a Place works
 * for torrents: the native engine's own write/resume/seed behaviour must be
 * proven separately (see LocalPublicDownloadsPlaceInstrumentedTest).
 */
internal object LocalPlaceWriteProbe {
    private const val SPARSE_OFFSET = 1L shl 20
    private const val BLOCK = 4096

    /** A false/unknown absence probe must never count as successful cleanup. */
    internal fun bothNamesDefinitelyAbsent(
        probe: java.nio.file.Path,
        renamed: java.nio.file.Path,
        notExists: (java.nio.file.Path) -> Boolean =
            { Files.notExists(it, LinkOption.NOFOLLOW_LINKS) }
    ): Boolean = notExists(probe) && notExists(renamed)

    /**
     * Lazily and idempotently creates exactly one folder level inside an
     * existing [parent]. A symlink, a non-directory or anything resolving
     * outside [parent] is refused, so a planted link cannot redirect payloads.
     */
    fun ensureChild(parent: File, name: String): File? {
        if (name.isEmpty() || name == "." || name == ".." ||
            name.any { it == '/' || it == '\\' || it.code < 32 }) return null
        return try {
            if (!parent.isDirectory || Files.isSymbolicLink(parent.toPath())) return null
            val child = File(parent, name)
            val path = child.toPath()
            if (Files.isSymbolicLink(path)) return null
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !child.mkdir() &&
                !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return null
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return null
            if (child.canonicalFile.parentFile != parent.canonicalFile) return null
            child
        } catch (_: Exception) {
            null
        }
    }

    /** Returns null when [folder] passed every check, otherwise a short reason. */
    fun verify(
        folder: File,
        random: Random = SecureRandom(),
        openExclusive: (Path, () -> Unit) -> ExclusiveProbeFile = ::openAndroidExclusive,
        // Test-only interleaving after exclusive open, before descriptor fstat.
        afterCreate: () -> Unit = {},
        // Inject a competing foreign destination AFTER the final pathname
        // check. Exclusive publication must still refuse without modifying it.
        beforePublish: () -> Unit = {},
        // Keep this original last parameter for callers that use a trailing
        // lambda to inject races at the pre-publication rename boundary.
        beforeRename: () -> Unit = {}
    ): String? = verifyFailure(folder, random, openExclusive, afterCreate, beforePublish, beforeRename)?.message


    /** Same write/ownership proof, with a fixed refusal identity for diagnostics. */
    fun verifyFailure(
        folder: File,
        random: Random = SecureRandom(),
        openExclusive: (Path, () -> Unit) -> ExclusiveProbeFile = ::openAndroidExclusive,
        // Test-only interleaving after exclusive open, before descriptor fstat.
        afterCreate: () -> Unit = {},
        // Inject a competing foreign destination AFTER the final pathname
        // check. Exclusive publication must still refuse without modifying it.
        beforePublish: () -> Unit = {},
        // Keep this original last parameter for callers that use a trailing
        // lambda to inject races at the pre-publication rename boundary.
        beforeRename: () -> Unit = {}
    ): LocalPlaceFailure? {
        if (!folder.isAbsolute) return LocalPlaceFailure.RELATIVE_ROOT
        try {
            if (Files.isSymbolicLink(folder.toPath())) return LocalPlaceFailure.SYMLINK_ROOT
            if (!folder.isDirectory) return LocalPlaceFailure.MISSING_ROOT
        } catch (_: Exception) {
            return LocalPlaceFailure.ROOT_INSPECTION
        }
        val token = ByteArray(8).also(random::nextBytes).toHexString()
        val probe = File(folder, ".chunks-write-probe-$token.tmp")
        val renamed = File(folder, ".chunks-write-probe-$token.ok")
        val head = ByteArray(BLOCK).also(random::nextBytes)
        val tail = ByteArray(BLOCK).also(random::nextBytes)
        val probePath = probe.toPath()
        val renamedPath = renamed.toPath()
        var ownsProbe = false
        var ownsRenamed = false
        var created: ExclusiveProbeFile? = null
        var published: ExclusiveProbeFile? = null
        // Identity comes from the exclusively opened descriptor, never a later
        // pathname lookup. Retain that descriptor through cleanup so its inode
        // cannot be recycled while we compare dev/inode against lstat.
        fun isStillOwned(path: Path): Boolean = try {
            created?.owns(path) == true
        } catch (_: Exception) { false }
        fun isStillPublished(path: Path): Boolean = try {
            published?.owns(path) == true
        } catch (_: Exception) { false }
        try {
            // A collision with either generated name must NEVER permit the probe
            // to write, rename over, or remove someone else's existing bytes.
            if (!Files.notExists(renamedPath, LinkOption.NOFOLLOW_LINKS))
                return LocalPlaceFailure.DESTINATION_OCCUPIED_OR_UNKNOWN
            try {
                val opened = openExclusive(probePath, afterCreate)
                created = opened
                ownsProbe = true
                opened.writeAt(SPARSE_OFFSET, tail)
                opened.writeAt(0, head)
                opened.sync()
            } catch (_: Exception) {
                return LocalPlaceFailure.EXCLUSIVE_WRITE
            }
            if (!isStillOwned(probePath))
                return LocalPlaceFailure.SOURCE_IDENTITY_AFTER_WRITE
            try {
                // A new read descriptor verifies the persisted bytes, but
                // never opens the path for writing or follows a planted link.
                FileChannel.open(probePath, StandardOpenOption.READ,
                    LinkOption.NOFOLLOW_LINKS).use { channel ->
                    if (channel.size() != SPARSE_OFFSET + BLOCK)
                        return LocalPlaceFailure.SOURCE_SIZE_READBACK
                    fun readAt(offset: Long): ByteArray {
                        val buffer = ByteBuffer.allocate(BLOCK)
                        channel.position(offset)
                        while (buffer.hasRemaining()) {
                            if (channel.read(buffer) <= 0)
                                throw java.io.IOException(tr("local_place_write_probe.probe_read_was_incomplete",
                                    "Probe read was incomplete"))
                        }
                        return buffer.array()
                    }
                    if (!readAt(0).contentEquals(head) ||
                        !readAt(SPARSE_OFFSET).contentEquals(tail))
                        return LocalPlaceFailure.SOURCE_BYTES_READBACK
                }
            } catch (_: Exception) {
                return LocalPlaceFailure.SOURCE_READBACK
            }
            if (!isStillOwned(probePath))
                return LocalPlaceFailure.SOURCE_IDENTITY_AFTER_READBACK
            // Do not rename over a path checked only at a point in time.
            // Standard Files.move without REPLACE_EXISTING is not uniformly
            // non-replacing on POSIX providers under a concurrent race.
            // A second exclusively created no-follow descriptor instead has
            // genuine fail-on-existing-name semantics, including on providers
            // where hard links are unsupported (e.g. emulated shared storage).
            if (!Files.notExists(renamedPath, LinkOption.NOFOLLOW_LINKS))
                return LocalPlaceFailure.DESTINATION_OCCUPIED_OR_UNKNOWN
            try {
                if (!isStillOwned(probePath))
                    return LocalPlaceFailure.SOURCE_IDENTITY_BEFORE_PUBLICATION
                beforeRename()
                if (!isStillOwned(probePath) ||
                    !Files.notExists(renamedPath, LinkOption.NOFOLLOW_LINKS))
                    return LocalPlaceFailure.SOURCE_OR_DESTINATION_CHANGED
                beforePublish()
                // If another app creates this name after the last survey,
                // CREATE_NEW/O_EXCL refuses atomically instead of truncating
                // or replacing its bytes. The new inode has distinct ownership
                // from the still-pinned source probe descriptor.
                val destination = openExclusive(renamedPath) {}
                published = destination
                ownsRenamed = true
                destination.writeAt(SPARSE_OFFSET, tail)
                destination.writeAt(0, head)
                destination.sync()
                if (!isStillPublished(renamedPath) || !isStillOwned(probePath))
                    return LocalPlaceFailure.PUBLICATION_IDENTITY
                // Verify a separately opened read descriptor, not merely the
                // in-memory bytes or an acknowledgement from writeAt().
                FileChannel.open(renamedPath, StandardOpenOption.READ,
                    LinkOption.NOFOLLOW_LINKS).use { channel ->
                    if (channel.size() != SPARSE_OFFSET + BLOCK)
                        return LocalPlaceFailure.PUBLICATION_SIZE_READBACK
                    fun readAt(offset: Long): ByteArray {
                        val buffer = ByteBuffer.allocate(BLOCK)
                        channel.position(offset)
                        while (buffer.hasRemaining()) {
                            if (channel.read(buffer) <= 0)
                                throw java.io.IOException(tr("local_place_write_probe.published_readback_incomplete",
                                    "Published readback incomplete"))
                        }
                        return buffer.array()
                    }
                    if (!readAt(0).contentEquals(head) ||
                        !readAt(SPARSE_OFFSET).contentEquals(tail))
                        return LocalPlaceFailure.PUBLICATION_BYTES_READBACK
                }
                if (!isStillPublished(renamedPath) || !isStillOwned(probePath))
                    return LocalPlaceFailure.IDENTITY_BEFORE_CLEANUP
                Files.delete(probePath)
                ownsProbe = false
            } catch (_: Exception) {
                return LocalPlaceFailure.EXCLUSIVE_PUBLICATION
            }
            if (!isStillPublished(renamedPath))
                return LocalPlaceFailure.PUBLISHED_IDENTITY
            try {
                if (!isStillPublished(renamedPath))
                    return LocalPlaceFailure.PUBLISHED_IDENTITY_BEFORE_CLEANUP
                Files.delete(renamedPath)
                ownsRenamed = false
            } catch (_: Exception) {
                return LocalPlaceFailure.OWNED_DELETE
            }
        } finally {
            // A failed CREATE_NEW does not grant ownership; importantly,
            // never delete an existing name that the probe failed to create.
            if (ownsProbe && isStillOwned(probePath))
                try { Files.deleteIfExists(probePath) } catch (_: Exception) {}
            if (ownsRenamed && isStillPublished(renamedPath))
                try { Files.deleteIfExists(renamedPath) } catch (_: Exception) {}
            try { published?.close() } catch (_: Exception) {}
            try { created?.close() } catch (_: Exception) {}
        }
        return if (bothNamesDefinitelyAbsent(probePath, renamedPath)) null
            else LocalPlaceFailure.CLEANUP_ABSENCE
    }

    /** JVM fixtures supply a synthetic implementation; Android uses fd identity. */
    internal interface ExclusiveProbeFile : Closeable {
        fun writeAt(position: Long, bytes: ByteArray)
        fun sync()
        fun owns(path: Path): Boolean
    }

    private fun openAndroidExclusive(path: Path, afterCreate: () -> Unit): ExclusiveProbeFile {
        val descriptor = Os.open(path.toString(), OsConstants.O_CREAT or
            OsConstants.O_EXCL or OsConstants.O_NOFOLLOW or OsConstants.O_RDWR,
            OsConstants.S_IRUSR or OsConstants.S_IWUSR)
        try {
            afterCreate()
            val stat = Os.fstat(descriptor)
            if (!OsConstants.S_ISREG(stat.st_mode))
                throw java.io.IOException(tr("local_place_write_probe.created_probe_descriptor_is_not_a_regular",
                    "Created probe descriptor is not a regular file"))
            return AndroidExclusiveProbeFile(descriptor, stat.st_dev, stat.st_ino)
        } catch (failure: Throwable) {
            try { Os.close(descriptor) } catch (_: Exception) {}
            throw failure
        }
    }

    private class AndroidExclusiveProbeFile(
        private val descriptor: FileDescriptor,
        private val device: Long,
        private val inode: Long
    ) : ExclusiveProbeFile {
        override fun writeAt(position: Long, bytes: ByteArray) {
            var written = 0
            while (written < bytes.size) {
                val count = Os.pwrite(descriptor, bytes, written,
                    bytes.size - written, position + written)
                if (count <= 0) throw java.io.IOException(tr("local_place_write_probe.probe_write_did_not_progress",
                    "Probe write did not progress"))
                written += count
            }
        }
        override fun sync() = Os.fsync(descriptor)
        override fun owns(path: Path): Boolean {
            val stat = Os.lstat(path.toString())
            return OsConstants.S_ISREG(stat.st_mode) &&
                stat.st_dev == device && stat.st_ino == inode
        }
        override fun close() = Os.close(descriptor)
    }
}
