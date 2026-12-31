package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.storage.PrivateStateFileReader

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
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

    /** An inaccessible directory cannot prove the absence of an interrupted transition. */
    fun present(key: String): Boolean = try {
        val parent = directory.toPath()
        !Files.notExists(parent, NOFOLLOW_LINKS) &&
            (!Files.isDirectory(parent, NOFOLLOW_LINKS) || !Files.notExists(file(key).toPath(), NOFOLLOW_LINKS))
    } catch (_: Exception) { true }

    fun read(key: String): Record? = try { parse(key) } catch (_: Exception) { null }

    private fun parse(key: String): Record? {
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return null
        val target = file(key)
        val path = target.toPath()
        val pin = LocalExclusiveRename.observe(path)?.takeIf { it.links == 1 && it.identity.backing.size in 1L..MAX_BYTES }
            ?: return null
        val bytes = PrivateStateFileReader.read(target, MAX_BYTES) ?: return null
        if (bytes.size.toLong() != pin.identity.backing.size || LocalExclusiveRename.observe(path) != pin) return null
        val lines = bytes.decodeToString(throwOnInvalidSequence = true).split('\n')
        when (lines.first()) {
            LEGACY -> if (lines.size != 5) return null
            HEADER -> if (lines.size != 6 || checksum(lines.take(5).joinToString("\n")) != lines.last()) return null
            else -> return null
        }
        if (!File(lines[2]).isAbsolute || '\r' in lines[2]) return null
        val parts = lines[1].split(':')
        if (parts.size != 3 || parts[0] != "1") return null
        val identity = TorrentIdentity(parts[1].ifEmpty { null }, parts[2].ifEmpty { null })
        val priorities = if (lines[3].isEmpty()) emptyList() else lines[3].split(',').map { it.toInt() }
        return if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(priorities.size) || priorities.any { it !in 0..7 } || identity.legacyLocator() != key) null
        else Record(identity, lines[2], priorities, lines[4].toLong().takeIf { it > 0 } ?: return null)
    }

    private fun checksum(body: String) =
        MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).toHexString()

    /** A torn write holds the job. Never overwrite an unknown or earlier registration. */
    fun write(key: String, record: Record): Boolean {
        try {
            if (record.identity.legacyLocator() != key || record.added <= 0 || !File(record.place).isAbsolute ||
                record.place.any { it == '\n' || it == '\r' } ||
                !LocalPayloadCollisionSurvey.supportsNativeFileCount(record.priorities.size) ||
                record.priorities.any { it !in 0..7 }) return false
            val body = listOf(HEADER, record.identity.encode(), record.place, record.priorities.joinToString(","), record.added.toString())
                .joinToString("\n")
            val bytes = java.nio.ByteBuffer.wrap("$body\n${checksum(body)}".toByteArray())
            if (bytes.remaining().toLong() > MAX_BYTES) return false
            val parent = directory.toPath()
            if (Files.notExists(parent, NOFOLLOW_LINKS)) Files.createDirectory(parent)
            if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) return false
            LocalResumeEventStore.syncParent(requireNotNull(directory.parentFile))
            val path = file(key).toPath()
            if (!Files.notExists(path, NOFOLLOW_LINKS)) {
                val pin = LocalExclusiveRename.observe(path)?.takeIf { it.links == 1 } ?: return false
                val prior = read(key) ?: return false
                if (prior.added == record.added) return false
                val folder = LocalExclusiveRename.folder(parent) ?: return false
                if (LocalExclusiveRename.rename(parent, folder, path.fileName.toString(),
                        "$key.${prior.added}.prior", pin.identity) != LocalExclusiveRename.Result.Renamed) return false
                LocalResumeEventStore.syncParent(directory)
            }
            FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
                while (bytes.hasRemaining()) if (channel.write(bytes) <= 0) return false
                channel.force(true)
            }
            LocalResumeEventStore.syncParent(directory)
            return read(key) == record
        } catch (_: Exception) { return false }
    }

    fun delete(key: String, expected: Record): Boolean = try {
        if (read(key) != expected) false else {
            Files.delete(file(key).toPath())
            LocalResumeEventStore.syncParent(directory)
            Files.notExists(file(key).toPath(), NOFOLLOW_LINKS)
        }
    } catch (_: Exception) { false }

    private companion object {
        const val LEGACY = "chunks-share-mode-2"
        const val HEADER = "chunks-share-mode-3"
        const val MAX_BYTES = 256L * 1024
    }
}
