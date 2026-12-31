package io.github.gamesbyian.chunks.rpc

import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One new name for a file ([index]) or a folder (null) of a transfer. Both paths are the client's own, relative to
 * the transfer's download folder, and only the last part differs: a rename never moves a file to another folder.
 */
internal data class ClientRename(val index: Int?, val from: String, val to: String) {
    val name: String get() = to.substringAfterLast('/')

    fun applied(files: List<ClientFile>): List<ClientFile> = files.map { file ->
        if (covers(file)) file.copy(path = to + file.path.removePrefix(from)) else file
    }

    fun covers(file: ClientFile): Boolean =
        if (index != null) file.index == index && file.path == from else file.path.startsWith("$from/")

    companion object {
        const val MAX_CHANGES = 100

        fun named(index: Int?, from: String, name: String): ClientRename =
            ClientRename(index, from, from.dropLast(from.substringAfterLast('/').length) + name)

        /** Why [name] cannot replace the last part of a path, or null. */
        fun nameProblem(name: String, current: String): String? = when {
            name.isBlank() -> tr("rpc.client_rename.enter_a_new_name", "Enter a new name")
            name.contains('/') || name.contains('\\') -> tr("rpc.client_rename.enter_a_name_without_folders",
                "Enter a name without folders")
            name == "." || name == ".." || name != name.trim() -> tr("rpc.client_rename.enter_a_plain_name", "Enter a plain name")
            name == current -> tr("rpc.client_rename.this_is_the_current_name", "This is the current name")
            name.toByteArray(Charsets.UTF_8).size > 255 -> tr("rpc.client_rename.the_new_name_is_too_long", "The new name is too long")
            name.any { it.isISOControl() } -> tr("rpc.client_rename.the_new_name_contains_a_control_character",
                "The new name contains a control character")
            else -> null
        }

        /** Checks the whole sequence against the reviewed file list, without asking the client anything. */
        fun problem(reviewed: List<ClientFile>, changes: List<ClientRename>): String? {
            if (changes.isEmpty()) return tr("rpc.client_rename.no_new_name_was_chosen", "No new name was chosen")
            if (changes.size > MAX_CHANGES) return tr("rpc.client_rename.rename_at_most_files_at_a_time",
                "Rename at most {maxCHANGES} files at a time",
                MAX_CHANGES)
            if (!ClientFileLayout.validRoster(reviewed)) return tr("rpc.client_rename.the_file_list_is_incomplete",
                "The file list is incomplete")
            var files = reviewed
            for (change in changes) {
                val current = change.from.substringAfterLast('/')
                nameProblem(change.name, current)?.let { return it }
                if (change.from.dropLast(current.length) != change.to.dropLast(change.name.length) ||
                    change.from.split('/').any { it.isEmpty() || it == "." || it == ".." }) return tr("rpc.client_rename.enter_a_name_without_folders",
                        "Enter a name without folders")
                if (change.index != null && files.count(change::covers) != 1) return tr("rpc.client_rename.this_file_is_not_in_the_transfer",
                    "This file is not in the transfer")
                unfinished(files, change)?.let { return it }
                val target = change.to.lowercase(Locale.ROOT)
                // A name that differs only in capitals may be the same file, depending on the server's disk.
                if (files.any { file ->
                        val path = file.path.lowercase(Locale.ROOT)
                        path == target || path.startsWith("$target/")
                    }) return tr("rpc.client_rename.the_transfer_already_has_something_with_that",
                        "The transfer already has something with that name")
                files = change.applied(files)
            }
            return null
        }

        /**
         * Clients keep unfinished files under other names or in another folder, so neither the old nor the new
         * name can be checked on the server until every wanted file is complete.
         */
        fun unfinished(files: List<ClientFile>, change: ClientRename): String? {
            val covered = files.filter(change::covers)
            return when {
                covered.none { it.sizeBytes > 0 } -> tr("rpc.client_rename.there_is_no_file_to_rename", "There is no file to rename")
                covered.any { it.completedBytes != it.sizeBytes } -> tr("rpc.client_rename.only_complete_files_can_be_renamed",
                    "Only complete files can be renamed")
                files.any { it.priority != ClientFilePriority.SKIP && it.completedBytes != it.sizeBytes } ->
                    tr("rpc.client_rename.wait_until_the_transfer_is_complete", "Wait until the transfer is complete")
                else -> null
            }
        }

        /** Whether an absolute lower-case path is an old or new name, or lies in a folder that gets renamed. */
        fun touched(folder: String, changes: List<ClientRename>): (String) -> Boolean {
            val names = changes.flatMap { listOf(it.from, it.to) }.map { ClientPayloadOverlap.full(folder, it) }.toSet()
            return { path -> path in names || names.any { path.startsWith("$it/") } }
        }

        /** Every folder of the transfer, shallowest first. */
        fun folders(files: List<ClientFile>): List<String> = files.flatMap { file ->
            val parts = file.path.split('/')
            (1 until parts.size).map { parts.take(it).joinToString("/") }
        }.distinct().sortedWith(compareBy<String> { it.count { c -> c == '/' } }.thenBy { it })
    }
}
