package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.rpc.ClientDiskCacheEditor
import io.github.gamesbyian.chunks.rpc.DiskCacheField
import io.github.gamesbyian.chunks.rpc.DiskCacheTarget
import io.github.gamesbyian.chunks.rpc.NativeDiskCache

/** Keep rTorrent piece memory in bytes and other sizes in KiB. An ignored preference is never a preset. */
internal object PortableDiskSettings {
    fun client(kind: String) = when (kind) {
        "Transmission" -> Client.TRANSMISSION_DISK
        "qBittorrent" -> Client.QBITTORRENT_DISK
        "Deluge" -> Client.DELUGE_DISK
        "rTorrent" -> Client.RTORRENT_DISK
        else -> null
    }

    fun fields(client: Client): List<DiskCacheField> = when (client) {
        Client.TRANSMISSION_DISK -> listOf(DiskCacheField.CACHE_SIZE)
        Client.DELUGE_DISK -> listOf(DiskCacheField.CACHE_SIZE, DiskCacheField.CACHE_EXPIRY)
        Client.RTORRENT_DISK -> listOf(DiskCacheField.PIECE_MEMORY_BYTES, DiskCacheField.FILE_POOL)
        Client.QBITTORRENT_DISK -> DiskCacheField.entries - DiskCacheField.PIECE_MEMORY_BYTES
        else -> emptyList()
    }

    fun valid(client: Client, field: DiskCacheField, value: Long): Boolean {
        if (value == NativeDiskCache.AUTO)
            return client == Client.QBITTORRENT_DISK && field == DiskCacheField.CACHE_SIZE
        if (value !in ClientDiskCacheEditor.bounds(field)) return false
        if (!field.size || field == DiskCacheField.DISK_QUEUE) return true
        return when (client) {
            Client.DELUGE_DISK -> value % 16 == 0L
            Client.TRANSMISSION_DISK, Client.QBITTORRENT_DISK -> value % 1024 == 0L
            else -> true
        }
    }

    private fun target(value: Long) =
        if (value == NativeDiskCache.AUTO) DiskCacheTarget.Auto else DiskCacheTarget.Value(value)

    fun capture(client: Client, disk: NativeDiskCache): Map<String, Long> = buildMap {
        for (field in fields(client)) {
            val value = disk.values[field] ?: continue
            if (valid(client, field, value) && ClientDiskCacheEditor.representable(disk, field, target(value)) == null)
                put(field.name.lowercase(), value)
        }
    }

    fun review(client: Client, disk: NativeDiskCache, key: String, value: Long): Pair<DiskCacheField, DiskCacheTarget>? {
        val field = fields(client).singleOrNull { it.name.lowercase() == key } ?: return null
        if (!valid(client, field, value) || disk.values[field] == value) return null
        val requested = target(value)
        if (ClientDiskCacheEditor.representable(disk, field, requested) != null) return null
        return field to requested
    }
}
