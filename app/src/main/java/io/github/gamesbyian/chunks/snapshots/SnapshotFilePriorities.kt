package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/** Portable priorities are exact choices. Unknown or lossy native values omit the whole layout. */
internal object SnapshotFilePriorities {
    const val MAX_FILES = 1_024
    const val MAX_TOTAL_FILES = 16_384

    enum class Level(val wire: Char, val local: Int, val rTorrent: Int?, private val labelMessage: Message) {
        SKIP('s', 0, 0, message("common.skip", "Skip")),
        LOW('l', 1, null, message("common.low", "Low")),
        NORMAL('n', 4, 1, message("common.normal", "Normal")),
        HIGH('h', 7, 2, message("common.high", "High"));
        val label: String get() = labelMessage.text
    }

    data class File(val index: Int, val path: String, val sizeBytes: Long)
    data class Observation(val file: File, val priority: Int)
    data class Mapping(val file: File, val level: Level)

    fun layout(preview: TorrentMetainfoPreview): List<File> =
        if (preview.files.isEmpty()) listOf(File(0, preview.name, preview.sizeBytes))
        else preview.files.mapIndexedNotNull { index, file ->
            if (file.padding) null else File(index, file.path, file.sizeBytes)
        }

    /** Match one convention across the complete rTorrent file list, using only the metainfo root. */
    inline fun matchesRTorrentLayout(
        count: Int, originalName: String, expected: (Int) -> File,
        path: (Int) -> String, size: (Int) -> Long
    ): Boolean {
        val prefix = "$originalName/"
        var full = true
        var relative = true
        for (index in 0 until count) {
            val saved = expected(index)
            if (saved.sizeBytes != size(index)) return false
            val actual = path(index)
            full = full && saved.path == actual
            relative = relative && actual.isNotEmpty() && saved.path.startsWith(prefix) &&
                saved.path.length - prefix.length == actual.length &&
                saved.path.regionMatches(prefix.length, actual, 0, actual.length)
            if (!full && !relative) return false
        }
        return true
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

    fun rTorrentLevel(priority: Int): Level? = Level.entries.firstOrNull { it.rTorrent == priority }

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
        val matches = if (source == SnapshotManifestV1.Source.RTORRENT) {
            expected.indices.all { expected[it].index == observed[it].file.index } &&
                matchesRTorrentLayout(expected.size, preview.name, { expected[it] },
                    { observed[it].file.path }, { observed[it].file.sizeBytes })
        } else expected.indices.all { observed[it].file == expected[it] }
        if (!matches) return null
        return observed.map { row ->
            when (source) {
                SnapshotManifestV1.Source.LOCAL -> Level.entries.firstOrNull { it.local == row.priority }
                SnapshotManifestV1.Source.QBITTORRENT -> qBittorrentLevel(row.priority)
                SnapshotManifestV1.Source.RTORRENT -> rTorrentLevel(row.priority)
                else -> null
            } ?: return null
        }
    }
}
