package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * O217: the exact file choices a transfer had before it entered share mode, written durably
 * before the native flag changes, so Exit can restore them after any interruption. One file per
 * Local locator: full identity, Place and every native file priority. App-private state only.
 */
internal class LocalShareModeRecords(private val directory: File) {
    /** [added]: libtorrent's added time, kept in resume data; it binds the record to one registration. */
    data class Record(val identity: TorrentIdentity, val place: String, val priorities: List<Int>, val added: Long)

    private val locator = Regex("[0-9a-f]{40}")

    private fun file(key: String): File {
        require(locator.matches(key))
        return File(directory, "$key.share")
    }

    fun keys(): Set<String> = directory.listFiles()?.mapNotNull { f ->
        f.name.removeSuffix(".share").takeIf { f.name.endsWith(".share") && locator.matches(it) }
    }?.toSet() ?: emptySet()

    fun read(key: String): Record? = try { parse(key) } catch (_: Exception) { null }

    private fun parse(key: String): Record? {
        val lines = file(key).takeIf { it.isFile }?.readLines(Charsets.UTF_8) ?: return null
        if (lines.size != 5 || lines[0] != HEADER) return null
        val parts = lines[1].split(':')
        if (parts.size != 3 || parts[0] != "1") return null
        val identity = TorrentIdentity(parts[1].ifEmpty { null }, parts[2].ifEmpty { null })
        val priorities = if (lines[3].isEmpty()) emptyList() else lines[3].split(',').map { it.toInt() }
        return if (priorities.isEmpty() || priorities.any { it !in 0..7 } || identity.legacyLocator() != key) null
        else Record(identity, lines[2], priorities, lines[4].toLong().takeIf { it > 0 } ?: return null)
    }

    /** Exclusive temporary file, fsync, atomic rename and directory fsync; true only once durable. */
    fun write(key: String, record: Record): Boolean = try {
        require(record.identity.legacyLocator() == key && '\n' !in record.place && record.priorities.isNotEmpty())
        if (!directory.isDirectory && !directory.mkdirs()) false else {
            val temp = File(directory, "$key.share.tmp")
            temp.delete()
            val text = listOf(HEADER, record.identity.encode(), record.place, record.priorities.joinToString(","), record.added.toString())
                .joinToString("\n")
            FileChannel.open(temp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                channel.write(java.nio.ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)))
                channel.force(true)
            }
            Files.move(temp.toPath(), file(key).toPath(), StandardCopyOption.ATOMIC_MOVE)
            syncDirectory()
            read(key) == record
        }
    } catch (_: Exception) { false }

    fun delete(key: String): Boolean = try {
        Files.deleteIfExists(file(key).toPath())
        syncDirectory()
        !file(key).exists()
    } catch (_: Exception) { false }

    private fun syncDirectory() {
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    private companion object { const val HEADER = "chunks-share-mode-2" }
}
