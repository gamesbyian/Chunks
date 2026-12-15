package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.TorrentLinkAddressPolicy
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.defaultTorrentLinkResolver
import io.github.gamesbyian.chunks.defaultTorrentLinkTransport
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.exactWireInteger
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.URI
import org.json.JSONObject

/** A root-hosted public Gitea repository. No write token or authenticated fallback. */
internal class GiteaListing(
    private val resolve: (String) -> List<InetAddress> = defaultTorrentLinkResolver(),
    private val transport: TorrentLinkTransport = defaultTorrentLinkTransport()
) {
    fun verify(repo: String, author: String, tag: String, entry: PublicShareManifest,
               current: () -> Boolean): Boolean {
        val uri = (TorrentLinkCheck.inspect(repo) as? TorrentLinkCheck.Fetchable)?.uri ?: return false
        val segment = "[A-Za-z0-9_-][A-Za-z0-9_.-]{0,99}"
        if (uri.toASCIIString() != repo || uri.rawQuery != null || uri.rawFragment != null ||
            !uri.rawPath.matches(Regex("/$segment/$segment")) || !author.matches(Regex(segment)) ||
            !tag.matches(Regex(segment)) || !current()) return false
        val base = uri.resolve("/api/v1/repos" + uri.rawPath + "/releases")
        fun read(suffix: String): String? {
            if (!current()) return null
            val pins = resolve(uri.host)
            if (!current() || pins.isEmpty() || !pins.all(TorrentLinkAddressPolicy::allowed)) return null
            val headers = mapOf("Accept" to "application/json", "Cache-Control" to "no-cache")
            transport.getSigned(URI("$base$suffix"), pins, 10000, headers, current).use { response ->
                if (response.status != 200 || response.contentLength > LIMIT) return null
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                response.body().use { input ->
                    while (current()) {
                        val count = input.read(buffer)
                        if (count == -1) return out.toByteArray().decodeToString(throwOnInvalidSequence = true)
                        if (count <= 0 || count > LIMIT - out.size()) return null
                        out.write(buffer, 0, count)
                    }
                }
                return null
            }
        }
        fun matches(item: JSONObject) = item.opt("draft") == false && item.opt("tag_name") == tag &&
            item.optJSONObject("author")?.opt("login") == author && item.opt("name") == entry.title &&
            item.opt("body") == body(entry) && item.opt("html_url") == "$repo/releases/tag/$tag"

        val list = ExactRpcJson.arrayBody(read("?limit=50") ?: return false)
        val item = (0 until list.length()).map { list.getJSONObject(it) }
            .singleOrNull { it.opt("tag_name") == tag } ?: return false
        val id = exactWireInteger(item.opt("id")) ?: return false
        if (id <= 0 || !matches(item)) return false
        val detail = ExactRpcJson.objectBody(read("/$id") ?: return false)
        return current() && exactWireInteger(detail.opt("id")) == id && matches(detail)
    }

    companion object {
        private const val LIMIT = 512 * 1024
        fun body(entry: PublicShareManifest): String {
            // Indent each line as literal Markdown, including any user-provided HTML or image syntax.
            val lines = entry.description.lines() + listOf("", entry.magnet)
            return "Public share created in Chunks. Availability unverified.\n\n" +
                lines.joinToString("\n") { "    $it" }
        }
    }
}
