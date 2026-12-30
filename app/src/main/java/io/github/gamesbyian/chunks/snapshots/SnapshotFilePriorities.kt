package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview

/** Portable priorities are exact choices. Unknown or lossy native values omit the whole layout. */
internal object SnapshotFilePriorities {
    const val MAX_FILES = 1_024
    const val MAX_TOTAL_FILES = 16_384

    enum class Level(val wire: Char, val local: Int, val rTorrent: Int?, val label: String) {
        SKIP('s', 0, 0, "Skip"),
        LOW('l', 1, null, "Low"),
        NORMAL('n', 4, 1, "Normal"),
        HIGH('h', 7, 2, "High")
    }

    data class File(val index: Int, val path: String, val sizeBytes: Long)
    data class Observation(val file: File, val priority: Int)
    data class Mapping(val file: File, val level: Level)

    fun layout(preview: TorrentMetainfoPreview): List<File> =
        if (preview.files.isEmpty()) listOf(File(0, preview.name, preview.sizeBytes))
        else preview.files.mapIndexedNotNull { index, file ->
            if (file.padding) null else File(index, file.path, file.sizeBytes)
        }

    /**
     * Some rTorrent builds report f.path relative to the torrent root. Strip
     * only the verified metainfo name, never an arbitrary first component:
     * a coincidental suffix must not authorize a saved priority mapping.
     */
    fun relativeToTorrentRoot(file: File, originalName: String): String? {
        val prefix = "$originalName/"
        return file.path.takeIf { it.startsWith(prefix) && it.length > prefix.length }
            ?.removePrefix(prefix)
    }

    /** BEP 52 records contain only payload members. Match every native path and
     * length in order, keeping actual indexes across native padding gaps. */
    fun bep52Files(bytes: ByteArray, expected: io.github.gamesbyian.chunks.model.TorrentIdentity,
                   files: List<File>): Boolean {
        if (files.size !in 1..MAX_FILES) return false
        val checked = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes)
        if (checked.identity != expected || checked.files.size != files.size) return false
        return files.indices.all { i ->
            val current = files[i]
            val original = checked.files[i]
            current.index >= 0 && (i == 0 || files[i - 1].index < current.index) &&
                current.sizeBytes == original.length && current.path == checked.declaredBackingPath(original)
        }
    }

    fun qBittorrentLevel(priority: Int): Level? = when (priority) {
        0 -> Level.SKIP
        1 -> Level.NORMAL
        6 -> Level.HIGH
        else -> null
    }

    suspend fun capture(
        preview: TorrentMetainfoPreview,
        source: SnapshotManifestV1.Source,
        filesLeft: Int = MAX_FILES,
        readFiles: suspend () -> List<Observation>?
    ): List<Level>? {
        val expected = layout(preview)
        if (expected.size !in 1..minOf(MAX_FILES, filesLeft)) return null
        val observed = readFiles() ?: return null
        if (observed.size != expected.size) return null
        // rTorrent's standard f.path is relative to the torrent root. Layouts must use a consistent convention.
        val full = expected.indices.all { observed[it].file == expected[it] }
        if (!full) {
            if (source != SnapshotManifestV1.Source.RTORRENT) return null
            if (!expected.indices.all {
                    val file = expected[it]
                    val actual = observed[it].file
                    val path = relativeToTorrentRoot(file, preview.name)
                    path != null && actual.path == path && actual.index == file.index && actual.sizeBytes == file.sizeBytes
                }) return null
        }
        return observed.map { row ->
            if (source == SnapshotManifestV1.Source.QBITTORRENT) qBittorrentLevel(row.priority) ?: return null
            else Level.entries.singleOrNull {
                row.priority == when (source) {
                    SnapshotManifestV1.Source.LOCAL -> it.local
                    SnapshotManifestV1.Source.RTORRENT -> it.rTorrent
                    else -> null
                }
            } ?: return null
        }
    }
}
