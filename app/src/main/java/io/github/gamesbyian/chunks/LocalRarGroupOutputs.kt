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

    fun read(context: Context, groupId: String): List<String>? {
        if (!ID.matches(groupId)) return null
        val lines = ExclusiveFsyncJournal.readCompleteLines(root(context).resolve("$groupId.log")) ?: return null
        if (lines.size < 3 || lines.first() != HEADER || lines.last() != COMPLETE) return null
        val members = lines.subList(1, lines.size - 1)
        return members.takeIf { list -> list.all { ID.matches(it) && it != groupId } && list.toSet().size == list.size }
    }

    /** True when the same exact record exists afterwards. Never rewrites or deletes a record. */
    fun record(context: Context, groupId: String, members: List<String>): Boolean {
        if (!ID.matches(groupId) || members.isEmpty() || members.size > LocalArchiveOutputManifest.MAX_MEMBERS ||
            members.any { !ID.matches(it) || it == groupId } || members.toSet().size != members.size) return false
        val directory = root(context)
        val path = directory.resolve("$groupId.log")
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createDirectories(directory)
                ExclusiveFsyncJournal.create(directory, groupId).use { journal ->
                    journal.append(HEADER)
                    members.forEach(journal::append)
                    journal.append(COMPLETE)
                }
            } catch (_: Exception) { /* Reread below decides. */ }
        }
        return read(context, groupId) == members
    }
}
