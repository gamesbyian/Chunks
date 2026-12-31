package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.RemoteFile
import io.github.gamesbyian.chunks.rpc.RemoteTransfer

/**
 * One read-only comparison against current files on an independently verified
 * exact rTorrent session. This object grants NO mutation/restore authority.
 */
internal class SnapshotRemotePriorityComparison private constructor(
    val rows: List<Row>
) {
    data class Row(
        val file: SnapshotFilePriorities.File,
        val saved: SnapshotFilePriorities.Level,
        val current: SnapshotFilePriorities.Level
    )

    val changeCount: Int = rows.count { it.saved != it.current }
    val unsupportedCount: Int = rows.count { it.saved.rTorrent == null }

    companion object {
        fun plan(
            entry: SnapshotRestorePreviewV1.Entry,
            observed: RemoteTransfer?,
            files: List<RemoteFile>?
        ): SnapshotRemotePriorityComparison? {
            if (observed == null || files == null || !matchesLayout(entry, observed, files)) return null
            val rows = List(entry.fileMappings.size) { index ->
                val saved = entry.fileMappings[index]
                val level = SnapshotFilePriorities.rTorrentLevel(files[index].priority) ?: return null
                Row(saved.file, saved.level, level)
            }
            return SnapshotRemotePriorityComparison(rows)
        }

        fun matchesLayout(
            entry: SnapshotRestorePreviewV1.Entry, observed: RemoteTransfer, files: List<RemoteFile>
        ): Boolean {
            val mappings = entry.fileMappings
            if (entry.decision != SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT ||
                !observed.hash.equals(entry.infoHashV1, ignoreCase = true) || observed.name != entry.originalName ||
                mappings.size !in 1..SnapshotFilePriorities.MAX_FILES || files.size != mappings.size) return false
            val indices = HashSet<Int>()
            if (mappings.any { it.file.index < 0 || it.file.sizeBytes < 0 || !indices.add(it.file.index) }) return false

            // rTorrent's relative paths must agree with one convention across the whole layout.
            return SnapshotFilePriorities.matchesRTorrentLayout(mappings.size, entry.originalName, { mappings[it].file },
                { files[it].path }, { files[it].sizeBytes })
        }
    }
}
