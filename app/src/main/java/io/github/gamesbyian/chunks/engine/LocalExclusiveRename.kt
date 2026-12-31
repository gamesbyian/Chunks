package io.github.gamesbyian.chunks.engine

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Non-replacing rename of one regular, single-link payload file within its own folder
 * (TRANSFER-FILE-RECOVERY, Local engine-backed file rename).
 *
 * Android gives apps no `renameat2(RENAME_NOREPLACE)` and refuses them hard links, so the new
 * name is first reserved by exclusive creation (`O_CREAT | O_EXCL | O_NOFOLLOW`): an existing
 * name, empty or not, including a case variant on a case-insensitive filesystem, is refused
 * with nothing changed. The kernel's `rename()` then moves the file onto that reservation only
 * after the name is confirmed to still hold exactly the empty reservation this operation
 * created. The file keeps its inode; the old name disappears in the same step. On shipping
 * Android the reservation's descriptor stays open, and afterwards it must show the replaced
 * reservation empty and unlinked, or the outcome is uncertain.
 *
 * The one residual window is between that confirmation and `rename()`: a process that removes
 * Chunks' own reservation and puts a file at the name in that instant would have that file
 * replaced. No file that existed before the reservation can be replaced.
 */
internal object LocalExclusiveRename {
    sealed interface Result {
        data object Renamed : Result
        /** Nothing changed: the source keeps its name and the new name was not created. */
        data class Refused(val reason: String, val unavailable: Boolean = false) : Result
        /** The outcome could not be proven; both names are left for reconciliation. */
        data class Uncertain(val reason: String) : Result
    }

    /** Identity of one regular file: device, inode, length and modification time. */
    data class Identity(val backing: LocalBackingIdentity, val modified: Long)

    data class Observed(val identity: Identity, val links: Int)

    /** Device and inode of a real (not symbolic-link) directory. */
    data class Folder(val device: Long, val inode: Long)

    val UNAVAILABLE: String get() =
        tr("engine.local_exclusive_rename.this_storage_cannot_rename_a_file_without",
            "This storage cannot rename a file without risk of replacing another one; nothing was renamed")
    val EXISTS: String get() = tr("common.a_file_with_the_new_name_already", "A file with the new name already exists; nothing was renamed")

    val FOLDER_EXISTS: String get() = tr("engine.local_exclusive_rename.a_file_or_folder_with_the_new",
        "A file or folder with the new name already exists; nothing was renamed")

    /** Type, backing, timestamp and link count must describe the same filesystem observation. */
    fun observe(path: Path): Observed? = try {
        if (Build.VERSION.SDK_INT != 0) {
            val stat = Os.lstat(path.toString())
            if (!OsConstants.S_ISREG(stat.st_mode)) null else {
                val backing = LocalBackingIdentity(stat.st_dev, stat.st_ino, stat.st_size)
                val modified = stat.st_mtim.tv_sec * 1_000 + stat.st_mtim.tv_nsec / 1_000_000
                Observed(Identity(backing, modified), stat.st_nlink.toInt())
            }
        } else {
            val attributes = Files.readAttributes(
                path, "unix:dev,ino,size,mode,nlink,lastModifiedTime", LinkOption.NOFOLLOW_LINKS
            )
            if ((attributes["mode"] as Number).toInt() and 0xF000 != 0x8000) null else {
                val backing = LocalBackingIdentity(
                    (attributes["dev"] as Number).toLong(), (attributes["ino"] as Number).toLong(),
                    (attributes["size"] as Number).toLong()
                )
                val modified = (attributes["lastModifiedTime"] as FileTime).toMillis()
                Observed(Identity(backing, modified), (attributes["nlink"] as Number).toInt())
            }
        }
    } catch (_: Exception) { null }

    fun folder(path: Path): Folder? {
        if (Build.VERSION.SDK_INT != 0) try {
            val stat = Os.lstat(path.toString())
            return if (OsConstants.S_ISDIR(stat.st_mode)) Folder(stat.st_dev, stat.st_ino) else null
        } catch (_: Throwable) { /* fall through to the JDK view of lstat */ }
        return try {
            val attributes = Files.readAttributes(path, "unix:dev,ino,mode", LinkOption.NOFOLLOW_LINKS)
            if ((attributes["mode"] as Number).toInt() and 0xF000 != 0x4000) null
            else Folder((attributes["dev"] as Number).toLong(), (attributes["ino"] as Number).toLong())
        } catch (_: Throwable) { null }
    }

    /**
     * The folder [relative] under [root], only when every component below [root] is a real
     * directory (no symbolic link anywhere on the way) and, when given, the result still has
     * identity [expected]. Null otherwise; callers then change nothing.
     */
    fun exactFolder(root: Path, relative: String, expected: Folder? = null): Path? {
        if (!root.isAbsolute || folder(root) == null) return null
        var current = root
        for (part in relative.split('/').filter { it.isNotEmpty() }) {
            if (part == "." || part == "..") return null
            current = current.resolve(part)
            if (folder(current) == null) return null
        }
        return current.takeIf { expected == null || folder(it) == expected }
    }

    /** True only on a positive "no such file" answer; an unreadable name is not absent. */
    fun absent(path: Path): Boolean {
        // Shipping Android asks the kernel directly, as [folder] and LocalBackingIdentity do:
        // only lstat's ENOENT is absence; every other answer keeps the name as present.
        if (Build.VERSION.SDK_INT != 0) {
            try {
                Os.lstat(path.toString())
                return false
            } catch (failure: ErrnoException) {
                return failure.errno == OsConstants.ENOENT
            } catch (_: Throwable) { /* fall through to the JDK view of lstat */ }
        }
        return try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            false
        } catch (_: NoSuchFileException) { true } catch (_: Exception) { false }
    }

    /**
     * Rename [from] to [to] in [parent], whose identity must still be [parentIdentity].
     * [expected] is the reviewed single-link source. [beforeMove] runs once the new name is
     * reserved, before it is confirmed (a test seam).
     */
    fun rename(
        parent: Path, parentIdentity: Folder, from: String, to: String, expected: Identity,
        beforeMove: () -> Unit = {}, expectedChange: java.time.Instant? = null
    ): Result {
        require(parent.isAbsolute && from != to && listOf(from, to).all(::plainName))
        if (folder(parent) != parentIdentity)
            return Result.Refused(tr("common.the_files_folder_changed_since_review_nothing",
                "The file's folder changed since review; nothing was renamed"))
        val source = parent.resolve(from)
        val target = parent.resolve(to)
        if (observe(source) != Observed(expected, 1))
            return Result.Refused(tr("common.the_file_changed_since_review_nothing_was",
                "The file changed since review; nothing was renamed"))
        val reservation = try { reserve(target) } catch (_: FileAlreadyExistsException) {
            return Result.Refused(EXISTS)
        } catch (_: Exception) {
            // A failed exclusive create makes nothing; prove that before saying so.
            return if (absent(target)) Result.Refused(UNAVAILABLE, unavailable = true)
                else Result.Uncertain(tr("engine.local_exclusive_rename.the_new_name_could_not_be_confirmed",
                    "The new name could not be confirmed"))
        }
        try {
            beforeMove()
            if (!reservation.intact(target))
                return Result.Refused(tr("engine.local_exclusive_rename.the_new_name_changed_while_it_was",
                    "The new name changed while it was reserved; nothing was renamed"))
            if (folder(parent) != parentIdentity || observe(source) != Observed(expected, 1) ||
                expectedChange != null && LocalRenameSource.changeTime(source) != expectedChange) {
                return if (reservation.release(target)) Result.Refused(tr("common.the_file_changed_since_review_nothing_was",
                    "The file changed since review; nothing was renamed"))
                    else Result.Uncertain(tr("engine.local_exclusive_rename.the_new_name_could_not_be_confirmed",
                        "The new name could not be confirmed"))
            }
            try { move(source, target) } catch (_: Exception) {
                // A failed rename() moves nothing; prove that before saying so.
                return if (observe(source) == Observed(expected, 1) && reservation.release(target))
                    Result.Refused(UNAVAILABLE, unavailable = true)
                    else Result.Uncertain(tr("engine.local_exclusive_rename.the_renamed_file_could_not_be_confirmed",
                        "The renamed file could not be confirmed"))
            }
            return if (observe(target) == Observed(expected, 1) && absent(source) && reservation.replacedUntouched())
                Result.Renamed else Result.Uncertain(tr("engine.local_exclusive_rename.the_renamed_file_could_not_be_confirmed",
                    "The renamed file could not be confirmed"))
        } finally { reservation.close() }
    }

    /**
     * Leave the file with [identity] alone at [desired] in [parent], with [other] the second
     * name of the same operation. True when [desired] already holds it. Otherwise a single
     * link to it at [other] is renamed to [desired] by [rename], which never replaces anything
     * at [desired]. Any other file, at either name, is never moved or removed.
     */
    fun settle(parent: Path, desired: String, other: String, identity: Identity): Boolean {
        require(parent.isAbsolute && desired != other && listOf(desired, other).all(::plainName))
        if (observe(parent.resolve(desired)) == Observed(identity, 1)) return true
        val found = observe(parent.resolve(other))
        if (found?.identity != identity || found.links != 1) return false
        val folder = folder(parent) ?: return false
        return rename(parent, folder, other, desired, identity) == Result.Renamed
    }

    /**
     * Rename the real folder [from], still [expected], to [to] in [parent]. The new name is first
     * reserved by creating an empty folder there, which fails on any existing name; the kernel's
     * `rename()` then replaces only an empty folder, so nothing inside a folder can be replaced.
     */
    fun renameFolder(parent: Path, parentIdentity: Folder, from: String, to: String, expected: Folder): Result {
        require(parent.isAbsolute && from != to && listOf(from, to).all(::plainName))
        val source = parent.resolve(from)
        val target = parent.resolve(to)
        if (folder(parent) != parentIdentity || folder(source) != expected)
            return Result.Refused(tr("common.the_folder_changed_since_review_nothing_was",
                "The folder changed since review; nothing was renamed"))
        try { makeFolder(target) } catch (_: FileAlreadyExistsException) {
            return Result.Refused(FOLDER_EXISTS)
        } catch (_: Exception) {
            return if (absent(target)) Result.Refused(UNAVAILABLE, unavailable = true)
                else Result.Uncertain(tr("engine.local_exclusive_rename.the_new_name_could_not_be_confirmed",
                    "The new name could not be confirmed"))
        }
        val reserved = folder(target)
        val moved = reserved != null && folder(parent) == parentIdentity && folder(source) == expected &&
            try { move(source, target); true } catch (_: Exception) { false }
        if (moved) return if (folder(target) == expected && absent(source)) Result.Renamed
            else Result.Uncertain(tr("engine.local_exclusive_rename.the_renamed_folder_could_not_be_confirmed",
                "The renamed folder could not be confirmed"))
        // Nothing moved. Removing a folder succeeds only while it is empty.
        val released = reserved != null && folder(source) == expected && folder(target) == reserved &&
            try { delete(target); absent(target) } catch (_: Exception) { false }
        return if (released) Result.Refused(UNAVAILABLE, unavailable = true)
            else Result.Uncertain(tr("engine.local_exclusive_rename.the_renamed_folder_could_not_be_confirmed",
                "The renamed folder could not be confirmed"))
    }

    /** [settle] for the folder with [identity]: left at [desired], or renamed there from [other]. */
    fun settleFolder(parent: Path, parentIdentity: Folder, desired: String, other: String, identity: Folder): Boolean {
        require(parent.isAbsolute && desired != other && listOf(desired, other).all(::plainName))
        if (folder(parent) != parentIdentity) return false
        if (folder(parent.resolve(desired)) == identity) return true
        return folder(parent.resolve(other)) == identity &&
            renameFolder(parent, parentIdentity, other, desired, identity) == Result.Renamed
    }

    private fun makeFolder(path: Path) {
        if (Build.VERSION.SDK_INT != 0) {
            try { Os.mkdir(path.toString(), 448 /* 0700 */) } catch (failure: ErrnoException) { throw translate(path, failure) }
        } else Files.createDirectory(path)
    }

    /** The empty file this operation created exclusively at a name, and its descriptor. */
    private class Reservation(val identity: LocalBackingIdentity, val descriptor: FileDescriptor?) {
        /** The name still holds exactly this reservation: same file, empty, one link. */
        fun intact(name: Path): Boolean {
            if (LocalBackingIdentity.of(name) != identity || PayloadLinkCount.of(name) != 1) return false
            return descriptor == null || LocalBackingIdentity.of(descriptor) == identity
        }

        /** Removes the reservation, only while it is still exactly this empty file. */
        fun release(name: Path): Boolean = intact(name) && try { delete(name); absent(name) } catch (_: Exception) { false }

        /** After the rename replaced it: still empty and no longer linked anywhere. */
        fun replacedUntouched(): Boolean {
            val held = descriptor ?: return true
            return try {
                val stat = Os.fstat(held)
                stat.st_ino == identity.inode && stat.st_dev == identity.device && stat.st_size == 0L && stat.st_nlink == 0L
            } catch (_: Throwable) { false }
        }

        fun close() { descriptor?.let { try { Os.close(it) } catch (_: Throwable) { } } }
    }

    private fun reserve(name: Path): Reservation {
        if (Build.VERSION.SDK_INT != 0) {
            val descriptor = try {
                Os.open(name.toString(), OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or
                    OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 384 /* 0600 */)
            } catch (failure: ErrnoException) { throw translate(name, failure) }
            val identity = LocalBackingIdentity.of(descriptor)
            if (identity == null || identity.size != 0L) {
                try { Os.close(descriptor) } catch (_: Throwable) { }
                throw IOException(tr("engine.local_exclusive_rename.the_reservation_could_not_be_identified",
                    "The reservation could not be identified"))
            }
            return Reservation(identity, descriptor)
        }
        // JVM tests: the JDK's CREATE_NEW is the same exclusive open; identity is read by name.
        Files.newByteChannel(name, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).close()
        val identity = LocalBackingIdentity.of(name)?.takeIf { it.size == 0L }
            ?: throw IOException(tr("engine.local_exclusive_rename.the_reservation_could_not_be_identified",
                "The reservation could not be identified"))
        return Reservation(identity, null)
    }

    /*
     * Shipping Android performs each change with the kernel call itself (open, rename, remove
     * through android.system.Os), as [folder] and [absent] read with lstat; JVM tests
     * (SDK_INT == 0) use the JDK. An existing name is always FileAlreadyExistsException.
     */
    private fun translate(path: Path, failure: ErrnoException): IOException = when (failure.errno) {
        OsConstants.EEXIST -> FileAlreadyExistsException(path.toString())
        OsConstants.ENOENT -> NoSuchFileException(path.toString())
        else -> IOException(path.toString(), failure)
    }

    /** rename(2); callers have confirmed [to] holds only this operation's empty reservation. */
    private fun move(from: Path, to: Path) {
        if (Build.VERSION.SDK_INT != 0) {
            try { Os.rename(from.toString(), to.toString()) } catch (failure: ErrnoException) { throw translate(to, failure) }
        } else Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
    }

    /** Removes one name; used only for this operation's own confirmed reservation. */
    private fun delete(path: Path) {
        if (Build.VERSION.SDK_INT != 0) {
            try { Os.remove(path.toString()) } catch (failure: ErrnoException) { throw translate(path, failure) }
        } else Files.delete(path)
    }

    private fun plainName(name: String) =
        name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name
}
