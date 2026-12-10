package io.github.gamesbyian.chunks.engine

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Non-replacing rename of one regular, single-link payload file within its own folder
 * (TRANSFER-FILE-RECOVERY, Local engine-backed file rename).
 *
 * Android exposes neither renameat2(RENAME_NOREPLACE) nor link() on shared storage, so the
 * new name is first claimed by exclusive creation of an empty placeholder. The atomic rename
 * then replaces only that placeholder, re-observed immediately before. A collision, including
 * a case-only rename on a case-insensitive filesystem, is refused and nothing changes. No
 * file other than the placeholder Chunks itself created is ever removed.
 */
internal object LocalExclusiveRename {
    sealed interface Result {
        data object Renamed : Result
        /** Nothing changed: the source keeps its name and no placeholder remains. */
        data class Refused(val reason: String) : Result
        /** The outcome could not be proven; leave both names for reconciliation. */
        data class Uncertain(val reason: String) : Result
    }

    /** Identity of one regular single-link file. A rename keeps every field. */
    data class Observed(val identity: Any, val size: Long, val modified: Long)

    fun observe(path: Path): Observed? = try {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val identity = attributes.fileKey()
        if (!attributes.isRegularFile || identity == null || PayloadLinkCount.of(path) != 1) null
        else Observed(identity, attributes.size(), attributes.lastModifiedTime().toMillis())
    } catch (_: IOException) { null } catch (_: SecurityException) { null }

    /** True only on a positive "no such file" answer; an unreadable name is not absent. */
    fun absent(path: Path): Boolean = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        false
    } catch (_: NoSuchFileException) { true } catch (_: Exception) { false }

    fun rename(from: Path, to: Path, expected: Observed): Result {
        require(from.isAbsolute && to.isAbsolute && from.parent == to.parent && from.fileName != to.fileName)
        if (observe(from) != expected) return Result.Refused("The file changed since review; nothing was renamed")
        try {
            Files.createFile(to)
        } catch (_: FileAlreadyExistsException) {
            return Result.Refused("A file with the new name already exists; nothing was renamed")
        } catch (_: Exception) {
            return Result.Refused("The new name could not be reserved; nothing was renamed")
        }
        val placeholder = observePlaceholder(to)
            ?: return Result.Uncertain("The reserved new name could not be confirmed")
        fun release(reason: String): Result =
            if (observePlaceholder(to) == placeholder && runCatching { Files.delete(to) }.isSuccess) Result.Refused(reason)
            else Result.Uncertain("$reason, and the reserved new name could not be released")
        if (observe(from) != expected) return release("The file changed since review; nothing was renamed")
        // Replace only the empty placeholder this call created, observed just now.
        if (observePlaceholder(to) != placeholder)
            return Result.Uncertain("The reserved new name changed before the rename")
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            return if (observe(from) == expected) release("The rename failed; nothing was renamed")
                else Result.Uncertain("The rename did not confirm")
        }
        return if (observe(to) == expected && absent(from)) Result.Renamed
            else Result.Uncertain("The renamed file could not be confirmed")
    }

    private fun observePlaceholder(path: Path): Any? = try {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        attributes.fileKey()?.takeIf { attributes.isRegularFile && attributes.size() == 0L }
    } catch (_: Exception) { null }
}
