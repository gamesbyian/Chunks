package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview

/** A BEP 53 selection refers to positions in the original metainfo, including skipped padding positions. */
internal object SelectiveMagnet {
    data class File(val index: Int, val path: String)

    fun files(preview: TorrentMetainfoPreview): List<File> {
        if (preview.isPrivate || preview.files.size != preview.fileCount) return emptyList()
        return preview.files.mapIndexedNotNull { index, file ->
            if (file.padding) null else File(index, file.path)
        }.takeIf { it.size > 1 } ?: emptyList()
    }

    fun prepare(preview: TorrentMetainfoPreview, selected: Set<Int>): String? {
        val available = files(preview).mapTo(hashSetOf(), File::index)
        if (selected.isEmpty() || selected.size >= available.size || !available.containsAll(selected)) return null
        val identity = TorrentIdentityHandoff.prepare(preview.infoHashV1, "") ?: return null
        val indices = selected.sorted()
        val ranges = buildList {
            var start = indices.first()
            var last = start
            for (next in indices.drop(1)) {
                if (next != last + 1) {
                    add(if (start == last) "$start" else "$start-$last")
                    start = next
                }
                last = next
            }
            add(if (start == last) "$start" else "$start-$last")
        }
        return (identity + "&so=" + ranges.joinToString(",")).takeIf { it.length <= 4_096 }
    }
}
