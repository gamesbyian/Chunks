package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * App-private record that one exact RAR group (its whole-volume operation ID) was extracted
 * as every member of its verified manifest, each under its own publication operation ID.
 * Written once, only after every member reads back VERIFIED_PUBLISHED. It is not proof by
 * itself: cleanup re-derives the group ID from freshly hashed volumes and re-assesses each
 * member publication before any volume becomes eligible.
 */
internal object LocalRarGroupOutputs {
    private const val DIRECTORY = "rar-group-outputs"
    private const val HEADER = "rar-group-outputs-v1"
    private const val COMPLETE = "complete"
    private val ID = Regex("[0-9a-f]{32}")

    private fun root(context: Context): Path = context.filesDir.toPath().resolve(DIRECTORY)

    private const val SLOTS = 4
    /** RAR manifests hold up to 32 members; a ZIP up to 1,000. */
    const val MAX_RECORDED = 1_000

    /** A torn record (process death mid-write) is never rewritten or deleted; a later slot replaces it. */
    private fun slots(groupId: String): List<String> = listOf(groupId) + (1 until SLOTS).map { slot ->
        java.security.MessageDigest.getInstance("SHA-256").digest("$HEADER:$groupId:$slot".toByteArray())
            .take(16).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun readSlot(context: Context, groupId: String, slot: String): List<String>? {
        val lines = ExclusiveFsyncJournal.readCompleteLines(root(context).resolve("$slot.log")) ?: return null
        if (lines.size < 4 || lines[0] != HEADER || lines[1] != groupId || lines.last() != COMPLETE) return null
        val members = lines.subList(2, lines.size - 1)
        return members.takeIf { list -> list.all { ID.matches(it) && it != groupId } && list.toSet().size == list.size }
    }

    fun read(context: Context, groupId: String): List<String>? {
        if (!ID.matches(groupId)) return null
        return slots(groupId).firstNotNullOfOrNull { readSlot(context, groupId, it) }
    }

    /** True when the same exact record exists afterwards. Never rewrites or deletes a record. */
    fun record(context: Context, groupId: String, members: List<String>): Boolean {
        if (!ID.matches(groupId) || members.isEmpty() || members.size > MAX_RECORDED ||
            members.any { !ID.matches(it) || it == groupId } || members.toSet().size != members.size) return false
        if (read(context, groupId) == null) {
            val directory = root(context)
            val free = slots(groupId).firstOrNull { !Files.exists(directory.resolve("$it.log"), LinkOption.NOFOLLOW_LINKS) }
            if (free != null) try {
                Files.createDirectories(directory)
                ExclusiveFsyncJournal.create(directory, free).use { journal ->
                    journal.append(HEADER)
                    journal.append(groupId)
                    members.forEach(journal::append)
                    journal.append(COMPLETE)
                }
            } catch (_: Exception) { /* Reread below decides. */ }
        }
        return read(context, groupId) == members
    }
}
