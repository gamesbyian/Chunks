package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.storage.PrivateStateFileReader

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.Base64
import io.github.gamesbyian.chunks.l10n.tr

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

    sealed interface Intent {
        val owner: TorrentIdentity?
    }

    data class FileEntries(val entries: List<Entry>, override val owner: TorrentIdentity?) : Intent

    /** The intent of one folder rename: the folder's own identity and that of the folder holding it. */
    data class FolderEntry(
        val from: String, val to: String, val folder: LocalExclusiveRename.Folder,
        val parent: LocalExclusiveRename.Folder, override val owner: TorrentIdentity
    ) : Intent

    fun present(key: String): Boolean = !Files.notExists(file(key).toPath(), LinkOption.NOFOLLOW_LINKS)

    /** Read one complete intent, or null when it is absent or unreadable. */
    fun read(key: String): Intent? = try {
        val bytes = PrivateStateFileReader.read(file(key), MAX_BYTES.toLong())
            ?: throw java.io.IOException(tr("engine.local_rename_journal.rename_intent_is_not_readable", "Rename intent is not readable"))
        require(bytes.last() == '\n'.code.toByte())
        val lines = bytes.toString(Charsets.UTF_8).split('\n')
        val version = lines.first()
        require(version == SEVERAL || bytes.size <= SINGLE_BYTES)
        when (version) {
            LEGACY, VERSION -> {
                require(lines.size == if (version == LEGACY) 11 else 12)
                val owner = if (version == LEGACY) null else decodeOwner(key, lines[10])
                FileEntries(listOf(decodeEntry(lines, 1, owner)), owner)
            }
            SEVERAL -> {
                val owner = decodeOwner(key, lines[1])
                val count = lines[2].toInt()
                require(count in 2..MAX_FILES && lines.size == 4 + count * FIELDS)
                val entries = List(count) { decodeEntry(lines, 3 + it * FIELDS, owner) }
                require(entries.distinctBy { it.index }.size == count)
                FileEntries(entries, owner)
            }
            FOLDER -> {
                require(lines.size == 9)
                FolderEntry(decode(lines[2]), decode(lines[3]),
                    LocalExclusiveRename.Folder(lines[4].toLong(), lines[5].toLong()),
                    LocalExclusiveRename.Folder(lines[6].toLong(), lines[7].toLong()), decodeOwner(key, lines[1]))
                    .also { require(it.from != it.to) }
            }
            else -> null
        }
    } catch (_: Exception) { null }

    private fun decodeEntry(lines: List<String>, start: Int, owner: TorrentIdentity?): Entry =
        Entry(lines[start].toInt(), decode(lines[start + 1]), decode(lines[start + 2]),
            LocalExclusiveRename.Identity(LocalBackingIdentity(lines[start + 3].toLong(), lines[start + 4].toLong(),
                lines[start + 5].toLong()), lines[start + 6].toLong()),
            LocalExclusiveRename.Folder(lines[start + 7].toLong(), lines[start + 8].toLong()), owner)
            .also { require(it.index >= 0 && it.identity.backing.size >= 0 && it.from != it.to) }

    private fun decodeOwner(key: String, value: String): TorrentIdentity =
        requireNotNull(TorrentIdentity.decode(value)).also { require(it.legacyLocator() == key) }

    fun write(key: String, entry: Entry): Boolean = write(key, listOf(entry))

    fun writeFolder(key: String, entry: FolderEntry): Boolean =
        entry.owner.legacyLocator() == key && save(key, SINGLE_BYTES, listOf(FOLDER, entry.owner.encode(), encode(entry.from),
            encode(entry.to), entry.folder.device.toString(), entry.folder.inode.toString(),
            entry.parent.device.toString(), entry.parent.inode.toString())) { read(key) == entry }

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
        return save(key, if (entries.size > 1) MAX_BYTES else SINGLE_BYTES, fields) {
            read(key) == FileEntries(entries, owner)
        }
    }

    private fun save(key: String, limit: Int, fields: List<String>, confirmed: () -> Boolean): Boolean {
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
        private const val SINGLE_BYTES = 65_536
        private const val MAX_BYTES = 1 shl 20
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
