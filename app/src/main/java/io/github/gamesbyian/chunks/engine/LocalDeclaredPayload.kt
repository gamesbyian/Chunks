package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.FileStorage
import org.libtorrent4j.TorrentInfo

/** Read libtorrent's declared layout for an unregistered definition. Consumers project their own fields. */
internal fun <T> readNativePayload(bytes: ByteArray, read: (FileStorage) -> T?): T? = try {
    val info = TorrentInfo.bdecode(bytes)
    if (info.isValid) read(info.files()) else null
} catch (_: Exception) { null }

/** Preserve native order and indices while omitting pad files. No filesystem observation is made. */
internal inline fun <T> FileStorage.mapNativePayload(project: (Int) -> T): List<T>? {
    val count = numFiles()
    if (!LocalPayloadCollisionSurvey.supportsNativeFileCount(count)) return null
    return buildList {
        for (index in 0 until count) if (!padFileAt(index)) add(project(index))
    }
}

internal fun FileStorage.nativePayloadPaths(): List<String>? = mapNativePayload(::filePath)
