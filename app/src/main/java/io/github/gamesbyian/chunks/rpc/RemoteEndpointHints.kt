package io.github.gamesbyian.chunks.rpc

import java.net.URI
import io.github.gamesbyian.chunks.l10n.tr

/** Convert a user-entered ruTorrent web URL into a candidate HTTP-RPC URL. */
object RemoteEndpointHints {
    private val rutorrentRoot = Regex("(?i)/rutorrent[0-9]{0,3}$")

    fun rpcAddress(input: String): String {
        // URI parsing errors embed the original input, which may contain a
        // pasted token or password. Refuse with a fixed, nonsecret message.
        val uri = try { URI(input.trim()) }
            catch (_: Exception) { throw IllegalArgumentException(tr("rpc.remote_endpoint_hints.invalid_rutorrent_address",
                "Invalid ruTorrent address")) }
        require(uri.scheme.equals("https", true) ||
            (uri.scheme.equals("http", true) &&
              uri.host in listOf("localhost", "127.0.0.1", "[::1]"))) {
            tr("rpc.remote_endpoint_hints.use_https_for_remote_rutorrent", "Use HTTPS for remote ruTorrent")
        }
        require(!uri.host.isNullOrBlank() && uri.userInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null) { tr("rpc.remote_endpoint_hints.invalid_rutorrent_address",
                "Invalid ruTorrent address") }
        // Saved/direct endpoints also bypass Smart Connect discovery.
        // Two adjacent separators can be normalized differently by nginx,
        // application routers or upstream proxies, selecting another tenant.
        val suppliedPath = uri.rawPath.orEmpty()
        require("//" !in suppliedPath) { tr("rpc.remote_endpoint_hints.ambiguous_rutorrent_path_use_single_separators",
            "Ambiguous ruTorrent path; use single separators") }
        val path = suppliedPath.trimEnd('/')
        // Hosts serve additional instances as /rutorrent2/, /rutorrent3/, ...
        val mapped = if (rutorrentRoot.containsMatchIn(path))
            path + "/plugins/httprpc/action.php" else path.ifEmpty { "/" }
        // mapped is already a RAW URI path. The component constructor treats
        // '%' as literal text and would turn an account path like %20 into
        // %2520, breaking hosted ruTorrent installations. These components
        // were validated by URI above; assemble their raw spelling unchanged.
        return URI.create("${uri.scheme.lowercase()}://${uri.rawAuthority}$mapped").toASCIIString()
    }
}

private val ambiguousPathEscape =
    Regex("(?i)%(?:25)*(?:2f|5c|0[0-9a-f]|1[0-9a-f]|7f)")
private val dotTraversalSegment =
    Regex("(?i)(?:^|/)(?:\\.|%(?:25)*2e){1,2}(?:/|$)")

/** A reverse proxy may decode the raw path repeatedly before selecting an account mount. */
internal fun stableRemoteMountPath(rawPath: String): Boolean =
    !ambiguousPathEscape.containsMatchIn(rawPath) && !dotTraversalSegment.containsMatchIn(rawPath)
