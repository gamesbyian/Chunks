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

/** Public releases on root-hosted Gitea or GitHub.com. No write token or authenticated fallback. */
internal class PublicReleaseListing(
    private val resolve: (String) -> List<InetAddress> = defaultTorrentLinkResolver(),
    private val transport: TorrentLinkTransport = defaultTorrentLinkTransport()
) {
    enum class Result(val description: String) {
        INVALID("Check the public repository URL, login, tag and page."),
        ABSENT("This page has no such tag. Check other pages before publishing or retrying."),
        WRONG_TARGET("The tag exists but the public author, URL or release identity differs. Check the account and repository."),
        TITLE("The public title differs. Check your revision before editing."),
        BODY("The public text or magnet differs. Compare it with the reviewed body."),
        BOTH("The public title and body differ. Compare the release and magnet before editing."),
        UNCONFIRMED("Could not confirm a consistent public listing and detail. Check the site again before retrying."),
        MATCH("The public listing and release matched at last check. Seeding is unverified.")
    }

    fun inspect(repo: String, author: String, tag: String, entry: PublicShareManifest, page: Int = 1,
                current: () -> Boolean): Result {
        val uri = repository(repo) ?: return Result.INVALID
        if (!segment.matches(author) || !segment.matches(tag) || page !in 1..100) return Result.INVALID
        if (!current()) return Result.UNCONFIRMED
        val github = repo.startsWith("https://github.com/")
        val base = if (github) URI("https://api.github.com/repos" + uri.rawPath + "/releases")
            else uri.resolve("/api/v1/repos" + uri.rawPath + "/releases")
        val query = if (github) "?per_page=10&page=$page" else "?limit=10&page=$page"
        fun read(suffix: String): String? {
            if (!current()) return null
            val pins = resolve(base.host)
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
        fun target(item: JSONObject) = item.opt("draft") == false && item.opt("tag_name") == tag &&
            item.optJSONObject("author")?.opt("login") == author && item.opt("html_url") == "$repo/releases/tag/$tag"

        val list = ExactRpcJson.arrayBody(read(query) ?: return Result.UNCONFIRMED)
        if (!current()) return Result.UNCONFIRMED
        val candidates = (0 until list.length()).map { list.getJSONObject(it) }.filter { it.opt("tag_name") == tag }
        if (candidates.isEmpty()) return Result.ABSENT
        val item = candidates.singleOrNull() ?: return Result.UNCONFIRMED
        val id = exactWireInteger(item.opt("id")) ?: return Result.UNCONFIRMED
        if (id <= 0 || !target(item)) return Result.WRONG_TARGET
        val detail = ExactRpcJson.objectBody(read("/$id") ?: return Result.UNCONFIRMED)
        if (!current() || exactWireInteger(detail.opt("id")) != id || !target(detail) ||
            item.opt("name") != detail.opt("name") || item.opt("body") != detail.opt("body")) return Result.UNCONFIRMED
        val title = detail.opt("name") as? String ?: return Result.UNCONFIRMED
        val description = detail.opt("body") as? String ?: return Result.UNCONFIRMED
        val sameBody = description.replace("\r\n", "\n") == body(entry)
        return when {
            title != entry.title -> if (sameBody) Result.TITLE else Result.BOTH
            !sameBody -> Result.BODY
            else -> Result.MATCH
        }
    }

    companion object {
        private const val PART = "[A-Za-z0-9_-][A-Za-z0-9_.-]{0,99}"
        private val segment = Regex(PART)
        private val path = Regex("/$PART/$PART")

        private fun repository(repo: String): URI? {
            val uri = (TorrentLinkCheck.inspect(repo) as? TorrentLinkCheck.Fetchable)?.uri ?: return null
            if (uri.toASCIIString() != repo || uri.rawQuery != null || uri.rawFragment != null ||
                !path.matches(uri.rawPath)) return null
            if (uri.host.equals("github.com", ignoreCase = true) && !repo.startsWith("https://github.com/")) return null
            return uri
        }

        fun editor(repo: String, tag: String?) = repository(repo)?.let {
            when {
                tag == null -> "$repo/releases/new"
                segment.matches(tag) -> "$repo/releases/edit/$tag"
                else -> null
            }
        }

        private const val LIMIT = 512 * 1024
        fun body(entry: PublicShareManifest): String {
            // Indent each line as literal Markdown, including any user-provided HTML or image syntax.
            val lines = entry.description.lines() + listOf("", entry.magnet)
            return "Public share created in Chunks. Availability unverified.\n\n" +
                lines.joinToString("\n") { "    $it" }
        }
    }
}
