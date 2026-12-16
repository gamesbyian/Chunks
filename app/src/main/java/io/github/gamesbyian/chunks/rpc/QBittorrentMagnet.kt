package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import java.net.URLDecoder

/** No implicit metadata sources, file selections, extra lines or unsupported topics. */
internal object QBittorrentMagnet {
    fun validFolder(path: String) = path.trim() == path && path.toByteArray().decodeToString() == path &&
        runCatching { ClientHashes.requireDirectory(path) }.isSuccess

    fun parse(uri: String): TorrentIdentity? = runCatching {
        val topics = TorrentMagnetTopics.parse(uri)
        val v2 = requireNotNull(topics.btmh)
        require(uri.startsWith("magnet:?") && uri.toByteArray().decodeToString() == uri)
        val fields = uri.substringAfter('?').split('&')
        require(fields.count { it.startsWith("dn=") } <= 1)
        for (field in fields) {
            val value = URLDecoder.decode(field.substringAfter('=', ""), "UTF-8")
            require(value.isNotBlank() && value.none { it.isISOControl() || it == '\uFFFD' })
            when (field.substringBefore('=')) {
                "xt" -> require(value.startsWith("urn:btmh:1220") || value.startsWith("urn:btih:"))
                "dn" -> require(value.length <= 160)
                "tr" -> require(value.startsWith("https://") || value.startsWith("http://") || value.startsWith("udp://"))
                else -> error("Unsupported magnet field")
            }
        }
        TorrentIdentity(topics.btih, v2)
    }.getOrNull()
}
