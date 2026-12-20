package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.DeclaredAddFile
import io.github.gamesbyian.chunks.AddFileChoices
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.snapshots.SnapshotFilePriorities.Level

/** Optional suggestion only. Keep the verified payload layout, never the archive or source permissions. */
internal class SnapshotAddChoices private constructor(
    private val payload: List<SnapshotFilePriorities.Mapping>, private val exactIndices: Boolean
) {
    class Choice(val skipped: Set<Int>, val priorities: Map<Int, ClientFilePriority>)

    fun match(files: List<DeclaredAddFile>, supported: Collection<ClientFilePriority>): Choice? =
        matchingLayout(files)?.takeIf { supported.containsAll(it.priorities.values) }

    /** The layout can match even when the destination cannot store every saved priority. */
    fun matchingLayout(files: List<DeclaredAddFile>): Choice? {
        if (files.size !in 2..AddFileChoices.MAX_LISTED || files.size != payload.size) return null
        val skipped = mutableSetOf<Int>()
        val priorities = mutableMapOf<Int, ClientFilePriority>()
        for ((i, file) in files.withIndex()) {
            val saved = payload[i]
            // BEP 52 native padding may introduce gaps. Only payload order, exact path and length are portable.
            if (exactIndices && file.index != saved.file.index || file.index < 0 || i > 0 && files[i - 1].index >= file.index ||
                file.path != saved.file.path || file.sizeBytes != saved.file.sizeBytes) return null
            when (saved.level) {
                Level.SKIP -> skipped.add(file.index)
                Level.NORMAL -> Unit
                Level.HIGH -> priorities[file.index] = ClientFilePriority.HIGH
                Level.LOW -> priorities[file.index] = ClientFilePriority.LOW
            }
        }
        if (skipped.size == files.size) return null
        return Choice(skipped, priorities)
    }

    companion object {
        /** Called on the already rechecked definition, off the UI thread. */
        fun from(source: SnapshotManifestV1.Verified, hash: String, row: SnapshotManifestV1.Bep52Inventory?,
            bytes: ByteArray): SnapshotAddChoices? {
            if (row == null) return source.fileMappings[hash]?.let { SnapshotAddChoices(it.toList(), true) }
            val levels = row.filePriorities ?: return null
            val layout = TorrentMetainfoReader.inspectV2(bytes)
            require(layout.identity == row.identity && layout.files.size == levels.size)
            return SnapshotAddChoices(layout.files.mapIndexed { index, file ->
                SnapshotFilePriorities.Mapping(SnapshotFilePriorities.File(index, layout.declaredBackingPath(file),
                    file.length), levels[index])
            }, false)
        }
    }
}
