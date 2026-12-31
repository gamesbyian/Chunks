package io.github.gamesbyian.chunks.storage

import java.io.Closeable
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/** One explicit replacement per original publication. Never reopen a path for a write or replay an intent. */
internal object OwnedReplacement {
    const val LIMIT = 8 * 1024 * 1024
    private val id = Regex("[a-f0-9]{32}")
    private val digest = Regex("[a-f0-9]{64}")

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

        fun intent(): String {
            val body = listOf("REPLACE3", source.operation, target.operation, source.row, target.row,
                target.size, source.sha, target.sha, target.device, target.inode, source.size,
                source.device, source.inode).joinToString(" ")
            return "$body ${sha256(body.toByteArray())}"
        }
    }

    class Intent(
        val row: Long, val size: Long, val finalSize: Long, val device: Long, val inode: Long,
        val oldDigest: String, val newDigest: String, val sourceOperation: String, val sourceRow: Long,
        val sourceDevice: Long?, val sourceInode: Long?
    )

    enum class Result(private val labelMessage: Message) {
        BLOCKED(message("storage.owned_replacement.replacement_refused_nothing_was_written_by_this",
            "Replacement refused. Nothing was written by this attempt.")),
        UNKNOWN(message("storage.owned_replacement.replacement_unconfirmed_the_target_may_be_incomplete",
            "Replacement unconfirmed. The target may be incomplete. Check it again. Chunks will not retry.")),
        VERIFIED(message("storage.owned_replacement.the_replacement_was_independently_verified_the_source",
            "The replacement was independently verified. The source copy was kept.")),
        ORIGINAL(message("storage.owned_replacement.the_original_bytes_still_match_no_replacement",
            "The original bytes still match. No replacement was repeated.")),
        PREFIX(message("storage.owned_replacement.the_target_matches_only_the_beginning_of",
            "The target matches only the beginning of the verified source. It is incomplete. No write was repeated.")),
        MATCH(message("storage.owned_replacement.the_current_file_matches_the_requested_replacement",
            "The current file matches the requested replacement. No write was repeated."));
        val label: String get() = labelMessage.text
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
            if (bytes.size.toLong() != source.size || sha256(bytes) != source.sha) return Result.BLOCKED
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
    fun inspect(
        root: Path, target: String, source: (Intent) -> ByteArray? = { null },
        read: (Intent) -> Pair<Long, String>?
    ): Result? {
        if (!id.matches(target) || unused(root, target)) return null
        return try {
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return Result.UNKNOWN
            val lines = ExclusiveFsyncJournal.readCompleteLines(root.resolve("$target.log")) ?: return Result.UNKNOWN
            if (lines.size !in 1..2 || lines.size == 2 && lines[1] != "SYNCED") return Result.UNKNOWN
            val f = lines.first().split(' ')
            val checked = f.size == 14 && f[0] == "REPLACE3"
            val growth = f.size == 11 && f[0] == "REPLACE2"
            require(checked || growth || f.size == 10 && f[0] == "REPLACE1")
            if (checked) require(sha256(lines.first().substringBeforeLast(' ').toByteArray()) == f[13])
            require(id.matches(f[1]) && f[1] != target && f[2] == target)
            val row = f[4].toLong()
            val size = f[5].toLong()
            require(f[3].toLong() > 0 && row > 0 && row != f[3].toLong() && size in 1L..LIMIT.toLong())
            require(digest.matches(f[6]) && digest.matches(f[7]) && f[6] != f[7])
            val finalSize = if (checked || growth) f[10].toLong() else size
            require(finalSize in size..LIMIT.toLong() && (!growth || finalSize > size))
            val intent = Intent(row, size, finalSize, f[8].toLong(), f[9].toLong(), f[7], f[6], f[1], f[3].toLong(),
                if (checked) f[11].toLong() else null, if (checked) f[12].toLong() else null)
            require(intent.inode > 0 && (!checked || requireNotNull(intent.sourceInode) > 0 &&
                (intent.sourceDevice != intent.device || intent.sourceInode != intent.inode)))
            val observed = read(intent) ?: return Result.UNKNOWN
            when {
                observed == (finalSize to intent.newDigest) -> Result.MATCH
                observed == (size to intent.oldDigest) -> Result.ORIGINAL
                checked && observed.first > size && observed.first < finalSize -> {
                    val original = source(intent) ?: return Result.UNKNOWN
                    if (original.size.toLong() == finalSize && sha256(original) == intent.newDigest &&
                        sha256(original, observed.first.toInt()) == observed.second && read(intent) == observed)
                        Result.PREFIX else Result.UNKNOWN
                }
                else -> Result.UNKNOWN
            }
        } catch (_: Exception) { Result.UNKNOWN }
    }
}
