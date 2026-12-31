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
            if (entry.decision != SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT ||
                observed == null || files == null ||
                !observed.hash.equals(entry.infoHashV1, ignoreCase = true) ||
                observed.name != entry.originalName ||
                entry.fileMappings.size !in 1..SnapshotFilePriorities.MAX_FILES ||
                files.size != entry.fileMappings.size) return null
            val mappings = entry.fileMappings
            val indices = HashSet<Int>()
            if (mappings.any { it.file.index < 0 || it.file.sizeBytes < 0 || !indices.add(it.file.index) }) return null

            // rTorrent's f.path is relative to the torrent's root on common
            // builds. Require one whole-list convention, not per-row guesses.
            if (!SnapshotFilePriorities.matchesRTorrentLayout(mappings.size, entry.originalName, { mappings[it].file },
                    { files[it].path }, { files[it].sizeBytes })) return null
            val rows = List(mappings.size) { index ->
                val saved = mappings[index]
                val level = SnapshotFilePriorities.rTorrentLevel(files[index].priority) ?: return null
                Row(saved.file, saved.level, level)
            }
            return SnapshotRemotePriorityComparison(rows)
        }
    }
}
