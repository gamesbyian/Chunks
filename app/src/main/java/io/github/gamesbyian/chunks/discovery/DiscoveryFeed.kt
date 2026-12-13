package io.github.gamesbyian.chunks.discovery

import android.util.Xml
import io.github.gamesbyian.chunks.LocalTorrentLink
import io.github.gamesbyian.chunks.MagnetDraftCheck
import io.github.gamesbyian.chunks.engine.LocalPeerDefinition
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.time.OffsetDateTime
import java.util.Locale
import java.util.TimeZone

private fun discoveryMagnetTopics(magnet: String): TorrentMagnetTopics? = try {
    TorrentMagnetTopics.parse(magnet)
} catch (_: IllegalArgumentException) {
    null
}

/**
 * One item of an RSS 2.0 or Atom feed, reduced to what Discover shows and what the
 * one existing Add review accepts (INTAKE-QUEUE-AND-POLICIES F01.05, D-DISCOVERY-20261029).
 *
 * [magnet] and [torrentLink] are private: a private feed's links can carry a passkey.
 * They live only in process memory and go nowhere except the Add review the person
 * opens. [toString] never prints them.
 */
data class FeedEntry(
    /** Legacy item key or complete btmh for a v2-only magnet. Use reviewKey for comparisons. */
    val key: String,
    val title: String,
    val magnet: String?,
    /** HTTPS link to a .torrent; plain http:// links are never kept as an Add source. */
    val torrentLink: String?,
    /** Lower-case hex BitTorrent v1 info-hash, when the feed states or the magnet carries it. */
    val infoHash: String?,
    val sizeBytes: Long?,
    val publishedAtMillis: Long?,
    val category: String?,
    /** The item offered only an http:// torrent link, which Chunks will not fetch. */
    val insecureLinkOnly: Boolean = false,
    /** Indexer-reported (Torznab) swarm counts at search time; not a live observation. */
    val seeders: Int? = null,
    val peers: Int? = null,
    val conflictingIdentity: Boolean = false,
    val categoryCodes: Set<String> = emptySet()
) {
    // A hash claim alone cannot identify the bytes behind a provider URL. Compare only
    // complete parsed magnet topics and keep a hybrid distinct from a v1-only listing.
    internal val magnetIdentity: String? = magnet?.let(::discoveryMagnetTopics)?.let { topics ->
        if (conflictingIdentity || topics.btih != infoHash) return@let null
        topics.btih?.let { hash ->
            "btih:$hash" + (topics.btmh?.let { v2 -> "/btmh:$v2" } ?: "")
        } ?: topics.btmh?.let { "btmh:$it" }
    }

    internal fun reviewKey(sourceId: String): String = magnetIdentity ?: "source:${sourceId.length}:$sourceId:$key"

    val addable: Boolean get() = magnet != null || torrentLink != null
    override fun toString(): String = "FeedEntry(private)"
}

sealed class FeedParse {
    data class Parsed(val feedTitle: String?, val entries: List<FeedEntry>, val truncated: Boolean) : FeedParse() {
        override fun toString(): String = "FeedParse.Parsed(count=${entries.size}, truncated=$truncated)"
    }
    data class Refused(val message: String) : FeedParse()
}

/**
 * Bounded RSS 2.0 / Atom reader. A document type declaration is refused before parsing
 * (no entity expansion of any kind); input above [MAX_BYTES] and more than [MAX_ENTRIES]
 * items are bounded. Nothing here performs I/O, follows a link or adds a transfer.
 */
object FeedParser {
    const val MAX_BYTES = 2 * 1024 * 1024
    const val MAX_ENTRIES = 500
    private const val MAX_TITLE = 300
    private const val MAX_FIELD = 8192

    const val NOT_A_FEED = "This address did not return an RSS or Atom feed."
    const val DOCTYPE = "This feed declares a document type, which Chunks does not process for safety."
    const val TOO_LARGE = "This feed is larger than 2 MiB. Chunks did not read it."
    const val MALFORMED = "This feed could not be read: its XML is malformed."
    const val INDEXER_AUTH = "The indexer refused its API key. Check the key in the indexer's settings, then save it again here."
    const val INDEXER_ERROR = "The indexer reported an error and returned no results."

    private const val NS_TORRENT = "http://xmlns.ezrss.it/0.1/"
    private val NS_INDEXER = setOf("http://torznab.com/schemas/2015/feed", "http://www.newznab.com/DTD/2010/feeds/attributes/")

    fun parse(bytes: ByteArray): FeedParse {
        if (bytes.size > MAX_BYTES) return FeedParse.Refused(TOO_LARGE)
        // Scan the prolog region for DTD/entity declarations: refuse rather than rely on
        // parser features, so neither external nor internal (billion-laughs) entities run.
        val head = String(bytes, 0, minOf(bytes.size, 64 * 1024), Charsets.ISO_8859_1).uppercase(Locale.ROOT)
        if ("<!DOCTYPE" in head || "<!ENTITY" in head) return FeedParse.Refused(DOCTYPE)
        val parser = Xml.newPullParser()
        return try {
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(ByteArrayInputStream(bytes), null)
            read(parser)
        } catch (_: Exception) {
            FeedParse.Refused(MALFORMED)
        }
    }

    private class Draft {
        var title: String? = null
        val links = mutableListOf<Pair<String, String?>>() // url, type
        val ids = mutableListOf<String>()
        val magnetUris = mutableListOf<String>()
        val reportedHashes = mutableSetOf<String>()
        var size: Long? = null
        var published: Long? = null
        var category: String? = null
        val categoryCodes = linkedSetOf<String>()
        var seeders: Int? = null
        var peers: Int? = null
    }

    private fun read(p: XmlPullParser): FeedParse {
        var feedTitle: String? = null
        var root: String? = null
        val entries = mutableListOf<FeedEntry>()
        var truncated = false
        var draft: Draft? = null
        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                val name = p.name.lowercase(Locale.ROOT)
                val ns = p.namespace.orEmpty()
                if (root == null) {
                    root = name
                    // Torznab/Newznab report failures as a root <error code=".." description=".."/>.
                    // The description is untrusted text and is not shown; the code selects a message.
                    if (name == "error") return FeedParse.Refused(
                        if (p.getAttributeValue(null, "code")?.toIntOrNull() in 100..102) INDEXER_AUTH else INDEXER_ERROR)
                    if (name != "rss" && name != "feed" && name != "rdf") return FeedParse.Refused(NOT_A_FEED)
                }
                val inEntry = draft != null
                when {
                    name == "item" || name == "entry" -> {
                        if (entries.size >= MAX_ENTRIES) { truncated = true; break }
                        draft = Draft()
                    }
                    !inEntry && name == "title" && feedTitle == null && p.depth <= 3 ->
                        feedTitle = clean(text(p), MAX_TITLE)
                    inEntry -> readEntryField(p, name, ns, draft!!)
                }
            } else if (event == XmlPullParser.END_TAG) {
                val name = p.name.lowercase(Locale.ROOT)
                if ((name == "item" || name == "entry") && draft != null) {
                    finish(draft)?.let(entries::add)
                    draft = null
                }
            }
            event = p.next()
        }
        if (root == null) return FeedParse.Refused(NOT_A_FEED)
        return FeedParse.Parsed(feedTitle?.takeIf { it.isNotBlank() }, entries, truncated)
    }

    private fun readEntryField(p: XmlPullParser, name: String, ns: String, d: Draft) {
        when (name) {
            "title" -> d.title = clean(text(p), MAX_TITLE)
            "link" -> {
                val href = p.getAttributeValue(null, "href")
                if (href != null) {
                    val rel = p.getAttributeValue(null, "rel")
                    if (rel == null || rel == "alternate" || rel == "enclosure")
                        d.links += href.trim() to p.getAttributeValue(null, "type")
                } else text(p).trim().takeIf { it.isNotEmpty() }?.let { d.links += it to null }
            }
            "enclosure" -> {
                p.getAttributeValue(null, "url")?.let { d.links += it.trim() to p.getAttributeValue(null, "type") }
                p.getAttributeValue(null, "length")?.toLongOrNull()?.takeIf { it > 0 }?.let { if (d.size == null) d.size = it }
            }
            "guid", "id" -> {
                val id = text(p).trim()
                // Never turn a longer magnet into an actionable prefix by cleaning it as a label.
                d.ids += if (id.startsWith("magnet:?", true)) id else clean(id, MAX_FIELD)
            }
            "magneturi" -> d.magnetUris += text(p).trim()
            "infohash" -> normalizeHash(text(p))?.let(d.reportedHashes::add)
            "contentlength" -> text(p).trim().toLongOrNull()?.takeIf { it > 0 }?.let { d.size = it }
            "size" -> parseSize(text(p))?.let { d.size = it }
            "pubdate", "published", "updated", "date" -> if (d.published == null) d.published = parseDate(text(p))
            "category" -> if (d.category == null) d.category =
                clean(p.getAttributeValue(null, "term") ?: text(p), 80).takeIf { it.isNotBlank() }
        }
        if (ns == NS_TORRENT && name == "filename" && d.title == null) d.title = clean(text(p), MAX_TITLE)
        if (name == "attr" && ns in NS_INDEXER) {
            val value = p.getAttributeValue(null, "value")?.trim().orEmpty()
            when (p.getAttributeValue(null, "name")?.lowercase(Locale.ROOT)) {
                "seeders" -> d.seeders = value.toIntOrNull()?.takeIf { it >= 0 }
                "peers" -> d.peers = value.toIntOrNull()?.takeIf { it >= 0 }
                "infohash" -> normalizeHash(value)?.let(d.reportedHashes::add)
                "magneturl" -> d.magnetUris += value
                "size" -> value.toLongOrNull()?.takeIf { it > 0 }?.let { d.size = it }
                "category" -> value.toIntOrNull()?.takeIf { it in 1..999_999 && d.categoryCodes.size < 32 }
                    ?.let { d.categoryCodes.add(it.toString()) }
            }
        }
    }

    /** Text of the current element; nested markup is skipped, never interpreted. */
    private fun text(p: XmlPullParser): String {
        val out = StringBuilder()
        val depth = p.depth
        var event = p.next()
        while (!(event == XmlPullParser.END_TAG && p.depth == depth)) {
            if (event == XmlPullParser.TEXT || event == XmlPullParser.CDSECT) {
                if (out.length <= MAX_FIELD) out.append(p.text.take(MAX_FIELD + 1 - out.length))
            }
            if (event == XmlPullParser.END_DOCUMENT) break
            event = p.next()
        }
        return out.toString()
    }

    private fun finish(d: Draft): FeedEntry? {
        val candidates = buildList {
            d.magnetUris.forEach { add(it to null) }
            addAll(d.links)
            d.ids.forEach { add(it to null) }
        }
        // Preserve the selected listing verbatim. Parsing must never fetch an exact
        // source or start peer discovery. Only Local Add can review these v2 sources.
        val magnets = candidates.map { it.first }.filter { it.startsWith("magnet:?", true) }
        val topics = magnets.mapNotNull { raw ->
            val magnet = magnetOf(raw) ?: return@mapNotNull null
            val parsed = discoveryMagnetTopics(magnet) ?: return@mapNotNull null
            val accepted = if (parsed.btih != null) MagnetDraftCheck.inspect(magnet) is MagnetDraftCheck.Valid
                else LocalPeerDefinition.parse(magnet) != null || LocalTorrentLink.inspect(magnet) is TorrentLinkCheck.Fetchable
            parsed.takeIf { accepted }
        }
        var insecure = false
        val link = candidates.firstNotNullOfOrNull { (url, type) ->
            val torrentish = type.equals("application/x-bittorrent", ignoreCase = true) ||
                url.substringBefore('?').lowercase(Locale.ROOT).endsWith(".torrent")
            if (!torrentish) return@firstNotNullOfOrNull null
            when (val check = TorrentLinkCheck.inspect(url)) {
                is TorrentLinkCheck.Fetchable -> "https://" + url.trim().substring("https://".length)
                is TorrentLinkCheck.Problem -> { if (check.message == TorrentLinkCheck.PLAIN_HTTP) insecure = true; null }
                TorrentLinkCheck.NotALink -> null
            }
        }
        val hashes = d.reportedHashes + topics.mapNotNull { it.btih }
        val exactTopics = topics.map { it.btih to it.btmh }.toSet()
        val onlyV2 = exactTopics.singleOrNull()?.takeIf { it.first == null }?.second
        // A separately reported v1 digest cannot establish that a btmh belongs to a hybrid.
        // Never silently substitute an enclosure for an unusable or ambiguous magnet.
        val conflictingIdentity = hashes.size > 1 || exactTopics.size > 1 ||
            onlyV2 != null && hashes.isNotEmpty() || topics.size != magnets.size
        val hash = if (conflictingIdentity) null else hashes.singleOrNull()
        val title = d.title?.takeIf { it.isNotBlank() } ?: return null
        val key = hash?.let { "btih:$it" }
            ?: onlyV2?.takeUnless { conflictingIdentity }?.let { "btmh:$it" }
            ?: d.ids.lastOrNull { it.isNotBlank() }?.let { "id:" + it.take(512) }
            ?: (link ?: d.links.firstOrNull()?.first)?.let { "link:" + it.take(512) }
            ?: ("title:" + title)
        val magnet = magnets.firstOrNull().takeUnless { conflictingIdentity }
        return FeedEntry(key, title, magnet, link.takeUnless { conflictingIdentity }, hash, d.size, d.published, d.category,
            insecureLinkOnly = magnet == null && link == null && insecure && !conflictingIdentity,
            seeders = d.seeders, peers = d.peers, conflictingIdentity = conflictingIdentity, categoryCodes = d.categoryCodes)
    }

    private fun clean(value: String, max: Int): String =
        value.filterNot { it.isISOControl() }.replace(Regex("\\s+"), " ").trim().take(max)

    internal fun magnetOf(raw: String): String? {
        val candidate = raw.trim()
        if (candidate.length > MagnetDraftCheck.MAX_LENGTH || !candidate.startsWith("magnet:?", ignoreCase = true)) return null
        if (candidate.any { it.isISOControl() || it == ' ' }) return null
        return "magnet:?" + candidate.substring("magnet:?".length)
    }

    /** 40 hex or 32 base32 characters to lower-case hex; anything else is unknown. */
    internal fun normalizeHash(raw: String?): String? {
        val v = raw?.trim() ?: return null
        if (v.length == 40 && v.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) return v.lowercase(Locale.ROOT)
        if (v.length == 32) {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
            var bits = 0L; var count = 0
            val out = StringBuilder()
            for (c in v.uppercase(Locale.ROOT)) {
                val i = alphabet.indexOf(c); if (i < 0) return null
                bits = (bits shl 5) or i.toLong(); count += 5
                while (count >= 4) { count -= 4; out.append("0123456789abcdef"[((bits shr count) and 0xF).toInt()]) }
            }
            return out.toString().takeIf { it.length == 40 }
        }
        return null
    }

    internal fun parseSize(raw: String): Long? {
        // "1,234 KB" groups thousands; "1,5 GiB" is a decimal comma.
        val normalized = raw.trim().replace(Regex(",(?=[0-9]{3}(?![0-9]))"), "").replace(',', '.')
        val m = Regex("^([0-9]+(?:\\.[0-9]+)?)\\s*([KMGT]?i?B|bytes?)?$", RegexOption.IGNORE_CASE)
            .find(normalized) ?: return null
        val number = m.groupValues[1].toDoubleOrNull() ?: return null
        val unit = m.groupValues[2].uppercase(Locale.ROOT)
        val power = when (unit.firstOrNull()) { 'K' -> 1; 'M' -> 2; 'G' -> 3; 'T' -> 4; else -> 0 }
        val base = if ("I" in unit || power == 0) 1024.0 else 1000.0
        return (number * Math.pow(base, power.toDouble())).takeIf { it >= 1.0 && it < Long.MAX_VALUE.toDouble() }?.toLong()
    }

    internal fun parseDate(raw: String): Long? {
        val v = raw.trim().takeIf { it.isNotEmpty() } ?: return null
        runCatching { return OffsetDateTime.parse(v).toInstant().toEpochMilli() }
        for (pattern in listOf("EEE, d MMM yyyy HH:mm:ss Z", "d MMM yyyy HH:mm:ss Z",
                "EEE, d MMM yyyy HH:mm:ss zzz", "EEE, d MMM yyyy HH:mm Z")) {
            val format = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }
            val position = ParsePosition(0)
            val date = format.parse(v, position)
            if (date != null && position.index == v.length) return date.time
        }
        return null
    }
}
