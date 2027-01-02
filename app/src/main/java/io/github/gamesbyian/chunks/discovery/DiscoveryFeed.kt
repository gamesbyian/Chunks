package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import android.util.Xml
import io.github.gamesbyian.chunks.LocalTorrentLink
import io.github.gamesbyian.chunks.AddSourceScheme
import io.github.gamesbyian.chunks.engine.LocalPeerDefinition
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.time.OffsetDateTime
import java.util.Locale
import java.util.TimeZone
import io.github.gamesbyian.chunks.l10n.tr

/** The existing 8-byte digest stored for a feed's item key, without its source text. */
internal fun feedItemDigest(key: String, digest: MessageDigest = MessageDigest.getInstance("SHA-256")): String =
    digest.digest(key.toByteArray(Charsets.UTF_8)).toHexString(0, 8)

internal fun feedItemDigests(entries: List<FeedEntry>, digest: MessageDigest = MessageDigest.getInstance("SHA-256")): List<String> =
    entries.map { feedItemDigest(it.magnetIdentity ?: it.key, digest) }

/** Keep encounter order without materializing history that is older than the retained bound. */
internal fun recentFeedDigests(newest: List<String>, history: List<String>, limit: Int): List<String> =
    (newest.asSequence() + history.asSequence()).distinct().take(limit).toList()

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
    val categoryCodes: Set<String> = emptySet(),
    val terms: ListingTerms = ListingTerms()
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

/** What an indexer (Torznab) says about a listing besides its torrent. The site can change it at any time. */
data class ListingTerms(
    val files: Int? = null,
    val grabs: Int? = null,
    /** How much of the download and upload the site counts, in percent. A download of 0 is a freeleech. */
    val downloadPercent: Int? = null,
    val uploadPercent: Int? = null,
    val minimumRatio: java.math.BigDecimal? = null,
    val minimumSeedSeconds: Long? = null
) {
    val freeleech: Boolean? get() = downloadPercent?.let { it == 0 }

    /** Plain words for what differs from an ordinary listing, or was counted. */
    fun describe(): List<String> = listOfNotNull(
        when (downloadPercent) { null, 100 -> null; 0 -> "Freeleech"; else -> tr("discovery.discovery_feed.download_counts",
            "Download counts {downloadPercent}%",
            downloadPercent) },
        uploadPercent?.takeIf { it != 100 }?.let { tr("discovery.discovery_feed.upload_counts", "Upload counts {value}%", it) },
        files?.let { if (it == 1) "1 file" else tr("common.files_2", "{value} files", it) },
        grabs?.let { if (it == 1) "1 download" else tr("discovery.discovery_feed.downloads", "{value} downloads", it) },
        minimumRatio?.takeIf { it.signum() > 0 }?.let { tr("discovery.discovery_feed.minimum_ratio",
            "Minimum ratio {toPlainString}",
            it.stripTrailingZeros().toPlainString()) },
        minimumSeedSeconds?.takeIf { it > 0 }?.let { seconds ->
            tr("discovery.discovery_feed.minimum_seeding",
                "Minimum seeding {detail}",
                if (seconds >= 172_800 && seconds % 86_400 == 0L) tr("discovery.discovery_feed.days",
                "{seconds} days",
                seconds / 86_400)
            else if (seconds >= 7_200) tr("discovery.discovery_feed.hours", "{seconds} hours", (seconds + 3_599) / 3_600) else tr("discovery.discovery_feed.min",
                "{seconds} min",
                (seconds + 59) / 60))
        }
    )

    companion object {
        private val DECIMAL = Regex("[0-9]{1,6}(?:\\.[0-9]{1,6})?")
        fun decimal(raw: String): java.math.BigDecimal? = raw.trim().takeIf(DECIMAL::matches)?.toBigDecimal()
        /** A factor such as 0, 0.5 or 2, in whole percent. A fraction of a percent is never rounded to a freeleech. */
        fun percent(raw: String): Int? = decimal(raw)?.movePointRight(2)?.setScale(0, java.math.RoundingMode.CEILING)
            ?.takeIf { it <= java.math.BigDecimal(10_000) }?.toInt()
        fun count(raw: String): Int? = raw.trim().toIntOrNull()?.takeIf { it >= 0 }
    }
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
    private val fieldWhitespace = Regex("\\s+")
    private val sizeGrouping = Regex(",(?=[0-9]{3}(?![0-9]))")
    private val sizeField = Regex("^([0-9]+(?:\\.[0-9]+)?)\\s*([KMGT]?i?B|bytes?)?$", RegexOption.IGNORE_CASE)

    val NOT_A_FEED: String get() = tr("discovery.discovery_feed.this_address_did_not_return_an_rss",
        "This address did not return an RSS or Atom feed.")
    val DOCTYPE: String get() = tr("discovery.discovery_feed.this_feed_declares_a_document_type_which",
        "This feed declares a document type, which Chunks does not process for safety.")
    val TOO_LARGE: String get() = tr("discovery.discovery_feed.this_feed_is_larger_than_2_mib",
        "This feed is larger than 2 MiB. Chunks did not read it.")
    val MALFORMED: String get() = tr("discovery.discovery_feed.this_feed_could_not_be_read_its",
        "This feed could not be read: its XML is malformed.")
    val INDEXER_AUTH: String get() = tr("discovery.discovery_feed.the_indexer_refused_its_api_key_check",
        "The indexer refused its API key. Check the key in the indexer's settings, then save it again here.")
    val INDEXER_ERROR: String get() = tr("discovery.discovery_feed.the_indexer_reported_an_error_and_returned",
        "The indexer reported an error and returned no results.")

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
        var terms = ListingTerms()
    }

    private fun read(p: XmlPullParser): FeedParse {
        val dates = FeedDates()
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
                    inEntry -> readEntryField(p, name, ns, draft!!, dates)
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

    private fun readEntryField(p: XmlPullParser, name: String, ns: String, d: Draft, dates: FeedDates) {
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
            "pubdate", "published", "updated", "date" -> if (d.published == null) d.published = dates.parse(text(p))
            // Some indexers state these as plain elements as well as attributes.
            "files" -> if (ns.isEmpty()) ListingTerms.count(text(p))?.takeIf { it > 0 }?.let { d.terms = d.terms.copy(files = it) }
            "grabs" -> if (ns.isEmpty()) ListingTerms.count(text(p))?.let { d.terms = d.terms.copy(grabs = it) }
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
                "files" -> ListingTerms.count(value)?.takeIf { it > 0 }?.let { d.terms = d.terms.copy(files = it) }
                "grabs" -> ListingTerms.count(value)?.let { d.terms = d.terms.copy(grabs = it) }
                "downloadvolumefactor" -> d.terms = d.terms.copy(downloadPercent = ListingTerms.percent(value))
                "uploadvolumefactor" -> d.terms = d.terms.copy(uploadPercent = ListingTerms.percent(value))
                "minimumratio" -> d.terms = d.terms.copy(minimumRatio = ListingTerms.decimal(value))
                "minimumseedtime" -> d.terms = d.terms.copy(minimumSeedSeconds = value.toLongOrNull()?.takeIf { it in 0..315_360_000L })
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
        val title = d.title?.takeIf { it.isNotBlank() } ?: return null
        var topic: TorrentMagnetTopics? = null
        var firstMagnet: String? = null
        var link: String? = null
        var insecure = false
        var invalidMagnet = false
        fun examine(url: String, type: String?) {
            if (url.startsWith("magnet:?", true)) {
                if (firstMagnet == null) firstMagnet = url
                val magnet = magnetOf(url)
                val parsed = magnet?.let(::discoveryMagnetTopics)
                // Preserve the original URI. This proves eligibility for a later explicit Add review.
                val admitted = if (magnet == null || parsed == null) false
                    else if (parsed.btih != null) MagnetDraftCheck.inspect(magnet) is MagnetDraftCheck.Valid
                    else LocalPeerDefinition.parse(magnet) != null || LocalTorrentLink.inspect(magnet) is TorrentLinkCheck.Fetchable
                if (!admitted || parsed == null) invalidMagnet = true
                else {
                    val previous = topic
                    if (previous != null && (previous.btih != parsed.btih || previous.btmh != parsed.btmh))
                        invalidMagnet = true
                    topic = parsed
                    parsed.btih?.let(d.reportedHashes::add)
                }
            }
            if (link != null || !type.equals("application/x-bittorrent", ignoreCase = true) &&
                !url.substringBefore('?').lowercase(Locale.ROOT).endsWith(".torrent")) return
            when (val check = TorrentLinkCheck.inspect(url)) {
                is TorrentLinkCheck.Fetchable -> link = AddSourceScheme.HTTPS.canonical(url.trim())
                is TorrentLinkCheck.Problem -> if (check.kind == TorrentLinkCheck.Problem.Kind.PLAIN_HTTP) insecure = true
                TorrentLinkCheck.NotALink -> Unit
            }
        }
        for (url in d.magnetUris) examine(url, null)
        for ((url, type) in d.links) examine(url, type)
        for (url in d.ids) examine(url, null)
        val onlyV2 = topic?.takeIf { it.btih == null }?.btmh
        // A separately reported v1 digest cannot establish that a btmh belongs to a hybrid.
        // An unusable or contradictory magnet withholds both sources.
        val conflictingIdentity = invalidMagnet || d.reportedHashes.size > 1 ||
            onlyV2 != null && d.reportedHashes.isNotEmpty()
        val hash = if (conflictingIdentity) null else d.reportedHashes.singleOrNull()
        val key = hash?.let { "btih:$it" }
            ?: onlyV2?.takeUnless { conflictingIdentity }?.let { "btmh:$it" }
            ?: d.ids.lastOrNull { it.isNotBlank() }?.let { "id:" + it.take(512) }
            ?: (link ?: d.links.firstOrNull()?.first)?.let { "link:" + it.take(512) }
            ?: ("title:" + title)
        val magnet = firstMagnet.takeUnless { conflictingIdentity }
        return FeedEntry(key, title, magnet, link.takeUnless { conflictingIdentity }, hash, d.size, d.published, d.category,
            insecureLinkOnly = magnet == null && link == null && insecure && !conflictingIdentity,
            seeders = d.seeders, peers = d.peers, conflictingIdentity = conflictingIdentity, categoryCodes = d.categoryCodes,
            terms = d.terms)
    }

    private fun clean(value: String, max: Int): String =
        value.filterNot { it.isISOControl() }.replace(fieldWhitespace, " ").trim().take(max)

    internal fun magnetOf(raw: String): String? {
        val candidate = raw.trim()
        if (candidate.length > MagnetDraftCheck.MAX_LENGTH || !AddSourceScheme.MAGNET.matches(candidate)) return null
        if (candidate.any { it.isISOControl() || it == ' ' }) return null
        return AddSourceScheme.MAGNET.canonical(candidate)
    }

    /** 40 hex or 32 base32 characters to lower-case hex; anything else is unknown. */
    internal fun normalizeHash(raw: String?): String? {
        val v = raw?.trim() ?: return null
        if (v.length == 40 && v.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) return v.lowercase(Locale.ROOT)
        return TorrentMagnetTopics.decodeBase32Btih(v)
    }

    internal fun parseSize(raw: String): Long? {
        // "1,234 KB" groups thousands; "1,5 GiB" is a decimal comma.
        val normalized = raw.trim().replace(sizeGrouping, "").replace(',', '.')
        val m = sizeField.find(normalized) ?: return null
        val number = m.groupValues[1].toDoubleOrNull() ?: return null
        val unit = m.groupValues[2].uppercase(Locale.ROOT)
        val power = when (unit.firstOrNull()) { 'K' -> 1; 'M' -> 2; 'G' -> 3; 'T' -> 4; else -> 0 }
        val base = if ("I" in unit || power == 0) 1024.0 else 1000.0
        return (number * Math.pow(base, power.toDouble())).takeIf { it >= 1.0 && it < Long.MAX_VALUE.toDouble() }?.toLong()
    }

    /** The historical RSS variants retain their exact parsing rules. Mutable parsers belong to one document. */
    private class FeedDates {
        private val legacy by lazy(LazyThreadSafetyMode.NONE) {
            listOf("EEE, d MMM yyyy HH:mm:ss Z", "d MMM yyyy HH:mm:ss Z",
                "EEE, d MMM yyyy HH:mm:ss zzz", "EEE, d MMM yyyy HH:mm Z").map { pattern ->
                SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
            }
        }
        private val utc by lazy(LazyThreadSafetyMode.NONE) { TimeZone.getTimeZone("UTC") }
        private val position = ParsePosition(0)

        fun parse(raw: String): Long? {
            val value = raw.trim().takeIf { it.isNotEmpty() } ?: return null
            runCatching { return OffsetDateTime.parse(value).toInstant().toEpochMilli() }
            for (format in legacy) {
                // A parsed named zone is allowed to change this formatter's calendar.
                format.timeZone = utc
                position.index = 0
                position.errorIndex = -1
                val date = format.parse(value, position)
                if (date != null && position.index == value.length) return date.time
            }
            return null
        }
    }
}
