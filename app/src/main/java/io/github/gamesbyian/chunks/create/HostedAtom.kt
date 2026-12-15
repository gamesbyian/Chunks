package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.TorrentLinkAddressPolicy
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.defaultTorrentLinkResolver
import io.github.gamesbyian.chunks.defaultTorrentLinkTransport
import java.net.InetAddress

/** Anonymous readback only. Never send the local feed, its digest or saved sign-ins. */
internal class HostedAtom(
    private val resolve: (String) -> List<InetAddress> = defaultTorrentLinkResolver(),
    private val transport: TorrentLinkTransport = defaultTorrentLinkTransport()
) {
    fun matches(address: String, expected: ByteArray, current: () -> Boolean): Boolean {
        val uri = (TorrentLinkCheck.inspect(address) as? TorrentLinkCheck.Fetchable)?.uri ?: return false
        if (uri.toASCIIString() != address || uri.rawQuery != null || uri.rawFragment != null ||
            !uri.rawPath.matches(Regex("(/[A-Za-z0-9_~-][A-Za-z0-9_.~-]*)+")) ||
            expected.isEmpty() || !current()) return false
        val pins = resolve(uri.host)
        if (pins.isEmpty() || !pins.all(TorrentLinkAddressPolicy::allowed) || !current()) return false
        val headers = mapOf("Accept" to PublicShareAtom.MIME, "Accept-Encoding" to "identity",
            "Cache-Control" to "no-cache")
        transport.getSigned(uri, pins, 10_000, headers, current).use { response ->
            if (response.status != 200 || !current() ||
                (response.contentLength >= 0 && response.contentLength != expected.size.toLong())) return false
            response.body().use { input ->
                val buffer = ByteArray(8192)
                var offset = 0
                while (offset < expected.size) {
                    if (!current()) return false
                    val count = input.read(buffer, 0, minOf(buffer.size, expected.size - offset))
                    if (count <= 0) return false
                    for (i in 0 until count) if (buffer[i] != expected[offset++]) return false
                }
                return input.read() == -1 && current()
            }
        }
    }
}
