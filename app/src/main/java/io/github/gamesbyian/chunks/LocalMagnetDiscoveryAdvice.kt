package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalPeerAddress
import io.github.gamesbyian.chunks.engine.LocalPeerDefinition
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader

/**
 * Advisory only. A magnet may include explicit peers, and an announced
 * tracker may be offline; neither case can be decided from link syntax.
 * This is not proof that discovery will succeed or fail.
 */
internal object LocalMagnetDiscoveryAdvice {
    private val peerField = Regex("""(?:\d{1,3}(?:\.\d{1,3}){3}|\[[0-9A-Fa-f:.]{2,45}]):\d{1,5}""")

    data class Advice(val directPeers: List<String>, val warn: Boolean = false)

    fun inspect(magnet: String, dhtPreferred: Boolean): Advice {
        if (magnet.length > 8192 || !magnet.startsWith("magnet:?", ignoreCase = true)) return Advice(emptyList())
        val peers = magnet.substring(8).splitToSequence('&')
            .mapNotNull { field ->
                val separator = field.indexOf('=')
                if (separator != 4 || !field.regionMatches(0, "x.pe", 0, 4, ignoreCase = true))
                    return@mapNotNull null
                val value = try {
                    java.net.URLDecoder.decode(field.substring(separator + 1), "UTF-8")
                } catch (_: IllegalArgumentException) {
                    return@mapNotNull null
                }
                value.takeIf { peerField.matches(it) && LocalPeerAddress.endpoint(it) != null }
            }
            .distinct().take(LocalPeerDefinition.MAX_NAMED_PEERS).toList()
        return Advice(peers, !dhtPreferred && peers.isEmpty() && TorrentMetainfoReader.magnetTrackerCount(magnet) == 0)
    }
}
