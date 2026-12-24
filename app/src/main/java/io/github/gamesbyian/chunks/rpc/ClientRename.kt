package io.github.gamesbyian.chunks.rpc

import java.util.Locale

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
            name.isBlank() -> "Enter a new name"
            name.contains('/') || name.contains('\\') -> "Enter a name without folders"
            name == "." || name == ".." || name != name.trim() -> "Enter a plain name"
            name == current -> "This is the current name"
            name.toByteArray(Charsets.UTF_8).size > 255 -> "The new name is too long"
            name.any { it.isISOControl() } -> "The new name contains a control character"
            else -> null
        }

        /** Checks the whole sequence against the reviewed file list, without asking the client anything. */
        fun problem(reviewed: List<ClientFile>, changes: List<ClientRename>): String? {
            if (changes.isEmpty()) return "No new name was chosen"
            if (changes.size > MAX_CHANGES) return "Rename at most $MAX_CHANGES files at a time"
            if (!ClientFileLayout.sameRoster(reviewed, reviewed)) return "The file list is incomplete"
            var files = reviewed
            for (change in changes) {
                val current = change.from.substringAfterLast('/')
                nameProblem(change.name, current)?.let { return it }
                if (change.from.dropLast(current.length) != change.to.dropLast(change.name.length) ||
                    change.from.split('/').any { it.isEmpty() || it == "." || it == ".." }) return "Enter a name without folders"
                if (change.index != null && files.count(change::covers) != 1) return "This file is not in the transfer"
                unfinished(files, change)?.let { return it }
                val target = change.to.lowercase(Locale.ROOT)
                // A name that differs only in capitals may be the same file, depending on the server's disk.
                if (files.any { file ->
                        val path = file.path.lowercase(Locale.ROOT)
                        path == target || path.startsWith("$target/")
                    }) return "The transfer already has something with that name"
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
                covered.none { it.sizeBytes > 0 } -> "There is no file to rename"
                covered.any { it.completedBytes != it.sizeBytes } -> "Only complete files can be renamed"
                files.any { it.priority != ClientFilePriority.SKIP && it.completedBytes != it.sizeBytes } ->
                    "Wait until the transfer is complete"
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
