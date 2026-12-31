package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.FileStorage
import org.libtorrent4j.TorrentInfo

/** A decoded torrent_info owns native memory. Return only managed values copied during the observation. */
internal inline fun <T> withDecodedNativeDefinition(bytes: ByteArray, observe: (TorrentInfo) -> T): T {
    val info = TorrentInfo.bdecode(bytes)
    return try {
        observe(info)
    } finally {
        info.swig().delete()
    }
}

/** Read libtorrent's declared layout for an unregistered definition. Consumers project their own fields. */
internal fun <T> readNativePayload(bytes: ByteArray, read: (FileStorage) -> T?): T? = try {
    withDecodedNativeDefinition(bytes) { info ->
        if (info.isValid) read(info.files()) else null
    }
} catch (_: Exception) { null }

/** Preserve native order and indices while omitting pad files. A limit samples a prefix. */
internal inline fun <T> FileStorage.mapNativePayload(limit: Int = Int.MAX_VALUE, project: (Int) -> T): List<T>? {
    val count = numFiles()
    if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(count)) return null
    return buildList {
        for (index in 0 until count) {
            if (size == limit) break
            if (!padFileAt(index)) add(project(index))
        }
    }
}

internal fun FileStorage.nativePayloadPaths(): List<String>? = mapNativePayload(project = ::filePath)

/** Native metadata only. This contains no filesystem or piece-availability proof. */
internal data class LocalFileGeometry(val path: String, val sizeBytes: Long)
