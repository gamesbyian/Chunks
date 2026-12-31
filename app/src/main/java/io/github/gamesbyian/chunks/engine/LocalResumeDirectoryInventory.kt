package io.github.gamesbyian.chunks.engine

import java.io.File
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Establish whether the private resume store is enumerable *before* starting
 * libtorrent. File.listFiles() returns null both when the path is not a
 * directory and when enumeration fails: neither is evidence of zero jobs.
 * This is a read-only inventory except for creating a previously absent
 * state directory, consistent with LocalTorrentEngine's existing behavior.
 */
internal object LocalResumeDirectoryInventory {
    fun prepare(
        directory: File,
        listFiles: (File) -> Array<File>? = { it.listFiles() }
    ): List<File> {
        val available = try {
            directory.isDirectory || directory.mkdirs()
        } catch (_: SecurityException) {
            false
        }
        check(available && directory.isDirectory) {
            tr("engine.local_resume_directory_inventory.engine_state_directory_is_unavailable_saved_transfers",
                "Engine state directory is unavailable; saved transfers were not inspected")
        }
        val entries = try {
            listFiles(directory)
        } catch (_: Exception) {
            null
        }
        check(entries != null) {
            tr("engine.local_resume_directory_inventory.engine_state_directory_cannot_be_listed_saved",
                "Engine state directory cannot be listed; saved transfers may exist")
        }
        return entries.sortedBy { it.name }
    }
}
