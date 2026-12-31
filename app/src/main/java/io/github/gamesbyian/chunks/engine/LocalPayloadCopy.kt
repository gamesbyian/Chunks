package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.checkedByteTotal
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
import io.github.gamesbyian.chunks.l10n.tr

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

    /** [sources] in order, cut into [files]: each path and length. */
    data class Recut(val sources: List<String>, val files: List<Pair<String, Long>>) {
        override fun toString() = "Recut(private)"
    }

    /** The originals as one byte stream. Each file is pinned before it opens and checked again when it ends. */
    private class Sources(private val root: Path, private val originals: MutableList<Original>,
                          private val lengths: List<Long>) : java.io.Closeable {
        private var index = 0
        private var input: FileChannel? = null
        private var position = 0L
        private val digest = MessageDigest.getInstance("SHA-256")

        /** The file read next is still the reviewed one. */
        fun ready() = index == originals.size || originalCurrent(root, originals[index])

        /** Closes a file that was read completely. False when it grew or changed. */
        fun settled(): Boolean {
            val open = input ?: return true
            if (position < lengths[index]) return true
            val ended = open.read(ByteBuffer.allocate(1)) < 0
            open.close()
            input = null
            originals[index] = originals[index].copy(sha256 = digest.digest().toHexString())
            return ended && originalCurrent(root, originals[index++])
        }

        private fun open(): Boolean {
            if (!originalCurrent(root, originals[index])) return false
            input = FileChannel.open(root.resolve(originals[index].path), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            position = 0L
            digest.reset()
            return true
        }

        /** Up to one buffer from the current file, or -1 when an original ended early, grew or changed. */
        fun read(buffer: ByteBuffer): Int {
            while (true) {
                if (!settled() || index == originals.size) return -1
                if (input == null) { if (!open()) return -1; continue }
                val room = lengths[index] - position
                if (room < buffer.remaining()) buffer.limit(buffer.position() + room.toInt())
                val count = input!!.read(buffer)
                if (count <= 0) return -1
                position += count
                digest.update(buffer.duplicate().also { it.flip() })
                return count
            }
        }

        /** Empty originals after the last byte are still pinned and digested. */
        fun finished(): Boolean {
            while (settled()) {
                if (index == originals.size) return true
                if (input != null || lengths[index] != 0L || !open()) return false
            }
            return false
        }

        override fun close() { input?.close() }
    }

    const val SPACE_MARGIN_BYTES = 64L * 1024 * 1024
    private const val BUFFER_BYTES = 1 shl 20

    fun topLevelNames(paths: List<String>): Set<String> = paths.mapTo(LinkedHashSet()) { it.substringBefore('/') }

    /**
     * Copy [paths] (declared lengths in [lengths]) from [original] to [destination]. [cancelled]
     * is polled between buffers; [progress] receives copied bytes. [afterFile] is a test seam.
     * [targets] names each copy under [destination]; by default the same relative path. With [targetLengths] the
     * same bytes, in the same order, are cut into those files instead.
     */
    fun copy(
        original: File, destination: File, paths: List<String>, lengths: List<Long>,
        targets: List<String> = paths,
        usableSpace: (File) -> Long = { it.usableSpace },
        cancelled: () -> Boolean = { false }, progress: (Long) -> Unit = {},
        rollback: (Path, List<Created>) -> Boolean = ::cleanUp,
        reviewedBacking: Map<String, LocalBackingIdentity> = emptyMap(),
        targetLengths: List<Long>? = null,
        afterFile: (Int) -> Unit = {}
    ): Result {
        val outputs = targetLengths ?: lengths
        require(paths.size == lengths.size && outputs.size == targets.size && paths.isNotEmpty() && targets.isNotEmpty())
        val total = lengths.checkedByteTotal { it }
        if (total == null || outputs.checkedByteTotal { it } != total)
            return Result.Refused(tr("engine.local_payload_copy.the_reviewed_files_do_not_add_up",
                "The reviewed files do not add up to this transfer's size"))
        val names = targets.toHashSet()
        if (paths.any { LocalPayloadCollisionSurvey.relativePathProblem(it) != null } ||
            targets.any { LocalPayloadCollisionSurvey.relativePathProblem(it) != null } ||
            names.size != targets.size || names.any { LocalPayloadCollisionSurvey.hasFileAncestor(it, names) })
            return Result.Refused(tr("engine.local_payload_copy.this_transfers_file_paths_cannot_be_copied",
                "This transfer's file paths cannot be copied safely"))
        val from = real(original) ?: return Result.Refused(tr("engine.local_payload_copy.the_transfers_folder_cannot_be_read",
            "The transfer's folder cannot be read"))
        val to = real(destination) ?: return Result.Refused(tr("engine.local_payload_copy.the_destination_folder_is_not_available",
            "The destination folder is not available"))
        val targetRoot = LocalExclusiveRename.folder(to) ?: return Result.Refused(tr("engine.local_payload_copy.the_destination_folder_changed",
            "The destination folder changed"))
        val sourceRoot = LocalExclusiveRename.folder(from) ?: return Result.Refused(tr("engine.local_payload_copy.the_original_folder_changed",
            "The original folder changed"))
        if (from == to) return Result.Refused(tr("engine.local_payload_copy.the_transfer_already_uses_that_folder",
            "The transfer already uses that folder"))
        if (to.startsWith(from) || from.startsWith(to))
            return Result.Refused(tr("engine.local_payload_copy.choose_a_folder_that_is_neither_inside",
                "Choose a folder that is neither inside nor around the transfer's folder"))
        for (name in topLevelNames(targets)) {
            if (!LocalExclusiveRename.absent(to.resolve(name)))
                return Result.Refused(tr("engine.local_payload_copy.already_exists_in_that_folder_nothing_was",
                    "\"{name}\" already exists in that folder; nothing was copied",
                    name))
        }
        if (total > Long.MAX_VALUE - SPACE_MARGIN_BYTES || usableSpace(to.toFile()) < total + SPACE_MARGIN_BYTES)
            return Result.Refused(tr("engine.local_payload_copy.not_enough_free_space_in_that_folder",
                "Not enough free space in that folder; nothing was copied"))
        // Every source must be the expected regular single-link file before anything is created.
        if (reviewedBacking.isNotEmpty() && !paths.toHashSet().containsAll(reviewedBacking.keys))
            return Result.Refused(tr("engine.local_payload_copy.the_original_file_list_changed", "The original file list changed"))
        val originals = ArrayList<Original>()
        for ((index, path) in paths.withIndex()) {
            val chain = parents(from, path)?.takeIf { it.first() == sourceRoot }
                ?: return Result.Refused(tr("engine.local_payload_copy.an_original_folder_changed_or_is_linked",
                    "An original folder changed or is linked"))
            val seen = LocalExclusiveRename.observe(from.resolve(path))
            if (seen == null || seen.links != 1 || seen.identity.backing.size != lengths[index])
                return Result.Refused(tr("engine.local_payload_copy.is_missing_incomplete_or_shared_nothing_was",
                    "\"{path}\" is missing, incomplete or shared; nothing was copied",
                    path))
            if (reviewedBacking[path]?.let { it != seen.identity.backing } == true)
                return Result.Refused(tr("engine.local_payload_copy.a_reviewed_original_was_replaced", "A reviewed original was replaced"))
            originals += Original(path, seen.identity, chain)
        }
        val created = ArrayList<Created>()
        val createdFolders = HashMap<String, Created>()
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
        try {
            Sources(from, originals, lengths).use { source ->
                for ((index, named) in targets.withIndex()) {
                    if (cancelled()) return stop(tr("engine.local_payload_copy.copy_stopped", "Copy stopped"))
                    if (!source.ready() || LocalExclusiveRename.folder(to) != targetRoot)
                        return stop(tr("engine.local_payload_copy.a_folder_or_file_changed_before_copying",
                            "A folder or file changed before copying"))
                    val chain = folders(to, named, created, createdFolders, targetRoot)
                        ?: return stop(tr("engine.local_payload_copy.a_destination_folder_changed_or_could_not",
                            "A destination folder changed or could not be created"))
                    if (parents(to, named) != chain || !source.ready())
                        return stop(tr("engine.local_payload_copy.a_folder_or_file_changed_before_copying",
                            "A folder or file changed before copying"))
                    val target = to.resolve(named)
                    val output = try {
                        FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                    } catch (_: FileAlreadyExistsException) {
                        return stop(tr("engine.local_payload_copy.appeared_in_that_folder_during_the_copy",
                            "\"{named}\" appeared in that folder during the copy",
                            named))
                    }
                    output.use {
                        val mine = LocalBackingIdentity.of(target)?.takeIf { it.size == 0L }
                            ?: return stop(tr("engine.local_payload_copy.a_copied_file_could_not_be_identified",
                                "A copied file could not be identified"))
                        created += Created(named, mine.device, mine.inode, folder = false, parents = chain)
                        digest.reset()
                        var written = 0L
                        while (written < outputs[index]) {
                            if (cancelled()) return stop(tr("engine.local_payload_copy.copy_stopped", "Copy stopped"))
                            buffer.clear()
                            if (outputs[index] - written < buffer.capacity()) buffer.limit((outputs[index] - written).toInt())
                            val read = source.read(buffer)
                            if (read <= 0) return stop(tr("engine.local_payload_copy.source_size_changed", "Source size changed"))
                            buffer.flip()
                            digest.update(buffer.asReadOnlyBuffer())
                            while (buffer.hasRemaining()) {
                                val n = output.write(buffer)
                                if (n <= 0) return stop(tr("engine.local_payload_copy.the_copy_made_no_progress",
                                    "The copy made no progress"))
                                written += n
                            }
                            copied += read
                            progress(copied)
                        }
                        output.force(true)
                        val done = LocalExclusiveRename.observe(target)?.takeIf { observed ->
                            observed.links == 1 && observed.identity.backing ==
                                LocalBackingIdentity(mine.device, mine.inode, written)
                        } ?: return stop(tr("engine.local_payload_copy.a_copied_file_could_not_be_identified",
                            "A copied file could not be identified"))
                        created[created.lastIndex] = created.last().copy(identity = done.identity,
                            sha256 = digest.digest().toHexString())
                    }
                    if (!source.settled() || parents(to, named) != chain)
                        return stop(tr("engine.local_payload_copy.an_original_changed_during_the_copy",
                            "An original changed during the copy"))
                    afterFile(index)
                    if (cancelled()) return stop(tr("engine.local_payload_copy.copy_stopped", "Copy stopped"))
                }
                if (!source.finished()) return stop(tr("engine.local_payload_copy.an_original_changed_during_the_copy",
                    "An original changed during the copy"))
            }
        } catch (_: IOException) {
            return stop(tr("engine.local_payload_copy.a_file_could_not_be_copied", "A file could not be copied"))
        } catch (_: SecurityException) {
            return stop(tr("engine.local_payload_copy.a_file_could_not_be_copied", "A file could not be copied"))
        }
        return Result.Copied(to.toFile(), originals, created, copied)
    }

    /** Creates each missing folder on the way to [relative], recording only those it created. */
    private fun folders(
        root: Path, relative: String, created: MutableList<Created>, createdFolders: MutableMap<String, Created>,
        targetRoot: LocalExclusiveRename.Folder
    ): List<LocalExclusiveRename.Folder>? {
        var current = root
        val chain = mutableListOf(targetRoot)
        for (part in relative.split('/').dropLast(1)) {
            current = current.resolve(part)
            val name = root.relativize(current).toString()
            if (parents(root, name) != chain) return null
            val previous = LocalExclusiveRename.folder(current)
            if (previous != null) {
                // Never adopt a folder another writer created at the same path.
                val owned = createdFolders[name] ?: return null
                if (owned.device != previous.device || owned.inode != previous.inode || owned.parents != chain) return null
                chain += previous
                continue
            }
            try { Files.createDirectory(current) } catch (_: Exception) { return null }
            val folder = LocalExclusiveRename.folder(current) ?: return null
            val owned = Created(name, folder.device, folder.inode, folder = true, parents = chain.toList())
            created += owned
            createdFolders[name] = owned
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
