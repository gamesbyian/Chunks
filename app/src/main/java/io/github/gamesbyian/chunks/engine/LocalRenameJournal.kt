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
 * Durable intent for one in-flight Local file rename, kept in app-private engine state.
 *
 * Written before the physical rename and removed only after the saved snapshot and the
 * file name agree. It carries the file's exact identity (device, inode, length, modification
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

    fun present(key: String): Boolean = !Files.notExists(file(key).toPath(), LinkOption.NOFOLLOW_LINKS)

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
    fun write(key: String, entry: Entry): Boolean {
        if (!KEY.matches(key) || present(key)) return false
        val target = file(key)
        if (entry.owner != null && entry.owner.legacyLocator() != key) return false
        return try {
            directory.mkdirs()
            val backing = entry.identity.backing
            val fields = listOf(if (entry.owner == null) LEGACY else VERSION, entry.index.toString(),
                encode(entry.from), encode(entry.to), backing.device.toString(), backing.inode.toString(),
                backing.size.toString(), entry.identity.modified.toString(), entry.folder.device.toString(),
                entry.folder.inode.toString()) + listOfNotNull(entry.owner?.encode())
            val bytes = ByteBuffer.wrap(fields.joinToString("\n", postfix = "\n").encodeToByteArray())
            require(bytes.remaining() <= 65536)
            // Never truncate a bystander or replace an existing intent. A torn
            // write remains unresolved and cannot authorize a physical rename.
            FileChannel.open(target.toPath(), StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW,
                LinkOption.NOFOLLOW_LINKS).use { out ->
                while (bytes.hasRemaining()) out.write(bytes)
                out.force(true)
            }
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
            FileChannel.open(directory.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) }
            read(key) == entry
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

    private companion object {
        const val LEGACY = "chunks-file-rename-v3"
        const val VERSION = "chunks-file-rename-v4"
        val KEY = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
        fun encode(value: String) = Base64.getUrlEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
        fun decode(value: String) = String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)
    }
}
