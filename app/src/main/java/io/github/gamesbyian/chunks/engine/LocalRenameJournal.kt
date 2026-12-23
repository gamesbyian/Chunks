package io.github.gamesbyian.chunks.engine

import java.io.File
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.Base64

/**
 * Durable intent for one in-flight Local rename of one or more files, kept in app-private engine state.
 *
 * Written before the physical rename and removed only after the saved snapshot and the
 * file names agree. It carries each file's exact identity (device, inode, length, modification
 * time) and its folder's identity, so recovery acts only on that exact file in that exact
 * folder. On the next admission of the same transfer, the saved
 * snapshot decides which name is correct and [LocalExclusiveRename.settle] leaves the file
 * there; anything ambiguous keeps the journal, changes nothing and refuses Start.
 */
internal class LocalRenameJournal(private val directory: File) {
    data class Entry(
        val index: Int, val from: String, val to: String,
        val identity: LocalExclusiveRename.Identity,
        val folder: LocalExclusiveRename.Folder,
        val owner: TorrentIdentity? = null
    )

    /** The intent of one folder rename: the folder's own identity and that of the folder holding it. */
    data class FolderEntry(
        val from: String, val to: String, val folder: LocalExclusiveRename.Folder,
        val parent: LocalExclusiveRename.Folder, val owner: TorrentIdentity
    )

    fun present(key: String): Boolean = !Files.notExists(file(key).toPath(), LinkOption.NOFOLLOW_LINKS)

    /** Every file of the pending rename, or null when the intent is unreadable. */
    fun readAll(key: String): List<Entry>? = try {
        val path = file(key).toPath()
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) in 1..MAX_BYTES)
        val lines = file(key).readText(Charsets.UTF_8).split('\n')
        if (lines[0] != SEVERAL) listOfNotNull(read(key)).ifEmpty { null }
        else {
            val owner = requireNotNull(TorrentIdentity.decode(lines[1])).also { require(it.legacyLocator() == key) }
            val count = lines[2].toInt()
            require(count in 2..MAX_FILES && lines.size == 3 + count * FIELDS + 1 && lines.last().isEmpty())
            lines.subList(3, lines.size - 1).chunked(FIELDS).map { fields ->
                Entry(fields[0].toInt(), decode(fields[1]), decode(fields[2]),
                    LocalExclusiveRename.Identity(LocalBackingIdentity(fields[3].toLong(), fields[4].toLong(),
                        fields[5].toLong()), fields[6].toLong()),
                    LocalExclusiveRename.Folder(fields[7].toLong(), fields[8].toLong()), owner)
            }.also { entries ->
                require(entries.all { it.index >= 0 && it.identity.backing.size >= 0 && it.from != it.to })
                require(entries.distinctBy { it.index }.size == count)
            }
        }
    } catch (_: Exception) { null }

    fun read(key: String): Entry? = try {
        val path = file(key).toPath()
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) in 1..65536L)
        val lines = file(key).readText(Charsets.UTF_8).split('\n')
        val owner = when {
            lines.size == 11 && lines[0] == LEGACY && lines.last().isEmpty() -> null
            lines.size == 12 && lines[0] == VERSION && lines.last().isEmpty() ->
                requireNotNull(TorrentIdentity.decode(lines[10])).also { require(it.legacyLocator() == key) }
            else -> error("Unreadable rename intent")
        }
        Entry(lines[1].toInt(), decode(lines[2]), decode(lines[3]),
            LocalExclusiveRename.Identity(
                LocalBackingIdentity(lines[4].toLong(), lines[5].toLong(), lines[6].toLong()), lines[7].toLong()),
            LocalExclusiveRename.Folder(lines[8].toLong(), lines[9].toLong()), owner)
            .takeIf { it.index >= 0 && it.identity.backing.size >= 0 && it.from != it.to }
    } catch (_: Exception) { null }

    /** False when the intent cannot be made durable or another intent is pending. */
    fun write(key: String, entry: Entry): Boolean = write(key, listOf(entry))

    fun readFolder(key: String): FolderEntry? = try {
        val path = file(key).toPath()
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) in 1..65536L)
        val lines = file(key).readText(Charsets.UTF_8).split('\n')
        require(lines.size == 9 && lines[0] == FOLDER && lines.last().isEmpty())
        FolderEntry(decode(lines[2]), decode(lines[3]), LocalExclusiveRename.Folder(lines[4].toLong(), lines[5].toLong()),
            LocalExclusiveRename.Folder(lines[6].toLong(), lines[7].toLong()),
            requireNotNull(TorrentIdentity.decode(lines[1])).also { require(it.legacyLocator() == key) })
            .takeIf { it.from != it.to }
    } catch (_: Exception) { null }

    fun writeFolder(key: String, entry: FolderEntry): Boolean =
        entry.owner.legacyLocator() == key && save(key, 65536L, listOf(FOLDER, entry.owner.encode(), encode(entry.from),
            encode(entry.to), entry.folder.device.toString(), entry.folder.inode.toString(),
            entry.parent.device.toString(), entry.parent.inode.toString())) { readFolder(key) == entry }

    /** One intent for all [entries]: they are later settled together, forward or back. */
    fun write(key: String, entries: List<Entry>): Boolean {
        val owner = entries.firstOrNull()?.owner
        if (entries.isEmpty() || entries.size > MAX_FILES || entries.any { it.owner != owner } ||
            entries.size > 1 && owner == null || owner != null && owner.legacyLocator() != key) return false
        val files = entries.flatMap { entry ->
            val backing = entry.identity.backing
            listOf(entry.index.toString(), encode(entry.from), encode(entry.to), backing.device.toString(),
                backing.inode.toString(), backing.size.toString(), entry.identity.modified.toString(),
                entry.folder.device.toString(), entry.folder.inode.toString())
        }
        val fields = if (entries.size > 1) listOf(SEVERAL, requireNotNull(owner).encode(), entries.size.toString()) + files
            else listOf(if (owner == null) LEGACY else VERSION) + files + listOfNotNull(owner?.encode())
        return save(key, if (entries.size > 1) MAX_BYTES else 65536L, fields) { readAll(key) == entries }
    }

    private fun save(key: String, limit: Long, fields: List<String>, confirmed: () -> Boolean): Boolean {
        if (!KEY.matches(key) || present(key)) return false
        val target = file(key)
        return try {
            directory.mkdirs()
            val bytes = ByteBuffer.wrap(fields.joinToString("\n", postfix = "\n").encodeToByteArray())
            require(bytes.remaining() <= limit)
            // Never truncate a bystander or replace an existing intent. A torn
            // write remains unresolved and cannot authorize a physical rename.
            FileChannel.open(target.toPath(), StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW,
                LinkOption.NOFOLLOW_LINKS).use { out ->
                while (bytes.hasRemaining()) out.write(bytes)
                out.force(true)
            }
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
            FileChannel.open(directory.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) }
            confirmed()
        } catch (_: Exception) { false }
    }

    fun delete(key: String): Boolean = try {
        Files.deleteIfExists(file(key).toPath())
        syncDirectory()
        true
    } catch (_: Exception) { false }

    private fun syncDirectory() {
        try { FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) } } catch (_: Exception) { }
    }

    private fun file(key: String): File {
        require(KEY.matches(key))
        return File(directory, "$key.rename")
    }

    companion object {
        /** Files one rename may cover. */
        const val MAX_FILES = 64
        private const val MAX_BYTES = 1L shl 20
        private const val FIELDS = 9
        private const val SEVERAL = "chunks-file-rename-v5"
        private const val FOLDER = "chunks-folder-rename-v1"
        private const val LEGACY = "chunks-file-rename-v3"
        private const val VERSION = "chunks-file-rename-v4"
        private val KEY = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
        private fun encode(value: String) = Base64.getUrlEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
        private fun decode(value: String) = String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)
    }
}
