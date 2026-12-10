package io.github.gamesbyian.chunks.engine

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Base64

/**
 * Durable intent for one in-flight Local file rename, kept in app-private engine state.
 *
 * Written before the physical rename and removed only after the saved snapshot and the
 * file name agree. It carries the file's exact identity (device, inode, length, modification
 * time), its folder's identity and the quarantine folder name, so recovery acts only on that
 * exact file in that exact folder. On the next admission of the same transfer, the saved
 * snapshot decides which name is correct and [LocalExclusiveRename.settle] leaves the file
 * there; anything ambiguous keeps the journal, changes nothing and refuses Start.
 */
internal class LocalRenameJournal(private val directory: File) {
    data class Entry(
        val index: Int, val from: String, val to: String,
        val identity: LocalExclusiveRename.Identity,
        val folder: LocalExclusiveRename.Folder,
        val quarantine: String
    )

    fun present(key: String): Boolean = file(key).exists()

    fun read(key: String): Entry? = try {
        val lines = file(key).readText(Charsets.UTF_8).split('\n')
        require(lines.size == 12 && lines[0] == VERSION && lines[11].isEmpty())
        Entry(lines[1].toInt(), decode(lines[2]), decode(lines[3]),
            LocalExclusiveRename.Identity(
                LocalBackingIdentity(lines[4].toLong(), lines[5].toLong(), lines[6].toLong()), lines[7].toLong()),
            LocalExclusiveRename.Folder(lines[8].toLong(), lines[9].toLong()),
            decode(lines[10]))
            .takeIf { it.index >= 0 && it.identity.backing.size >= 0 && it.from != it.to && it.quarantine.isNotEmpty() }
    } catch (_: Exception) { null }

    /** False when the intent cannot be made durable or another intent is pending. */
    fun write(key: String, entry: Entry): Boolean {
        if (!KEY.matches(key) || present(key)) return false
        val target = file(key)
        val staged = File(directory, "$key.tmp")
        return try {
            directory.mkdirs()
            staged.delete()
            FileOutputStream(staged).use { out ->
                val backing = entry.identity.backing
                out.write(listOf(VERSION, entry.index.toString(), encode(entry.from), encode(entry.to),
                    backing.device.toString(), backing.inode.toString(), backing.size.toString(),
                    entry.identity.modified.toString(), entry.folder.device.toString(), entry.folder.inode.toString(),
                    encode(entry.quarantine), "").joinToString("\n").toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            syncDirectory()
            read(key) == entry
        } catch (_: Exception) {
            staged.delete()
            false
        }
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
        const val VERSION = "chunks-file-rename-v2"
        val KEY = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
        fun encode(value: String) = Base64.getUrlEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
        fun decode(value: String) = String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)
    }
}
