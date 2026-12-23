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
    data class Original(val path: String, val identity: LocalExclusiveRename.Identity,
                        val parents: List<LocalExclusiveRename.Folder>, val sha256: String? = null)

    /**
     * Something this copy created: a folder by device and inode; a file by device and inode and,
     * once written, by its exact [identity] (size and modification time), because a file removed
     * and replaced at the same name can be given the same inode.
     */
    data class Created(
        val path: String, val device: Long, val inode: Long, val folder: Boolean,
        val parents: List<LocalExclusiveRename.Folder>,
        val identity: LocalExclusiveRename.Identity? = null, val sha256: String? = null,
    )

    /** NOFOLLOW on a file alone does not cover the folders on the way to it. */
    private fun parents(root: Path, relative: String) = directoryChain(root, relative.split('/').dropLast(1))

    private fun directoryChain(root: Path, parts: List<String>): List<LocalExclusiveRename.Folder>? {
        val result = mutableListOf(LocalExclusiveRename.folder(root) ?: return null)
        var current = root
        for (part in parts) {
            current = current.resolve(part)
            result += LocalExclusiveRename.folder(current) ?: return null
        }
        return result
    }

    fun originalCurrent(root: Path, item: Original) = parents(root, item.path) == item.parents &&
        LocalExclusiveRename.observe(root.resolve(item.path)) == LocalExclusiveRename.Observed(item.identity, 1)

    /** Fast path for command exclusion after the full content read outside the lock. */
    fun copiedFileCurrent(root: Path, item: Created): Boolean =
        !item.folder && item.identity != null && parents(root, item.path) == item.parents &&
            LocalExclusiveRename.observe(root.resolve(item.path)) == LocalExclusiveRename.Observed(item.identity, 1)

    fun originalFolderCurrent(root: Path, folder: String, item: Original): Boolean {
        if (!item.path.startsWith("$folder/")) return false
        val depth = folder.count { it == '/' } + 2
        return directoryChain(root, folder.split('/')) == item.parents.take(depth)
    }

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
     * [targets] names each copy under [destination]; by default the same relative path.
     * With other [targetLengths], the sources in order form one stream cut at those lengths, so files can
     * be split or joined. The totals must agree.
     */
    fun copy(
        original: File, destination: File, paths: List<String>, lengths: List<Long>,
        targets: List<String> = paths,
        targetLengths: List<Long> = lengths,
        usableSpace: (File) -> Long = { it.usableSpace },
        cancelled: () -> Boolean = { false }, progress: (Long) -> Unit = {},
        rollback: (Path, List<Created>) -> Boolean = ::cleanUp,
        reviewedBacking: Map<String, LocalBackingIdentity> = emptyMap(),
        afterFile: (Int) -> Unit = {}
    ): Result {
        require(paths.size == lengths.size && targets.size == targetLengths.size && paths.isNotEmpty() &&
            targets.isNotEmpty() && targetLengths.all { it >= 0 })
        if (targetLengths.sum() != lengths.sum()) return Result.Refused("The planned files do not hold the same bytes")
        if ((paths + targets).any { LocalPayloadCollisionSurvey.relativePathProblem(it) != null } ||
            targets.toSet().size != targets.size ||
            targets.any { a -> targets.any { b -> b.startsWith("$a/") } })
            return Result.Refused("This transfer's file paths cannot be copied safely")
        val from = real(original) ?: return Result.Refused("The transfer's folder cannot be read")
        val to = real(destination) ?: return Result.Refused("The destination folder is not available")
        val targetRoot = LocalExclusiveRename.folder(to) ?: return Result.Refused("The destination folder changed")
        val sourceRoot = LocalExclusiveRename.folder(from) ?: return Result.Refused("The original folder changed")
        if (from == to) return Result.Refused("The transfer already uses that folder")
        if (to.startsWith(from) || from.startsWith(to))
            return Result.Refused("Choose a folder that is neither inside nor around the transfer's folder")
        for (name in topLevelNames(targets)) {
            if (!LocalExclusiveRename.absent(to.resolve(name)))
                return Result.Refused("\"$name\" already exists in that folder; nothing was copied")
        }
        val total = lengths.sum()
        if (usableSpace(to.toFile()) < total + SPACE_MARGIN_BYTES)
            return Result.Refused("Not enough free space in that folder; nothing was copied")
        // Every source must be the expected regular single-link file before anything is created.
        if (!paths.containsAll(reviewedBacking.keys))
            return Result.Refused("The original file list changed")
        val originals = ArrayList<Original>()
        for ((index, path) in paths.withIndex()) {
            val chain = parents(from, path)?.takeIf { it.first() == sourceRoot }
                ?: return Result.Refused("An original folder changed or is linked")
            val seen = LocalExclusiveRename.observe(from.resolve(path))
            if (seen == null || seen.links != 1 || seen.identity.backing.size != lengths[index])
                return Result.Refused("\"$path\" is missing, incomplete or shared; nothing was copied")
            if (reviewedBacking[path]?.let { it != seen.identity.backing } == true)
                return Result.Refused("A reviewed original was replaced")
            originals += Original(path, seen.identity, chain)
        }
        val created = ArrayList<Created>()
        val buffer = ByteBuffer.allocate(BUFFER_BYTES)
        val digest = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        fun stop(reason: String): Result.Stopped {
            // The file being written, if any, is recorded as it stands now; a different file is kept.
            val last = created.lastOrNull()
            if (last != null && !last.folder && last.identity == null && parents(to, last.path) == last.parents) {
                val now = LocalExclusiveRename.observe(to.resolve(last.path))
                    ?.takeIf { it.links == 1 && it.identity.backing.device == last.device && it.identity.backing.inode == last.inode }
                created[created.lastIndex] = last.copy(identity = now?.identity, sha256 = digest.digest().toHexString())
            }
            return Result.Stopped(reason, rollback(to, created))
        }
        // Sources are read in order as one stream. One-to-one, each target ends exactly where its source does.
        var source = 0
        var input: FileChannel? = null
        var taken = 0L
        val sourceDigest = MessageDigest.getInstance("SHA-256")
        fun openSource(): String? {
            if (!originalCurrent(from, originals[source])) return "A folder or file changed before copying"
            input = FileChannel.open(from.resolve(paths[source]), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            taken = 0L
            sourceDigest.reset()
            return null
        }
        fun finishSource(): String? {
            val open = input ?: return null
            buffer.clear()
            if (open.read(buffer) != -1) return "Source size changed"
            open.close()
            input = null
            originals[source] = originals[source].copy(sha256 = sourceDigest.digest().toHexString())
            if (!originalCurrent(from, originals[source])) return "\"${paths[source]}\" changed during the copy"
            source++
            return null
        }
        try {
            for ((index, named) in targets.withIndex()) {
                if (cancelled()) return stop("Copy stopped")
                fun sourceCurrent() = source == paths.size || originalCurrent(from, originals[source])
                if (!sourceCurrent() || LocalExclusiveRename.folder(to) != targetRoot)
                    return stop("A folder or file changed before copying")
                val chain = folders(to, named, created, targetRoot)
                    ?: return stop("A destination folder changed or could not be created")
                if (parents(to, named) != chain || !sourceCurrent())
                    return stop("A folder or file changed before copying")
                if (input == null && source < paths.size) openSource()?.let { return stop(it) }
                val target = to.resolve(named)
                val output = try {
                    FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                } catch (_: FileAlreadyExistsException) {
                    return stop("\"$named\" appeared in that folder during the copy")
                }
                output.use {
                    val mine = LocalBackingIdentity.of(target)?.takeIf { it.size == 0L }
                        ?: return stop("A copied file could not be identified")
                    created += Created(named, mine.device, mine.inode, folder = false, parents = chain)
                    digest.reset()
                    var written = 0L
                    while (written < targetLengths[index]) {
                        if (cancelled()) return stop("Copy stopped")
                        while (input == null || taken == lengths[source]) {
                            finishSource()?.let { return stop(it) }
                            if (source == paths.size) return stop("Source size changed")
                            openSource()?.let { return stop(it) }
                        }
                        buffer.clear()
                        buffer.limit(minOf(buffer.capacity().toLong(), targetLengths[index] - written,
                            lengths[source] - taken).toInt())
                        val read = requireNotNull(input).read(buffer)
                        if (read <= 0) return stop("\"${paths[source]}\" changed during the copy")
                        buffer.flip()
                        digest.update(buffer.asReadOnlyBuffer())
                        sourceDigest.update(buffer.asReadOnlyBuffer())
                        while (buffer.hasRemaining()) {
                            val n = output.write(buffer)
                            if (n <= 0) return stop("The copy made no progress")
                            written += n
                        }
                        taken += read
                        copied += read
                        progress(copied)
                    }
                    output.force(true)
                    val done = LocalExclusiveRename.observe(target)?.takeIf { observed ->
                        observed.links == 1 && observed.identity.backing ==
                            LocalBackingIdentity(mine.device, mine.inode, written)
                    } ?: return stop("A copied file could not be identified")
                    created[created.lastIndex] = created.last().copy(identity = done.identity,
                        sha256 = digest.digest().toHexString())
                }
                if (input != null && taken == lengths[source]) finishSource()?.let { return stop(it) }
                if (!sourceCurrent() || parents(to, named) != chain)
                    return stop("\"$named\" changed during the copy")
                afterFile(index)
                if (cancelled()) return stop("Copy stopped")
            }
            // Only empty files can be left once every target byte is written.
            while (source < paths.size) {
                if (input == null) openSource()?.let { return stop(it) }
                finishSource()?.let { return stop(it) }
            }
        } catch (_: IOException) {
            return stop("A file could not be copied")
        } catch (_: SecurityException) {
            return stop("A file could not be copied")
        } finally {
            input?.close()
        }
        return Result.Copied(to.toFile(), originals, created, copied)
    }

    /** Creates each missing folder on the way to [relative], recording only those it created. */
    private fun folders(root: Path, relative: String, created: MutableList<Created>,
                        targetRoot: LocalExclusiveRename.Folder): List<LocalExclusiveRename.Folder>? {
        var current = root
        val chain = mutableListOf(targetRoot)
        for (part in relative.split('/').dropLast(1)) {
            current = current.resolve(part)
            val name = root.relativize(current).toString()
            if (parents(root, name) != chain) return null
            val previous = LocalExclusiveRename.folder(current)
            if (previous != null) {
                // Never adopt a folder another writer created at the same path.
                if (created.none { it.folder && it.path == name && it.device == previous.device &&
                    it.inode == previous.inode && it.parents == chain }) return null
                chain += previous
                continue
            }
            try { Files.createDirectory(current) } catch (_: Exception) { return null }
            val folder = LocalExclusiveRename.folder(current) ?: return null
            created += Created(name, folder.device, folder.inode, folder = true, parents = chain.toList())
            chain += folder
        }
        return chain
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
            if (parents(root, item.path) != item.parents) {
                all = false
                continue
            }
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
        if (parents(root, item.path) != item.parents) return false
        val path = root.resolve(item.path)
        return if (item.folder) LocalExclusiveRename.folder(path)?.let { it.device == item.device && it.inode == item.inode } == true
        else item.identity != null && matches(path, item.identity, item.sha256)
    }

    /** Device, inode, size and mtime can all survive an in-place edit. Read exactly
     * the reviewed length and check the same single-link object on both sides. */
    fun originalIntact(root: Path, item: Original): Boolean =
        originalCurrent(root, item) && matches(root.resolve(item.path), item.identity, item.sha256)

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
