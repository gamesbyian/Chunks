package io.github.gamesbyian.chunks.media

import java.text.Normalizer
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The only data that may leave the device for a metadata lookup: a sanitized title plus typed
 * year/season/episode/creator hints. Never an infohash, magnet, tracker, path, host, raw name,
 * file inventory or credential. Construct via [MediaQuerySanitizer].
 */
class MediaLookupQuery private constructor(
    val kind: MediaKind,
    val title: String,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
    val creator: String?,
    val issue: Int?,
    /** True when typed by the user in manual search rather than derived from a transfer name. */
    val manual: Boolean,
    /** Local naming evidence of anime (absolute numbering, fansub group, Japanese script). Not identity. */
    val animeHint: Boolean = false,
    /** Checksum-valid ISBN-13 for a book (public edition identifier); never free text. */
    val isbn: String? = null
) {
    /** Stable cache identity of the outbound query (not of the transfer). */
    val canonical: String get() = listOf(kind.name, MediaText.normalize(title), year ?: "", season ?: "",
        episode ?: "", creator?.let { MediaText.normalize(it) } ?: "", issue ?: "",
        // Manual searches keep their own (shorter) negative-cache receipts.
        if (manual) "manual" else "auto").joinToString("|") + (isbn?.let { "|isbn:$it" } ?: "")

    override fun equals(other: Any?) = other is MediaLookupQuery && other.canonical == canonical && other.manual == manual
    override fun hashCode() = canonical.hashCode()
    override fun toString() = "MediaLookupQuery($canonical)"

    fun withKind(kind: MediaKind) = MediaLookupQuery(kind, title, year, season, episode, creator, issue, manual, animeHint, isbn)

    internal fun withTitle(title: String) =
        MediaLookupQuery(kind, title, year, season, episode, creator, issue, manual, animeHint, isbn)

    internal companion object {
        fun create(kind: MediaKind, title: String, year: Int?, season: Int?, episode: Int?, creator: String?,
                   issue: Int?, manual: Boolean, animeHint: Boolean = false, isbn: String? = null) =
            MediaLookupQuery(kind, title, year, season, episode, creator, issue, manual, animeHint,
                isbn?.let { Isbn.normalize(it) })
    }
}

sealed class MediaQueryDecision {
    data class Allowed(val query: MediaLookupQuery) : MediaQueryDecision()
    /** Not sent anywhere. [reason] is safe to show; it never echoes the rejected text. */
    data class Refused(val reason: String) : MediaQueryDecision()
}

object MediaQuerySanitizer {
    const val MAX_TITLE_CHARS = 100
    const val MAX_WORDS = 14

    private val lookupKinds = setOf(MediaKind.MOVIE, MediaKind.TV_SERIES, MediaKind.TV_SEASON, MediaKind.TV_EPISODE,
        MediaKind.VIDEO, MediaKind.MUSIC_ALBUM, MediaKind.AUDIOBOOK, MediaKind.BOOK, MediaKind.COMIC, MediaKind.GAME,
        MediaKind.MAGAZINE)
    /** Software names (installers, versions) are only looked up when the user searches for them. */
    private val manualKinds = lookupKinds + MediaKind.SOFTWARE

    private val sensitive = listOf(
        Regex("(?i)[a-z][a-z0-9+.-]{1,15}:/"),                      // any URL scheme
        Regex("(?i)magnet:|xt=urn|urn:btih"),
        Regex("(?i)\\b(?:passkey|announce|torrent_pass|authkey|apikey|api_key|access_token|auth_token)\\b"),
        Regex("(?i)\\b[0-9a-f]{32,}\\b"),                          // infohashes, md5/sha digests, keys
        Regex("\\b[A-Z2-7]{32}\\b"),                                // base32 infohash
        Regex("[A-Za-z0-9_-]{24,}"),                                // long opaque tokens
        Regex("\\b\\d{1,3}(?:\\.\\d{1,3}){3}\\b"),                  // IPv4
        Regex("(?i)\\b[a-z0-9-]+\\.(?:com|org|net|io|to|me|cc|tv|xyz|info|ru|se|club|site|onion|local|lan)\\b"),
        // Paths: leading slash, "//", backslash or 2+ separators ("Face/Off", "AC/DC" stay allowed).
        Regex("^/|//|\\\\|/[^/]*/"),
        Regex("\\S@\\S+\\.\\S"),                                     // emails
        Regex("%[0-9A-Fa-f]{2}"),                                   // URL-encoded content
        Regex("\\d{7,}")                                             // local/account/ID-like numbers
    )

    fun fromRecognition(r: MediaRecognition): MediaQueryDecision {
        if (r.isSensitive) return MediaQueryDecision.Refused(tr("media.media_lookup_query.adult_content_is_never_looked_up_online",
            "Adult content is never looked up online by default"))
        if (r.kind !in lookupKinds) return MediaQueryDecision.Refused(tr("media.media_lookup_query.transfers_are_not_looked_up_online",
            "{kindLabel} transfers are not looked up online",
            r.kind.label))
        if (r.confidence == MediaConfidence.NONE || r.title == null) return MediaQueryDecision.Refused(tr("media.media_lookup_query.not_enough_information_to_identify",
            "Not enough information to identify"))
        // A "Season 1-5" pack is the show itself: look up the series, not its first season.
        val multiSeason = r.kind == MediaKind.TV_SEASON && "multi-season-pack" in r.ambiguities
        val kind = if (r.kind == MediaKind.VIDEO) MediaKind.MOVIE else if (multiSeason) MediaKind.TV_SERIES else r.kind
        val leaf = r.raw.substringAfterLast('/').trim()
        val anime = r.kind.isTv && (r.absoluteEpisode != null || leaf.startsWith("[") ||
            r.title.any { Character.UnicodeScript.of(it.code).let { s -> s == Character.UnicodeScript.HIRAGANA ||
                s == Character.UnicodeScript.KATAKANA || s == Character.UnicodeScript.HAN } })
        return build(kind, r.title, r.year, r.season.takeUnless { multiSeason }, r.episode ?: r.absoluteEpisode?.takeIf { r.season != null },
            r.artist, r.issue, manual = false, animeHint = anime,
            isbn = r.isbn.takeIf { kind == MediaKind.BOOK || kind == MediaKind.AUDIOBOOK })
    }

    private val subtitleSeparator = Regex("""\s*[:–—]\s*|\s+-\s+""")
    private val internalInstallment = Regex(
        """^([\p{L}][\p{L}\p{M}'’.-]*(?:\s+[\p{L}][\p{L}\p{M}'’.-]*){1,4})\s+""" +
            """(II|III|IV|V|VI|VII|VIII|IX|X|XI|XII|[2-9]|1[0-2])\s+""" +
            """([\p{L}][\p{L}\p{M}'’.-]*(?:\s+[\p{L}][\p{L}\p{M}'’.-]*)+)$""")

    /** A title may spell a franchise ordinal before its subtitle. Keep both surrounding parts,
     * and require an explicit release year plus an exact alternative match at the provider. */
    internal fun movieAlternative(query: MediaLookupQuery): MediaLookupQuery? {
        if (query.manual || query.kind != MediaKind.MOVIE || query.year == null) return null
        val words = query.title.replace(subtitleSeparator, " ").replace(Regex("""\s+"""), " ")
        val installment = internalInstallment.matchEntire(words)
        val alternative = if (installment == null) words
            else "${installment.groupValues[1]} ${installment.groupValues[3]}"
        return query.withTitle(alternative).takeIf { it.title != query.title }
    }

    fun manual(kind: MediaKind, text: String, year: Int? = null, season: Int? = null, episode: Int? = null,
               creator: String? = null): MediaQueryDecision {
        if (kind == MediaKind.ADULT) return MediaQueryDecision.Refused(tr("media.media_lookup_query.adult_content_is_never_looked_up_online",
            "Adult content is never looked up online by default"))
        val effective = if (kind in manualKinds) kind else MediaKind.MOVIE
        return build(effective, text, year, season, episode, creator, null, manual = true)
    }

    private fun build(kind: MediaKind, rawTitle: String, year: Int?, season: Int?, episode: Int?, creator: String?,
                      issue: Int?, manual: Boolean, animeHint: Boolean = false, isbn: String? = null): MediaQueryDecision {
        val title = tidy(rawTitle) ?: return MediaQueryDecision.Refused(tr("media.media_lookup_query.search_text_is_empty",
            "Search text is empty"))
        val cleanCreator = creator?.let { tidy(it) }
        for (part in listOfNotNull(title, cleanCreator)) {
            if (part.length > MAX_TITLE_CHARS || part.split(' ').size > MAX_WORDS) return MediaQueryDecision.Refused(tr("media.media_lookup_query.search_text_is_too_long",
                "Search text is too long"))
            if (sensitive.any { it.containsMatchIn(part) }) return MediaQueryDecision.Refused(tr("media.media_lookup_query.search_text_looks_like_a_link_path",
                "Search text looks like a link, path, address or secret"))
        }
        if (year != null && year !in 1870..2100) return MediaQueryDecision.Refused(tr("media.media_lookup_query.year_out_of_range",
            "Year out of range"))
        return MediaQueryDecision.Allowed(MediaLookupQuery.create(kind, title, year, season?.takeIf { it in 0..99 },
            episode?.takeIf { it in 0..9999 }, cleanCreator, issue, manual, animeHint, isbn))
    }

    private fun tidy(s: String): String? = Normalizer.normalize(s, Normalizer.Form.NFC)
        .filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }
        .replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() }
}

/** Comparison-only text normalization. Display values always keep the original script and accents. */
object MediaText {
    private val romanInstallments = setOf("ii", "iii", "iv", "v", "vi", "vii", "viii", "ix", "x", "xi", "xii")
    private val articles = setOf("the", "a", "an", "le", "la", "les", "der", "die", "das", "el", "il", "los")

    fun normalize(s: String): String {
        val folded = Normalizer.normalize(s, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT).replace("&", " and ").replace("'", "").replace("’", "")
        return folded.replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim().replace(Regex("\\s+"), " ")
    }

    fun withoutArticle(normalized: String): String {
        val first = normalized.substringBefore(' ')
        return if (first in articles && normalized.contains(' ')) normalized.substringAfter(' ') else normalized
    }

    /** 0..1 similarity on comparison forms; exact (article-insensitive) equality scores 1. */
    fun similarity(a: String, b: String): Double {
        val x = withoutArticle(normalize(a)); val y = withoutArticle(normalize(b))
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y) return 1.0
        val lev = 1.0 - levenshtein(x, y).toDouble() / maxOf(x.length, y.length)
        val tx = x.split(' ').toSet(); val ty = y.split(' ').toSet()
        val jac = tx.intersect(ty).size.toDouble() / tx.union(ty).size
        // Numbers are disambiguating (sequels, years in titles): mismatched numerals cap similarity.
        val nx = Regex("\\d+").findAll(x).map { it.value.trimStart('0') }.toSet()
        val ny = Regex("\\d+").findAll(y).map { it.value.trimStart('0') }.toSet()
        val rx = tx.intersect(romanInstallments)
        val ry = ty.intersect(romanInstallments)
        val score = maxOf(lev, jac)
        return if (nx != ny || rx.isNotEmpty() && ry.isNotEmpty() && rx != ry) minOf(score, 0.6) else score
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a.length > 200 || b.length > 200) return maxOf(a.length, b.length)
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }
}
