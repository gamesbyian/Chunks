package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import java.net.URLDecoder

/** Only the Local form offers a btmh exact source. No peer, tracker or web seed is contacted here. */
internal object LocalTorrentLink {
    private const val INVALID = "Use one complete v2 hash and one HTTPS exact source (xs), or open the .torrent file."

    fun inspect(text: String): TorrentLinkCheck {
        val ordinary = TorrentLinkCheck.inspect(text)
        if (!text.startsWith("magnet:?", ignoreCase = true)) return ordinary
        val topics = try { TorrentMagnetTopics.parse(text) } catch (_: IllegalArgumentException) { return ordinary }
        if (topics.btih != null) return ordinary
        val invalid = TorrentLinkCheck.Problem(INVALID)
        var source: String? = null
        try {
            for (field in text.substring(8).split('&')) {
                if ('=' !in field) return invalid
                val value = URLDecoder.decode(field.substringAfter('='), "UTF-8")
                when (URLDecoder.decode(field.substringBefore('='), "UTF-8").lowercase()) {
                    "xt" -> if (!value.startsWith("urn:btmh:", ignoreCase = true)) return invalid
                    "xs" -> {
                        if (source != null || value.trim() != value || '#' in value) return invalid
                        source = value
                    }
                    "dn", "tr" -> Unit // Only metadata from the reviewed document will be used.
                    else -> return invalid // In particular, never silently drop a file selection.
                }
            }
        } catch (_: IllegalArgumentException) { return invalid }
        val link = TorrentLinkCheck.inspect(source ?: return invalid) as? TorrentLinkCheck.Fetchable ?: return invalid
        return link.copy(expectedV2 = requireNotNull(topics.btmh))
    }
}
