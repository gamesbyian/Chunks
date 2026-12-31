package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.l10n.tr

/** The one admission rule for a tracker or web seed address, on this device and on a remote client. */
internal object SourceAddresses {
    fun trackerAdmitted(url: String): Boolean =
        url.length <= 2048 && url.none { it.isISOControl() || it == ' ' } &&
            (url.startsWith("https://") || url.startsWith("http://") || url.startsWith("udp://"))

    fun webSeedRefusal(url: String): LocalWebSeedEditOutcome? {
        if (url.isEmpty() || url.length > 2_048 || url.any { it.isWhitespace() || it.isISOControl() })
            return LocalWebSeedEditOutcome.INVALID
        val uri = try { java.net.URI(url) } catch (_: Exception) { return LocalWebSeedEditOutcome.INVALID }
        if (uri.rawUserInfo != null) return LocalWebSeedEditOutcome.CREDENTIALS
        val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT)
        if (scheme !in setOf("http", "https") || uri.host.isNullOrEmpty() || uri.rawFragment != null)
            return LocalWebSeedEditOutcome.INVALID
        return null
    }

    /** Scheme and host only; anything unreadable is named, never echoed. */
    fun label(url: String): Pair<String, String> = try {
        val uri = java.net.URI(url.trim())
        val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT).orEmpty()
        val host = uri.host?.lowercase(java.util.Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (host == null || scheme !in setOf("http", "https", "udp")) "" to tr("common.unreadable_address", "unreadable address") else scheme to host
    } catch (_: Exception) { "" to tr("common.unreadable_address", "unreadable address") }
}
