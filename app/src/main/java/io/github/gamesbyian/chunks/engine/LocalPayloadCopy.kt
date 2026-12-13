package io.github.gamesbyian.chunks.engine

import java.security.MessageDigest
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Copy one stopped transfer's complete payload into another folder, for "Move files to
 * another place" (TRANSFER-FILE-RECOVERY, Local relocation, O102).
 *
 * Every file and folder this copy creates is created exclusively (`CREATE_NEW`, `mkdir`), so an
 * existing name at the destination is never written to, and the copy is refused before any
 * byte if a top-level name is already there. Each source file must be one regular, single-link
 * file of the declared length, and must keep its exact identity (device, inode, length,
 * modification time) through the copy. Each copy is flushed to storage before the next.
 *
 * The originals are only read. On failure or cancellation, only what this copy created is
 * removed: a file only while it is still the exact file created (device and inode), a folder
 * only while it is empty. Nothing here verifies pieces: the engine's stopped check of the copy
 * is the proof, before the transfer may start from it.
 */
internal object LocalPayloadCopy {
    /** One declared file and the exact original it was copied from. */
    data class Original(val path: String, val identity: LocalExclusiveRename.Identity, val sha256: String? = null)

    /**
     * Something this copy created: a folder by device and inode; a file by device and inode and,
     * once written, by its exact [identity] (size and modification time), because a file removed
     * and replaced at the same name can be given the same inode.
     */
    data class Created(
        val path: String, val device: Long, val inode: Long, val folder: Boolean,
        val identity: LocalExclusiveRename.Identity? = null, val sha256: String? = null,
    )

    sealed interface Result {
        data class Copied(val destination: File, val originals: List<Original>, val created: List<Created>,
            val bytes: Long) : Result
        /** Nothing was created. */
        data class Refused(val reason: String) : Result
        /** Stopped before finishing; [cleaned] when everything this copy created was removed. */
        data class Stopped(val reason: String, val cleaned: Boolean) : Result
    }

    const val SPACE_MARGIN_BYTES = 64L * 1024 * 1024
    private const val BUFFER_BYTES = 1 shl 20

    fun topLevelNames(paths: List<String>): Set<String> = paths.mapTo(LinkedHashSet()) { it.substringBefore('/') }

    /**
     * Copy [paths] (declared lengths in [lengths]) from [original] to [destination]. [cancelled]
     * is polled between buffers; [progress] receives copied bytes. [afterFile] is a test seam.
     */
    fun copy(
        original: File, destination: File, paths: List<String>, lengths: List<Long>,
        usableSpace: (File) -> Long = { it.usableSpace },
        cancelled: () -> Boolean = { false }, progress: (Long) -> Unit = {},
        rollback: (Path, List<Created>) -> Boolean = ::cleanUp,
        afterFile: (Int) -> Unit = {}
    ): Result {
        require(paths.size == lengths.size && paths.isNotEmpty())
        if (paths.any { LocalPayloadCollisionSurvey.relativePathProblem(it) != null })
            return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 70"); Result.Refused("This transfer's file paths cannot be copied safely") }
        val from = real(original) ?: return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 71"); Result.Refused("The transfer's folder cannot be read") }
        val to = real(destination) ?: return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 72"); Result.Refused("The destination folder is not available") }
        if (from == to) return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 73"); Result.Refused("The transfer already uses that folder") }
        if (to.startsWith(from) || from.startsWith(to))
            return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 75"); Result.Refused("Choose a folder that is neither inside nor around the transfer's folder") }
        for (name in topLevelNames(paths)) {
            if (!LocalExclusiveRename.absent(to.resolve(name)))
                return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 78"); Result.Refused("\"$name\" already exists in that folder; nothing was copied") }
        }
        val total = lengths.sum()
        if (usableSpace(to.toFile()) < total + SPACE_MARGIN_BYTES)
            return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 82"); Result.Refused("Not enough free space in that folder; nothing was copied") }
        // Every source must be the expected regular single-link file before anything is created.
        val originals = ArrayList<Original>()
        for ((index, path) in paths.withIndex()) {
            val seen = LocalExclusiveRename.observe(from.resolve(path))
            if (seen == null || seen.links != 1 || seen.identity.backing.size != lengths[index])
                return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 88"); Result.Refused("\"$path\" is missing, incomplete or shared; nothing was copied") }
            originals += Original(path, seen.identity)
        }
        val created = ArrayList<Created>()
        val buffer = ByteBuffer.allocate(BUFFER_BYTES)
        val digest = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        fun stop(reason: String): Result.Stopped {
            // The file being written, if any, is recorded as it stands now; a different file is kept.
            val last = created.lastOrNull()
            if (last != null && !last.folder && last.identity == null) {
                val now = LocalExclusiveRename.observe(to.resolve(last.path))
                    ?.takeIf { it.links == 1 && it.identity.backing.device == last.device && it.identity.backing.inode == last.inode }
                created[created.lastIndex] = last.copy(identity = now?.identity, sha256 = digest.digest().toHexString())
            }
            return Result.Stopped(reason, rollback(to, created))
        }
        try {
            for ((index, path) in paths.withIndex()) {
                val parent = path.substringBeforeLast('/', "")
                if (parent.isNotEmpty() && !folders(to, parent, created))
                    return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 109"); stop("A folder could not be created") }
                val target = to.resolve(path)
                val source = from.resolve(path)
                FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
                    val output = try {
                        FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                    } catch (_: FileAlreadyExistsException) {
                        return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 116"); stop("\"$path\" appeared in that folder during the copy") }
                    }
                    output.use {
                        val mine = LocalBackingIdentity.of(target)?.takeIf { it.size == 0L }
                            ?: return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 120"); stop("A copied file could not be identified") }
                        created += Created(path, mine.device, mine.inode, folder = false)
                        digest.reset()
                        var written = 0L
                        while (true) {
                            if (cancelled()) return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 125"); stop("Copy stopped") }
                            buffer.clear()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0 || written > lengths[index] - read) return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 129"); stop("Source size changed") }
                            buffer.flip()
                            digest.update(buffer.asReadOnlyBuffer())
                            while (buffer.hasRemaining()) {
                                val n = output.write(buffer)
                                if (n <= 0) return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 134"); stop("The copy made no progress") }
                                written += n
                            }
                            copied += read
                            progress(copied)
                        }
                        output.force(true)
                        if (written != lengths[index]) return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 141"); stop("\"$path\" changed during the copy") }
                        val done = LocalExclusiveRename.observe(target)?.takeIf { observed ->
                            observed.links == 1 && observed.identity.backing ==
                                LocalBackingIdentity(mine.device, mine.inode, written)
                        } ?: return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 145"); stop("A copied file could not be identified") }
                        val sha256 = digest.digest().toHexString()
                        created[created.lastIndex] = created.last().copy(identity = done.identity, sha256 = sha256)
                        originals[index] = originals[index].copy(sha256 = sha256)
                    }
                }
                if (LocalExclusiveRename.observe(source)?.takeIf { it.links == 1 }?.identity != originals[index].identity)
                    return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 152"); stop("\"$path\" changed during the copy") }
                afterFile(index)
            }
        } catch (_: IOException) {
            return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 156"); stop("A file could not be copied") }
        } catch (_: SecurityException) {
            return kotlin.run { android.util.Log.i("CopyStage", "LocalPayloadCopy 158"); stop("A file could not be copied") }
        }
        return Result.Copied(to.toFile(), originals, created, copied)
    }

    /** Creates each missing folder on the way to [relative], recording only those it created. */
    private fun folders(root: Path, relative: String, created: MutableList<Created>): Boolean {
        var current = root
        for (part in relative.split('/')) {
            current = current.resolve(part)
            if (LocalExclusiveRename.folder(current) != null) {
                // Only a folder this copy created may be reused; anything else was refused above.
                if (created.none { it.folder && root.resolve(it.path) == current }) return false
                continue
            }
            try { Files.createDirectory(current) } catch (_: Exception) { return false }
            val folder = LocalExclusiveRename.folder(current) ?: return false
            created += Created(root.relativize(current).toString(), folder.device, folder.inode, folder = true)
        }
        return true
    }

    /**
     * Removes, newest first, only what this copy created: a file still the exact created file, a
     * folder still the exact created folder and empty. True when all of it is gone.
     */
    fun cleanUp(root: Path, created: List<Created>): Boolean =
        removeVerified(root, created, created.filter { intact(root, it) }.toSet())

    // Read content outside the engine lock. Recheck the exact backing under the
    // same lock as the final claim survey, including created directory identities.
    fun removeVerified(root: Path, created: List<Created>, verified: Set<Created>): Boolean {
        var all = true
        for (item in created.asReversed()) {
            val path = root.resolve(item.path)
            val unchanged = item in verified && if (item.folder) intact(root, item)
                else item.identity != null && LocalExclusiveRename.observe(path) ==
                    LocalExclusiveRename.Observed(item.identity, 1)
            if (!unchanged) {
                if (!LocalExclusiveRename.absent(path)) all = false
                continue
            }
            try { Files.delete(path) } catch (_: Exception) { all = false }
        }
        return all
    }

    /** True when [item] is still exactly what this copy created; a file never recorded is not. */
    fun intact(root: Path, item: Created): Boolean {
        val path = root.resolve(item.path)
        return if (item.folder) LocalExclusiveRename.folder(path)?.let { it.device == item.device && it.inode == item.inode } == true
        else item.identity != null && matches(path, item.identity, item.sha256)
    }

    /** Device, inode, size and mtime can all survive an in-place edit. Read exactly
     * the reviewed length and check the same single-link object on both sides. */
    fun originalIntact(root: Path, item: Original): Boolean =
        matches(root.resolve(item.path), item.identity, item.sha256)

    private fun matches(path: Path, identity: LocalExclusiveRename.Identity, sha256: String?): Boolean {
        val expected = LocalExclusiveRename.Observed(identity, 1)
        if (sha256 == null || LocalExclusiveRename.observe(path) != expected) return false
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteBuffer.allocate(identity.backing.size.coerceIn(1L, BUFFER_BYTES.toLong()).toInt())
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
                if (input.size() != identity.backing.size) return false
                var remaining = identity.backing.size
                while (remaining > 0) {
                    buffer.clear()
                    val count = input.read(buffer)
                    if (count <= 0 || count > remaining) return false
                    remaining -= count
                    buffer.flip()
                    digest.update(buffer)
                }
                input.size() == identity.backing.size && digest.digest().toHexString() == sha256 &&
                    LocalExclusiveRename.observe(path) == expected
            }
        } catch (_: IOException) { false }
        catch (_: SecurityException) { false }
    }

    private fun real(folder: File): Path? = try {
        val path = folder.toPath().toAbsolutePath()
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) null else path.toRealPath()
    } catch (_: Exception) { null }
}
