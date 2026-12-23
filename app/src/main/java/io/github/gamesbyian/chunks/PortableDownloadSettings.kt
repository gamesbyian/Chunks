package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.rpc.ClientDownloadsEditor
import io.github.gamesbyian.chunks.rpc.DownloadsField
import io.github.gamesbyian.chunks.rpc.NativeDownloads

/** Only switches have portable semantics. Neither folder belongs in a settings report. */
internal object PortableDownloadSettings {
    fun client(kind: String) = when (kind) {
        "Transmission" -> Client.TRANSMISSION_DOWNLOADS
        "qBittorrent" -> Client.QBITTORRENT_DOWNLOADS
        "Deluge" -> Client.DELUGE_DOWNLOADS
        "rTorrent" -> Client.RTORRENT_DOWNLOADS
        else -> null
    }

    fun fields(client: Client): List<DownloadsField> = when (client) {
        Client.TRANSMISSION_DOWNLOADS -> listOf(DownloadsField.ADD_PAUSED, DownloadsField.PARTIAL_SUFFIX)
        Client.QBITTORRENT_DOWNLOADS -> listOf(DownloadsField.ADD_PAUSED, DownloadsField.PARTIAL_SUFFIX,
            DownloadsField.PREALLOCATE, DownloadsField.QUEUE_NEW_FIRST)
        Client.DELUGE_DOWNLOADS -> listOf(DownloadsField.ADD_PAUSED, DownloadsField.PREALLOCATE, DownloadsField.QUEUE_NEW_FIRST)
        Client.RTORRENT_DOWNLOADS -> listOf(DownloadsField.PREALLOCATE)
        else -> emptyList()
    }

    fun capture(client: Client, current: NativeDownloads) = buildMap {
        for (field in fields(client)) {
            val on = ClientDownloadsEditor.valueOf(current, field) ?: continue
            put(field.name.lowercase(), if (on) 1L else 0L)
        }
    }

    fun review(client: Client, current: NativeDownloads, key: String, value: Long): DownloadsField? {
        val field = fields(client).singleOrNull { it.name.lowercase() == key } ?: return null
        val on = ClientDownloadsEditor.valueOf(current, field) ?: return null
        return field.takeIf { value in 0L..1L && on != (value == 1L) }
    }
}
