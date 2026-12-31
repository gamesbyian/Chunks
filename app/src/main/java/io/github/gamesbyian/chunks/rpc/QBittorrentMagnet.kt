package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import java.net.URLDecoder
import io.github.gamesbyian.chunks.l10n.tr

/** No implicit metadata sources, file selections, extra lines or unsupported topics. */
internal object QBittorrentMagnet {
    /** Offline only. Keep the verified info and layers, but only the magnet's tracker tiers. */
    fun matchPublicDocument(uri: String, document: ByteArray): ByteArray? {
        val topics = parse(uri) ?: return null
        val request = io.github.gamesbyian.chunks.engine.LocalPeerDefinition.forLocalReview(uri) ?: return null
        val bytes = request.matchDocument(document) ?: return null
        val verified = TorrentMetainfoReader.reviewLocalFile(bytes)
        if (verified.isPrivate || verified.identity.v2 != topics.v2 ||
            topics.v1 != null && verified.identity.v1 != topics.v1) return null
        return TorrentMetainfoReader.checkedRemoteV2Document(bytes, verified.identity)
    }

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
                else -> error(tr("rpc.q_bittorrent_magnet.unsupported_magnet_field", "Unsupported magnet field"))
            }
        }
        TorrentIdentity(topics.btih, v2)
    }.getOrNull()
}
