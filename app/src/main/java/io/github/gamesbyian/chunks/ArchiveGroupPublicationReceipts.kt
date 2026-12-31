package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest

/**
 * App-private receipt lists for a whole archive or a completed automatic subset.
 * Only a whole-group ID can support source cleanup. Cleanup re-derives that ID from freshly
 * verified volumes and rechecks every listed publication before admitting any removal.
 */
internal object ArchiveGroupPublicationReceipts {
    // Preserve the existing on-disk names for all archive formats.
    private const val DIRECTORY = "rar-group-outputs"
    private const val HEADER = "rar-group-outputs-v1"
    private const val COMPLETE = "complete"
    private val ID = Regex("[0-9a-f]{32}")

    private fun root(context: Context): Path = context.filesDir.toPath().resolve(DIRECTORY)

    private const val SLOTS = 4
    /** The most files any reviewed archive holds. */
    const val MAX_RECORDED = 1_000

    /** The completed automatic subset is stored separately from the full archive. */
    fun automaticSubsetId(groupId: String): String = receiptId("rar-automatic-subset-v1:$groupId")

    private fun receiptId(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).toHexString(0, 16)

    /** A torn record is never rewritten or deleted. Derive alternate names only when needed. */
    private fun slots(groupId: String): Sequence<String> = sequence {
        yield(groupId)
        for (slot in 1 until SLOTS) yield(receiptId("$HEADER:$groupId:$slot"))
    }

    private fun readSlot(directory: Path, groupId: String, slot: String): List<String>? {
        val lines = ExclusiveFsyncJournal.readCompleteLines(directory.resolve("$slot.log")) ?: return null
        if (lines.size !in 4..(MAX_RECORDED + 3) || lines[0] != HEADER || lines[1] != groupId || lines.last() != COMPLETE) return null
        val members = lines.subList(2, lines.size - 1)
        return members.takeIf { list -> list.all { ID.matches(it) && it != groupId } && list.toSet().size == list.size }
    }

    fun read(context: Context, groupId: String): List<String>? {
        if (!ID.matches(groupId)) return null
        return read(root(context), groupId)
    }

    private fun read(directory: Path, groupId: String): List<String>? =
        slots(groupId).firstNotNullOfOrNull { readSlot(directory, groupId, it) }

    /** Reuse readback from this save and verify the remaining rows before recording the complete roster. */
    fun recordVerified(
        context: Context, groupId: String, members: List<String>, verified: Set<String>, cancelled: () -> Boolean
    ): Boolean {
        for (id in members) {
            if (cancelled()) return false
            if (id !in verified && OwnedMediaStorePublicationJournal.assess(context, id, cancelled).publishedEvidence == null)
                return false
        }
        return !cancelled() && record(context, groupId, members)
    }

    /** True when the same exact record exists afterwards. Never rewrites or deletes a record. */
    fun record(context: Context, groupId: String, members: List<String>): Boolean {
        if (!ID.matches(groupId) || members.isEmpty() || members.size > MAX_RECORDED ||
            members.any { !ID.matches(it) || it == groupId } || members.toSet().size != members.size) return false
        val directory = root(context)
        val existing = read(directory, groupId)
        if (existing == null) {
            val free = slots(groupId).firstOrNull { !Files.exists(directory.resolve("$it.log"), LinkOption.NOFOLLOW_LINKS) }
            if (free != null) try {
                Files.createDirectories(directory)
                ExclusiveFsyncJournal.create(directory, free).use { journal ->
                    journal.appendSnapshot(buildList {
                        add(HEADER)
                        add(groupId)
                        addAll(members)
                        add(COMPLETE)
                    })
                }
            } catch (_: Exception) { /* Reread below decides. */ }
        }
        return (existing ?: read(directory, groupId)) == members
    }
}
