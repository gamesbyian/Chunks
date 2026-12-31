package io.github.gamesbyian.chunks.engine

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import io.github.gamesbyian.chunks.l10n.tr

/** In-memory consent only. Never put filenames, file keys or the review in the command journal. */
internal sealed interface LocalQueueDeletion {
    class Blocked(val reason: String) : LocalQueueDeletion

    data class Entry(val path: String, val bytes: Long, private val identity: Any) {
        override fun toString() = "Reviewed file (redacted)"
    }

    data class Scope(val files: List<Entry>, val bytes: Long,
                     val owner: io.github.gamesbyian.chunks.model.TorrentIdentity? = null,
                     val registration: String? = null) : LocalQueueDeletion {
        override fun toString() = "Reviewed deletion (redacted)"
    }

    companion object {
        /** Called after the engine's ownership, hard-link, rebind and competing-job survey. */
        fun capture(targets: List<File>): LocalQueueDeletion {
            val unavailable = Blocked(tr("engine.local_queue_deletion.cannot_confirm_file_sizes_and_stable_file",
                "Cannot confirm file sizes and stable file identities for this transfer."))
            if (targets.isEmpty()) return unavailable
            return try {
                val unique = hashSetOf<Any>()
                var total = 0L
                val files = targets.map { file ->
                    val path = file.absolutePath
                    if (path.any { it.isISOControl() || it.category == CharCategory.FORMAT ||
                            it.category == CharCategory.LINE_SEPARATOR || it.category == CharCategory.PARAGRAPH_SEPARATOR })
                        return Blocked(tr("engine.local_queue_deletion.a_filename_cannot_be_displayed_safely_for",
                            "A filename cannot be displayed safely for permanent deletion."))
                    val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    val identity = attrs.fileKey() ?: return unavailable
                    if (!attrs.isRegularFile || attrs.size() < 0 || !unique.add(identity)) return unavailable
                    total = Math.addExact(total, attrs.size())
                    Entry(path, attrs.size(), identity)
                }
                Scope(files, total)
            } catch (_: Exception) { unavailable }
        }
    }
}
