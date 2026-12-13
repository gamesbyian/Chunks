package io.github.gamesbyian.chunks.storage

import java.io.Closeable
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** One explicit replacement per original publication. Never reopen a path for a write or replay an intent. */
internal object OwnedReplacement {
    const val LIMIT = 8 * 1024 * 1024
    private val id = Regex("[a-f0-9]{32}")
    private val digest = Regex("[a-f0-9]{64}")
    internal fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    data class Item(
        val operation: String, val name: String, val mime: String, val size: Long,
        val sha: String, val row: Long, val device: Long, val inode: Long, val modified: Long
    ) {
        fun valid() = id.matches(operation) && digest.matches(sha) && row > 0 && inode > 0 &&
            size in 1L..LIMIT.toLong() && name.isNotBlank() && mime.isNotBlank()
    }

    data class Review(val source: Item, val target: Item, val grow: Boolean = false) {
        fun valid() = source.valid() && target.valid() && source.operation != target.operation &&
            source.row != target.row && source.name != target.name && source.sha != target.sha &&
            (source.device != target.device || source.inode != target.inode) &&
            (if (grow) source.size > target.size else source.size == target.size) && source.mime == target.mime &&
            source.name.substringAfterLast('.') == target.name.substringAfterLast('.')

        fun intent() = listOf(if (grow) "REPLACE2" else "REPLACE1", source.operation, target.operation, source.row, target.row,
            target.size, source.sha, target.sha, target.device, target.inode).joinToString(" ") +
            if (grow) " ${source.size}" else ""
    }

    enum class Result(val label: String) {
        BLOCKED("Replacement refused. Nothing was written by this attempt."),
        UNKNOWN("Replacement unconfirmed. The target may be incomplete. Check it again. Chunks will not retry."),
        VERIFIED("The replacement was independently verified. The source copy was kept."),
        ORIGINAL("The original bytes still match. No replacement was repeated."),
        MATCH("The current file matches the requested replacement. No write was repeated.")
    }

    /** Adapter owns the exact non-truncating descriptor for its entire lifetime. */
    interface Pinned : Closeable {
        fun unchanged(): Boolean
        fun write(offset: Int, bytes: ByteArray, count: Int): Int
        fun sync()
    }

    fun unused(root: Path, key: String): Boolean = id.matches(key) &&
        (Files.notExists(root, NOFOLLOW_LINKS) || Files.isDirectory(root, NOFOLLOW_LINKS) &&
            Files.notExists(root.resolve("$key.log"), NOFOLLOW_LINKS))

    fun execute(root: Path, review: Review, stage: () -> ByteArray?, open: () -> Pinned?,
                allowed: () -> Boolean, readBack: () -> Boolean): Result {
        var attempted = false
        return try {
            val (source, target) = review
            if (!review.valid() || !unused(root, target.operation) || !allowed()) return Result.BLOCKED
            val bytes = stage() ?: return Result.BLOCKED
            if (bytes.size.toLong() != source.size || hash(bytes) != source.sha) return Result.BLOCKED
            val writer = open() ?: return Result.BLOCKED
            writer.use {
                if (!it.unchanged() || !allowed()) return Result.BLOCKED
                try { Files.createDirectory(root) } catch (_: FileAlreadyExistsException) {}
                FileChannel.open(root.parent, StandardOpenOption.READ).use { parent -> parent.force(true) }
                ExclusiveFsyncJournal.create(root, target.operation).use { journal ->
                    journal.append(review.intent())
                    if (!it.unchanged() || !allowed()) return Result.BLOCKED
                    attempted = true
                    var offset = 0
                    while (offset < bytes.size) {
                        val count = minOf(32 * 1024, bytes.size - offset)
                        val written = it.write(offset, bytes, count)
                        check(written in 1..count)
                        offset += written
                    }
                    it.sync()
                    journal.append("SYNCED")
                }
            }
            if (readBack()) Result.VERIFIED else Result.UNKNOWN
        } catch (_: Exception) { if (attempted) Result.UNKNOWN else Result.BLOCKED }
    }

    /** Independent readback only. No journal data is ever passed to an open-for-write operation. */
    fun inspect(root: Path, target: String, read: (Long, Long, Long, Long, Long) -> Pair<Long, String>?): Result? {
        if (!id.matches(target) || unused(root, target)) return null
        return try {
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return Result.UNKNOWN
            val lines = ExclusiveFsyncJournal.readCompleteLines(root.resolve("$target.log")) ?: return Result.UNKNOWN
            if (lines.size !in 1..2 || lines.size == 2 && lines[1] != "SYNCED") return Result.UNKNOWN
            val f = lines.first().split(' ')
            val growth = f.size == 11 && f[0] == "REPLACE2"
            require((growth || f.size == 10 && f[0] == "REPLACE1") && id.matches(f[1]) && f[1] != target && f[2] == target)
            val row = f[4].toLong()
            val size = f[5].toLong()
            require(f[3].toLong() > 0 && row > 0 && row != f[3].toLong() && size in 1L..LIMIT.toLong())
            require(digest.matches(f[6]) && digest.matches(f[7]) && f[6] != f[7])
            val finalSize = if (growth) f[10].toLong().also { require(it in (size + 1)..LIMIT.toLong()) } else size
            when (read(row, size, finalSize, f[8].toLong(), f[9].toLong())) {
                finalSize to f[6] -> Result.MATCH
                size to f[7] -> Result.ORIGINAL
                else -> Result.UNKNOWN
            }
        } catch (_: Exception) { Result.UNKNOWN }
    }
}
