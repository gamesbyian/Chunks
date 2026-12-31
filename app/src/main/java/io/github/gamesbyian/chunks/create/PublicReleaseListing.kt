package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.TorrentLinkRoute
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.TorrentLinkTransport
import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.defaultTorrentLinkRoute
import io.github.gamesbyian.chunks.readCompleteBody
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.exactWireInteger
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import java.net.InetAddress
import java.net.URI
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Public releases on root-hosted Gitea or GitHub.com. No write token or authenticated fallback. */
internal class PublicReleaseListing(private val route: TorrentLinkRoute) {
    constructor(resolve: ((String) -> List<InetAddress>)? = null, transport: TorrentLinkTransport? = null) :
        this(defaultTorrentLinkRoute(WebTraffic.PUBLISHING, resolve = resolve, transport = transport))

    class Draft(entry: PublicShareManifest) {
        val title = entry.title
        val body = PublicReleaseListing.body(entry)
    }

    enum class Result(private val descriptionMessage: Message) {
        INVALID(message("create.public_release_listing.check_the_public_repository_url_login_tag",
            "Check the public repository URL, login, tag and page.")),
        ABSENT(message("create.public_release_listing.this_page_has_no_such_tag_check",
            "This page has no such tag. Check other pages before publishing or retrying.")),
        TAG_VISIBLE(message("create.public_release_listing.the_tag_still_returns_a_public_release",
            "The tag still returns a public release outside this page. Check other pages before publishing again.")),
        TAG_NOT_FOUND(message("create.public_release_listing.this_page_omitted_the_tag_and_its",
            "This page omitted the tag and its anonymous lookup returned 404. The site can hide access. This does not prove deletion " +
            "or remove copies.")),
        WRONG_TARGET(message("create.public_release_listing.the_tag_exists_but_the_public_author",
            "The tag exists but the public author, URL or release identity differs. Check the account and repository.")),
        TITLE(message("create.public_release_listing.the_public_title_differs_check_your_revision",
            "The public title differs. Check your revision before editing.")),
        BODY(message("create.public_release_listing.the_public_text_or_magnet_differs_compare",
            "The public text or magnet differs. Compare it with the reviewed body.")),
        BOTH(message("create.public_release_listing.the_public_title_and_body_differ_compare",
            "The public title and body differ. Compare the release and magnet before editing.")),
        UNCONFIRMED(message("create.public_release_listing.could_not_confirm_a_consistent_public_listing",
            "Could not confirm a consistent public listing and detail. Check the site again before retrying.")),
        MATCH(message("create.public_release_listing.the_public_listing_and_release_matched_at",
            "The public listing and release matched at last check. Seeding is unverified."));
        val description: String get() = descriptionMessage.text
    }

    class Inspection(val outcome: Result, val release: Observation? = null)

    /** One public listing and detail agreed on these fields. A preview further requires the Chunks body format. */
    class Observation(val id: Long, private val url: String, private val author: String,
                      private val title: String, private val rawBody: String) {
        fun preview(): Received? {
            val (magnet, description) = content(title, rawBody) ?: return null
            return Received(title, magnet, revision(url, author, title, rawBody), description, id)
        }
    }

    private fun publicTarget(item: JSONObject, url: String, author: String, tag: String) =
        item.opt("draft") == false && item.opt("tag_name") == tag &&
            item.optJSONObject("author")?.opt("login") == author && item.opt("html_url") == url

    fun inspect(repo: String, author: String, tag: String, entry: PublicShareManifest, page: Int = 1, checkMissingTag: Boolean = false,
                current: () -> Boolean): Inspection =
        inspect(repo, author, tag, Draft(entry), page, checkMissingTag, current)

    internal fun inspect(repo: String, author: String, tag: String, draft: Draft, page: Int,
                         checkMissingTag: Boolean = false, current: () -> Boolean): Inspection {
        val uri = repository(repo) ?: return Inspection(Result.INVALID)
        if (!segment.matches(author) || !segment.matches(tag) || page !in 1..100) return Inspection(Result.INVALID)
        if (!current()) return Inspection(Result.UNCONFIRMED)
        val github = repo.startsWith("https://github.com/")
        val base = api(uri, github)
        val releaseUrl = "$repo/releases/tag/$tag"
        val query = if (github) "?per_page=10&page=$page" else "?limit=10&page=$page"
        fun target(item: JSONObject) = publicTarget(item, releaseUrl, author, tag)

        val list = ExactRpcJson.arrayBody(read(base, query, current) ?: return Inspection(Result.UNCONFIRMED))
        if (!current()) return Inspection(Result.UNCONFIRMED)
        var item: JSONObject? = null
        for (index in 0 until list.length()) {
            val row = list.getJSONObject(index)
            if (row.opt("tag_name") != tag) continue
            if (item != null) return Inspection(Result.UNCONFIRMED)
            item = row
        }
        if (item == null) {
            if (!checkMissingTag) return Inspection(Result.ABSENT)
            var missing = false
            val raw = read(base, "/tags/$tag", current, onMissing = { missing = true })
            if (!current()) return Inspection(Result.UNCONFIRMED)
            if (missing) return Inspection(Result.TAG_NOT_FOUND)
            val release = ExactRpcJson.objectBody(raw ?: return Inspection(Result.UNCONFIRMED))
            if (!target(release)) return Inspection(Result.WRONG_TARGET)
            return Inspection(if ((exactWireInteger(release.opt("id")) ?: 0L) > 0) Result.TAG_VISIBLE else Result.UNCONFIRMED)
        }
        val id = exactWireInteger(item.opt("id")) ?: return Inspection(Result.UNCONFIRMED)
        if (id <= 0 || !target(item)) return Inspection(Result.WRONG_TARGET)
        val detail = ExactRpcJson.objectBody(read(base, "/$id", current) ?: return Inspection(Result.UNCONFIRMED))
        if (!current() || exactWireInteger(detail.opt("id")) != id || !target(detail) ||
            item.opt("name") != detail.opt("name") || item.opt("body") != detail.opt("body")) return Inspection(Result.UNCONFIRMED)
        val title = detail.opt("name") as? String ?: return Inspection(Result.UNCONFIRMED)
        val description = detail.opt("body") as? String ?: return Inspection(Result.UNCONFIRMED)
        val sameBody = description.replace("\r\n", "\n") == draft.body
        val outcome = when {
            title != draft.title -> if (sameBody) Result.TITLE else Result.BOTH
            !sameBody -> Result.BODY
            else -> Result.MATCH
        }
        return if (current()) Inspection(outcome, Observation(id, releaseUrl, author, title, description))
        else Inspection(Result.UNCONFIRMED)
    }

    internal fun api(uri: URI, github: Boolean) = if (github) URI("https://api.github.com/repos" + uri.rawPath + "/releases")
            else uri.resolve("/api/v1/repos" + uri.rawPath + "/releases")

    internal fun read(base: URI, suffix: String, current: () -> Boolean, signIn: Map<String, String> = emptyMap(),
                      onMissing: () -> Unit = {}): String? {
        val pins = route.publicPins(base.host, current) ?: return null
        val headers = mapOf("Accept" to "application/json", "Cache-Control" to "no-cache") + signIn
        route.transport.getSigned(URI("$base$suffix"), pins, 10000, headers, current).use { response ->
            if (response.status == 404) onMissing()
            if (response.status != 200) return null
            return response.readCompleteBody(LIMIT, current)?.decodeToString(throwOnInvalidSequence = true)
        }
    }

    class Received(val title: String, val magnet: String, val revision: String, val description: String, val id: Long) {
        fun changesSince(first: Received): String = when {
            magnet != first.magnet -> tr("create.public_release_listing.the_torrent_topics_changed_since_the_first",
                "The torrent topics changed since the first check. Confirm the new hashes with the sender.")
            title != first.title && description != first.description -> tr("create.public_release_listing.same_torrent_topics_the_title_and_description",
                "Same torrent topics. The title and description changed.")
            title != first.title -> tr("create.public_release_listing.same_torrent_topics_the_title_changed",
                "Same torrent topics. The title changed.")
            description != first.description -> tr("create.public_release_listing.same_torrent_topics_the_description_changed",
                "Same torrent topics. The description changed.")
            revision != first.revision -> tr("create.public_release_listing.the_release_revision_changed_compare_the_checksum",
                "The release revision changed. Compare the checksum with the sender.")
            else -> tr("create.public_release_listing.the_release_matches_the_first_check", "The release matches the first check.")
        }

        fun accepts(expected: String): Boolean = expected.isEmpty() ||
            (expected.matches(Regex("[0-9a-fA-F]{64}")) && expected.equals(revision, ignoreCase = true))
    }

    /** Read only the literal Chunks release format. Never scrape links from rendered HTML. */
    fun receive(url: String, author: String, current: () -> Boolean): Received? {
        val (uri, tag) = releaseTarget(url) ?: return null
        if (!segment.matches(author) || !current()) return null
        val base = api(uri, url.startsWith("https://github.com/"))
        fun release(path: String): JSONObject? {
            val item = ExactRpcJson.objectBody(read(base, path, current) ?: return null)
            return item.takeIf { current() && publicTarget(it, url, author, tag) }
        }
        val listed = release("/tags/$tag") ?: return null
        val id = exactWireInteger(listed.opt("id"))?.takeIf { it > 0 } ?: return null
        val title = listed.opt("name") as? String ?: return null
        val body = listed.opt("body") as? String ?: return null
        val preview = Observation(id, url, author, title, body).preview() ?: return null
        val detail = release("/$id") ?: return null
        if (!current() || exactWireInteger(detail.opt("id")) != id ||
            detail.opt("name") != title || detail.opt("body") != body) return null
        return preview
    }

    companion object {
        private const val PART = "[A-Za-z0-9_-][A-Za-z0-9_.-]{0,99}"
        internal val segment = Regex(PART)
        private val path = Regex("/$PART/$PART")

        fun releaseTarget(url: String): Pair<URI, String>? {
            val uri = repository(url.substringBeforeLast("/releases/tag/", "")) ?: return null
            val tag = url.substringAfterLast("/releases/tag/", "")
            return if (segment.matches(tag)) uri to tag else null
        }

        internal fun repository(repo: String): URI? {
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
        private val HEADER by localized { "Public share created in Chunks. Availability unverified.\n\n" }

        internal fun topic(title: String, raw: String): String? = content(title, raw)?.first

        private fun content(title: String, raw: String): Pair<String, String>? {
            if (title.isBlank() || title.length > 256 || title.codePoints().anyMatch {
                    Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt()
                } || raw.length > 8192) return null
            val body = raw.replace("\r\n", "\n")
            if (!body.startsWith(HEADER) || '\r' in body) return null
            val lines = body.removePrefix(HEADER).split('\n')
            if (lines.size < 3 || lines.any { !it.startsWith("    ") } || lines[lines.lastIndex - 1] != "    ") return null
            val description = lines.dropLast(2).joinToString("\n") { it.drop(4) }
            if (description.length > 1024 || description.contains("magnet:", ignoreCase = true) ||
                description.codePoints().anyMatch {
                    it != '\n'.code && it != '\t'.code && (Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt())
                }) return null
            val magnet = lines.last().drop(4)
            val topics = try { TorrentMagnetTopics.parse(magnet) } catch (_: IllegalArgumentException) { return null }
            val expected = listOfNotNull(topics.btih?.let { "xt=urn:btih:$it" },
                topics.btmh?.let { "xt=urn:btmh:1220$it" }).joinToString("&", prefix = "magnet:?")
            return if (magnet == expected) magnet to description else null
        }

        /** A content revision, independent of API paging and CRLF conversion. Never sent to the service. */
        fun revision(url: String, author: String, title: String, body: String): String =
            io.github.gamesbyian.chunks.storage.sha256(listOf("chunks-release-v1", url, author, title,
                body.replace("\r\n", "\n")).joinToString("\u0000").encodeToByteArray(throwOnInvalidSequence = true))

        fun body(entry: PublicShareManifest): String {
            // Indent each line as literal Markdown, including any user-provided HTML or image syntax.
            val lines = entry.description.lines() + listOf("", entry.magnet)
            return HEADER +
                lines.joinToString("\n") { "    $it" }
        }
    }
}
