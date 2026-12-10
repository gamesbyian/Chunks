package io.github.gamesbyian.chunks.engine

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * Non-replacing rename of one regular, single-link payload file within its own folder
 * (TRANSFER-FILE-RECOVERY, Local engine-backed file rename).
 *
 * The new name is created with the kernel's exclusive `link()`, which never replaces an
 * occupant: an existing name, including a case variant on a case-insensitive filesystem, is
 * refused with nothing changed. A filesystem without hard links (Android shared storage) is
 * reported as unavailable, also with nothing changed; no weaker fallback is attempted.
 *
 * The old name is never unlinked where it stands. It is moved into a hidden quarantine folder
 * this operation creates exclusively, its exact identity is confirmed there, and only then is
 * that quarantined link removed. A different file found there (an occupant that appeared at
 * the old name) is linked back to its name and kept. The same [settle] routine completes or
 * reverses an interrupted rename on recovery.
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

    const val UNAVAILABLE =
        "This storage cannot rename a file without risk of replacing another one; nothing was renamed"

    fun observe(path: Path): Observed? = try {
        val backing = LocalBackingIdentity.of(path)
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val links = PayloadLinkCount.of(path)
        if (backing == null || links == null || !attributes.isRegularFile || attributes.size() != backing.size) null
        else Observed(Identity(backing, attributes.lastModifiedTime().toMillis()), links)
    } catch (_: IOException) { null } catch (_: SecurityException) { null }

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

    /** The hidden quarantine folder name for one journaled operation. */
    fun quarantineName(key: String, index: Int) = ".chunks-rename-${key.take(16)}-$index"

    /**
     * Rename [from] to [to] in [parent], whose identity must still be [parentIdentity].
     * [expected] is the reviewed single-link source; [quarantine] is journaled first.
     */
    fun rename(
        parent: Path, parentIdentity: Folder, from: String, to: String,
        expected: Identity, quarantine: String
    ): Result {
        require(parent.isAbsolute && from != to && listOf(from, to, quarantine).all(::plainName))
        if (folder(parent) != parentIdentity)
            return Result.Refused("The file's folder changed since review; nothing was renamed")
        val source = parent.resolve(from)
        val target = parent.resolve(to)
        if (observe(source) != Observed(expected, 1))
            return Result.Refused("The file changed since review; nothing was renamed")
        if (!absent(parent.resolve(quarantine)))
            return Result.Refused("An earlier rename left review files in this folder; nothing was renamed")
        try {
            link(target, source)
        } catch (_: FileAlreadyExistsException) {
            return Result.Refused("A file with the new name already exists; nothing was renamed")
        } catch (_: Exception) {
            // A failed link() creates nothing; prove that before saying so.
            return if (absent(target) && observe(source) == Observed(expected, 1))
                Result.Refused(UNAVAILABLE, unavailable = true)
            else Result.Uncertain("The new name could not be confirmed")
        }
        return if (settle(parent, to, from, expected, quarantine)) Result.Renamed
            else Result.Uncertain("The renamed file could not be confirmed")
    }

    /**
     * Leave exactly one link to [identity], at [desired] in [parent], with [other] the second
     * name of the same operation. When [desired] does not hold [identity] it must be absent,
     * and is created by exclusive link from wherever [identity] is found. A link to [identity]
     * at [other] is moved into [quarantine], confirmed there and only then removed. A file with
     * any other identity is never removed: one found in quarantine is linked back to its name.
     * True only when [desired] is then the single link to [identity] and quarantine is gone.
     */
    fun settle(parent: Path, desired: String, other: String, identity: Identity, quarantine: String): Boolean {
        require(parent.isAbsolute && desired != other && listOf(desired, other, quarantine).all(::plainName))
        val hold = parent.resolve(quarantine)
        val slots = listOf(desired, other).associateWith { hold.resolve(slot(it)) }
        val target = parent.resolve(desired)
        val elsewhere = parent.resolve(other)
        if (observe(target)?.identity != identity) {
            if (!absent(target)) return false
            val found = (listOf(elsewhere) + slots.values).firstOrNull { observe(it)?.identity == identity }
                ?: return false
            try { link(target, found) } catch (_: Exception) { return false }
            if (observe(target)?.identity != identity) return false
        }
        if (observe(elsewhere)?.identity == identity) {
            val slot = slots.getValue(other)
            if (!quarantineFolder(hold) || !absent(slot)) return false
            try { move(elsewhere, slot) } catch (_: Exception) { return false }
        }
        if (folder(hold) != null) {
            for ((name, slot) in slots) {
                if (absent(slot)) continue
                val moved = observe(slot)
                if (moved?.identity != identity) {
                    // Something else was at that name when it was moved: give it its name back.
                    restore(slot, parent.resolve(name))
                    return false
                }
                // Only a confirmed quarantined link to the same file, inside the folder this
                // operation created, is removed; the file itself remains at [desired].
                try { delete(slot) } catch (_: Exception) { return false }
            }
            // Removes the folder only when empty; never its contents.
            try { delete(hold) } catch (_: Exception) { return false }
        }
        return observe(target) == Observed(identity, 1) && absent(hold)
    }

    private fun slot(name: String) = "link-" + MessageDigest.getInstance("SHA-256")
        .digest(name.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

    private fun quarantineFolder(hold: Path): Boolean = try {
        createDirectory(hold)
        true
    } catch (_: FileAlreadyExistsException) {
        // Only an earlier attempt of this same journaled operation creates this name.
        folder(hold) != null
    } catch (_: Exception) { false }

    private fun restore(slot: Path, name: Path) {
        try {
            link(name, slot)
            if (observe(name)?.identity == observe(slot)?.identity) delete(slot)
        } catch (_: Exception) { /* left in quarantine for review, never deleted */ }
    }

    /*
     * Shipping Android performs each change with the kernel call itself (link, rename, mkdir,
     * remove through android.system.Os), as [folder] and [absent] read with lstat; JVM tests
     * (SDK_INT == 0) use the JDK. An existing name is always FileAlreadyExistsException, so
     * the exclusive refusal is the same on both; any other failure is an IOException.
     */
    private fun kernel(path: Path, call: () -> Unit): Boolean {
        if (Build.VERSION.SDK_INT == 0) return false
        try { call() } catch (failure: ErrnoException) {
            if (failure.errno == OsConstants.EEXIST) throw FileAlreadyExistsException(path.toString())
            if (failure.errno == OsConstants.ENOENT) throw NoSuchFileException(path.toString())
            throw IOException(path.toString(), failure)
        }
        return true
    }

    /** Exclusive hard link: [name] is created for [existing] and never replaces an occupant. */
    private fun link(name: Path, existing: Path) {
        if (!kernel(name) { Os.link(existing.toString(), name.toString()) }) Files.createLink(name, existing)
    }

    /** Callers prove [to] absent first, inside a folder this operation created. */
    private fun move(from: Path, to: Path) {
        if (!kernel(to) { Os.rename(from.toString(), to.toString()) })
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
    }

    /** Removes one name, or an empty folder; never a folder's contents. */
    private fun delete(path: Path) {
        if (!kernel(path) { Os.remove(path.toString()) }) Files.delete(path)
    }

    private fun createDirectory(path: Path) {
        if (!kernel(path) { Os.mkdir(path.toString(), 0b111_000_000) }) Files.createDirectory(path)
    }

    private fun plainName(name: String) =
        name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name
}
