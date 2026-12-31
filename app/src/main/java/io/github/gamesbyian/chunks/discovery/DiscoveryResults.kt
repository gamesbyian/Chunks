package io.github.gamesbyian.chunks.discovery

import androidx.compose.runtime.mutableStateMapOf
import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** What one feed's last manual or scheduled refresh produced, held in process memory only. */
internal sealed class FeedRefreshState {
    object Refreshing : FeedRefreshState()
    data class Updated(
        val feedTitle: String?,
        val entries: List<FeedEntry>,
        val atMillis: Long,
        val truncated: Boolean,
        val authority: FeedSubscriptionStore.SourceTicket? = null,
        // Positions belong to this exact observation. An identical magnet elsewhere can fail its rule.
        val watchMatches: Set<Int> = emptySet()
    ) : FeedRefreshState() {
        override fun toString(): String = "FeedRefreshState.Updated(count=${entries.size}, truncated=$truncated)"
    }
    /** [previous] keeps the last good list visible, labelled as older, after a failed refresh. */
    data class Failed(
        val message: String,
        val previous: Updated?,
        val authority: FeedSubscriptionStore.SourceTicket? = null
    ) : FeedRefreshState()
}

internal fun FeedRefreshState?.fromCurrentSource(sub: FeedSubscription): FeedRefreshState? {
    val authority = when (this) {
        is FeedRefreshState.Updated -> authority
        is FeedRefreshState.Failed -> authority
        else -> null
    }
    return takeIf { authority == null || (authority.current && authority.source == sub) }
}

/** A single provider's facts and authority travel together through comparison and Add review. */
internal data class DiscoverListing(
    val entry: FeedEntry,
    val label: String,
    val host: String,
    val snapshot: FeedRefreshState.Updated,
    val earlier: Boolean,
    val authority: FeedSubscriptionStore.SourceTicket?,
    val reviewKey: String,
    val watchMatch: Boolean = false,
    val subscriptionId: String? = null
) {
    override fun toString(): String = "DiscoverListing(private)"
}

internal data class DiscoverRow(val key: String, val listings: List<DiscoverListing>) {
    val preferred = listings.maxBy { listing ->
        when {
            listing.entry.magnet != null -> 2
            listing.entry.torrentLink != null -> 1
            else -> 0
        }
    }
    val entry get() = preferred.entry
    val feedLabels get() = listings.map { it.label }.distinct()
    val authority get() = preferred.authority
    val reviewKey get() = preferred.reviewKey
    override fun toString(): String = "DiscoverRow(private)"
}

/**
 * Release attributes read from a title alone (F06.14). Each is what the title *says*, not a
 * property of the bytes: a title can be wrong, and an attribute the title omits is unknown.
 */
object ReleaseTags {
    data class Tags(val resolution: Int?, val codec: Codec?, val source: Source?, val hdr: Boolean,
        val languages: Set<Language> = emptySet(), val episodes: Set<Pair<Int, Int>> = emptySet(),
        val audio: Set<Audio> = emptySet()) {
        fun summary(): String? = listOfNotNull(resolution?.let { if (it == 2160) "2160p (4K)" else "${it}p" },
            codec?.label, source?.label, if (hdr) "HDR" else null,
            audio.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.label },
            languages.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.label }).joinToString(" · ").ifEmpty { null }
    }

    /** Languages a release title names; "multi" means several audio tracks, not which ones. */
    enum class Language(private val labelMessage: Message, val words: Set<String>) {
        ENGLISH(message("discovery.discovery_results.english", "English"), setOf("english", "eng")),
        FRENCH(message("discovery.discovery_results.french", "French"), setOf("french", "vff", "vfq", "truefrench")),
        GERMAN(message("discovery.discovery_results.german", "German"), setOf("german", "ger")),
        SPANISH(message("discovery.discovery_results.spanish", "Spanish"), setOf("spanish", "castellano", "latino")),
        ITALIAN(message("discovery.discovery_results.italian", "Italian"), setOf("italian", "ita")),
        PORTUGUESE(message("discovery.discovery_results.portuguese", "Portuguese"), setOf("portuguese")),
        RUSSIAN(message("discovery.discovery_results.russian", "Russian"), setOf("russian", "rus")),
        JAPANESE(message("discovery.discovery_results.japanese", "Japanese"), setOf("japanese", "jpn")),
        KOREAN(message("discovery.discovery_results.korean", "Korean"), setOf("korean", "kor")),
        CHINESE(message("discovery.discovery_results.chinese", "Chinese"), setOf("chinese", "mandarin", "cantonese")),
        HINDI(message("discovery.discovery_results.hindi", "Hindi"), setOf("hindi")),
        MULTI(message("discovery.discovery_results.multiple_languages", "Multiple languages"), setOf("multi", "multilang", "dual"));
        val label: String get() = labelMessage.text
    }

    enum class Audio(private val labelMessage: Message, vararg val aliases: String) {
        AAC(Message { "AAC" }, "aac"), AC3(Message { "AC-3" }, "ac3"), EAC3(message("discovery.discovery_results.dolby_digital_plus", "Dolby Digital Plus"), "ddp", "eac3"),
        DTS(Message { "DTS" }, "dts"), TRUEHD(message("discovery.discovery_results.truehd", "TrueHD"), "truehd"), FLAC(Message { "FLAC" }, "flac"),
        OPUS(message("discovery.discovery_results.opus", "Opus"), "opus"), MP3(Message { "MP3" }, "mp3"), ATMOS(message("discovery.discovery_results.atmos", "Atmos"), "atmos");
        val label: String get() = labelMessage.text
    }

    // Release names often attach the channel count directly, as in DDP5.1.
    private val audioToken = Regex("(?<![a-z0-9])(e-?ac-?3|ac-?3|ddp|aac|dts|truehd|flac|opus|mp3|atmos)(?:[12567][.][01])?(?![a-z0-9])")

    enum class Codec(private val labelMessage: Message, val words: Set<String>) {
        HEVC(Message { "H.265/HEVC" }, setOf("x265", "h265", "hevc")),
        H264(Message { "H.264/AVC" }, setOf("x264", "h264", "avc")),
        AV1(Message { "AV1" }, setOf("av1")),
        XVID(message("discovery.discovery_results.xvid_divx", "XviD/DivX"), setOf("xvid", "divx"));
        val label: String get() = labelMessage.text
    }

    enum class Source(private val labelMessage: Message, val words: Set<String>) {
        WEB(Message { "WEB" }, setOf("web", "webdl", "webrip")),
        BLURAY(message("discovery.discovery_results.blu_ray", "Blu-ray"), setOf("bluray", "bdrip", "brrip", "bdremux", "bd")),
        HDTV(Message { "HDTV" }, setOf("hdtv", "pdtv")),
        DVD(Message { "DVD" }, setOf("dvd", "dvdrip", "dvdr")),
        CAM(message("discovery.discovery_results.cam_telesync", "CAM/telesync"), setOf("cam", "camrip", "hdcam", "ts", "hdts", "telesync", "telecine"));
        val label: String get() = labelMessage.text
    }

    val RESOLUTIONS = listOf(360, 480, 540, 576, 720, 1080, 1440, 2160, 4320)
    private val wordBoundary = Regex("[^a-z0-9]+")
    private val resolutionToken = Regex("(\\d{3,4})p")
    private val episodeTag = Regex("(?i)(?<![a-z0-9])(?:s(\\d{1,3})e|(\\d{1,3})x)(\\d{1,3})(?![a-z0-9])")

    /** Words split at anything that is not a letter or digit; "H.265" and "WEB-DL" are joined. */
    private fun words(lowercaseTitle: String): List<String> {
        val raw = lowercaseTitle.split(wordBoundary).filter { it.isNotEmpty() }
        val out = ArrayList<String>(raw.size)
        var i = 0
        while (i < raw.size) {
            val w = raw[i]; val next = raw.getOrNull(i + 1)
            when {
                (w == "h" || w == "x") && (next == "264" || next == "265") -> { out += w + next; i += 2 }
                w == "web" && next == "dl" -> { out += "webdl"; i += 2 }
                w == "dolby" && next == "vision" -> { out += "dv"; i += 2 }
                else -> { out += w; i++ }
            }
        }
        return out
    }

    fun resolution(word: String): Int? = when (word) {
        "4k", "uhd" -> 2160
        else -> resolutionToken.matchEntire(word)?.groupValues?.get(1)?.toInt()?.takeIf { it in RESOLUTIONS }
    }

    fun of(title: String): Tags {
        val lowercase = title.lowercase(Locale.ROOT)
        val w = words(lowercase)
        // The highest stated resolution: a title may mention an upscale source.
        return Tags(
            resolution = w.mapNotNull(::resolution).maxOrNull(),
            codec = Codec.entries.firstOrNull { c -> w.any { it in c.words } },
            source = Source.entries.firstOrNull { s -> w.any { it in s.words } },
            hdr = w.any { it == "hdr" || it == "hdr10" || it == "hdr10plus" || it == "dv" },
            audio = audioToken.findAll(lowercase).mapNotNull { match ->
                val alias = match.groupValues[1].replace("-", "")
                Audio.entries.firstOrNull { alias in it.aliases }
            }.toSet(),
            languages = Language.entries.filter { l -> w.any { it in l.words } }.toSet(),
            episodes = episodeTag.findAll(title).map { match ->
                val season = match.groupValues[1].ifEmpty { match.groupValues[2] }
                season.toInt() to match.groupValues[3].toInt()
            }.toSet())
    }
}

/**
 * Explainable result filter for voluntarily configured feeds (F06.14): every plain word must
 * appear in the title (case-insensitive) and a word starting with `-` excludes titles containing
 * it. Release terms read the title's stated attributes: `min:720p`, `max:1080p`, `res:1080p`,
 * `codec:hevc`, `source:web`, `hdr:yes` / `hdr:no`, `lang:french` and the feed-stated `age:7d` (also `h`, `w`),
 * each negatable as `-codec:x264`. An attribute that is not stated never satisfies a required term. Filtering never changes,
 * renames or adds anything.
 */
data class DiscoveryFilter(
    val include: List<String>,
    val exclude: List<String>,
    val terms: List<Term> = emptyList(),
    /** Release terms that were not understood; they are shown and ignored. */
    val invalid: List<String> = emptyList()
) {
    sealed class Term(val negated: Boolean) {
        class MinResolution(val p: Int, negated: Boolean) : Term(negated)
        class MaxResolution(val p: Int, negated: Boolean) : Term(negated)
        class Resolution(val p: Int, negated: Boolean) : Term(negated)
        class AudioIs(val audio: ReleaseTags.Audio, negated: Boolean) : Term(negated)
        class CodecIs(val codec: ReleaseTags.Codec, negated: Boolean) : Term(negated)
        class SourceIs(val source: ReleaseTags.Source, negated: Boolean) : Term(negated)
        class Hdr(val wanted: Boolean, negated: Boolean) : Term(negated)
        class LanguageIs(val language: ReleaseTags.Language, negated: Boolean) : Term(negated)
        /** Published within [millis] of now, by the feed's own date. */
        class Publication(val start: Long, val endExclusive: Long, val label: String, negated: Boolean) : Term(negated)
        class Age(val millis: Long, val text: String, negated: Boolean) : Term(negated)
        class Category(val value: String, negated: Boolean) : Term(negated)
        class Provider(val host: String, negated: Boolean) : Term(negated)
        class Size(val bytes: Long, val text: String, val minimum: Boolean, negated: Boolean) : Term(negated)
        class Seeders(val count: Int, negated: Boolean) : Term(negated)
        class Freeleech(val wanted: Boolean, negated: Boolean) : Term(negated)
        class Files(val count: Int, val minimum: Boolean, negated: Boolean) : Term(negated)
        class Grabs(val count: Int, negated: Boolean) : Term(negated)
        class Season(val number: Int, negated: Boolean) : Term(negated)
        class Episode(val number: Int, val season: Int?, negated: Boolean) : Term(negated)
        class TitlePattern(val expression: Pattern, val text: String, negated: Boolean) : Term(negated)

        /** True, false, or null when the title (or, for age, the feed) does not state the attribute. */
        internal fun holds(tags: () -> ReleaseTags.Tags, title: String, entry: FeedEntry?, host: String?,
            publishedAtMillis: Long?, now: Long?): Boolean? = when (this) {
            is MinResolution -> tags().resolution?.let { it >= p }
            is MaxResolution -> tags().resolution?.let { it <= p }
            is Resolution -> tags().resolution?.let { it == p }
            is AudioIs -> tags().audio.takeIf { it.isNotEmpty() }?.contains(audio)
            is CodecIs -> tags().codec?.let { it == codec }
            is SourceIs -> tags().source?.let { it == source }
            // HDR is only ever stated, never denied, by a title.
            is Hdr -> tags().hdr == wanted
            // Most titles name no language; that is unknown, not "not this language".
            is LanguageIs -> tags().languages.takeIf { it.isNotEmpty() }?.contains(language)
            // A date in the future (clock skew) counts as just published.
            is Publication -> publishedAtMillis?.let { it >= start && it < endExclusive }
            is Age -> if (publishedAtMillis == null || now == null) null else now - publishedAtMillis <= millis
            is Category -> entry?.let { item ->
                if (item.categoryCodes.isEmpty() && item.category == null) null
                else item.category.equals(value, ignoreCase = true) ||
                    item.categoryCodes.any { it.equals(value, ignoreCase = true) }
            }
            is Provider -> host?.equals(this.host, ignoreCase = true)
            is Size -> entry?.sizeBytes?.let { if (minimum) it >= bytes else it <= bytes }
            is Seeders -> entry?.seeders?.let { it >= count }
            is Freeleech -> entry?.terms?.freeleech?.let { it == wanted }
            is Files -> entry?.terms?.files?.let { if (minimum) it >= count else it <= count }
            is Grabs -> entry?.terms?.grabs?.let { it >= count }
            is Season -> tags().episodes.takeIf { it.isNotEmpty() }?.any { it.first == number }
            is Episode -> tags().episodes.takeIf { it.isNotEmpty() }?.any {
                it.second == number && (season == null || season == it.first)
            }
            is TitlePattern -> expression.matcher(title).find()
        }

        fun describe(): String = when (this) {
            is MinResolution -> tr("discovery.discovery_results.resolution_p_or_higher", "resolution {p}p or higher", p)
            is MaxResolution -> tr("discovery.discovery_results.resolution_p_or_lower", "resolution {p}p or lower", p)
            is Resolution -> tr("discovery.discovery_results.resolution_p", "resolution {p}p", p)
            is AudioIs -> tr("discovery.discovery_results.audio", "audio {audioLabel}", audio.label)
            is CodecIs -> tr("discovery.discovery_results.codec", "codec {codecLabel}", codec.label)
            is SourceIs -> tr("discovery.discovery_results.source", "source {sourceLabel}", source.label)
            is Hdr -> if (wanted) "HDR" else tr("discovery.discovery_results.no_hdr", "no HDR")
            is LanguageIs -> tr("discovery.discovery_results.language", "language {languageLabel}", language.label)
            is Publication -> tr("discovery.discovery_results.published_utc", "published {label} (UTC)", label)
            is Age -> tr("discovery.discovery_results.published_in_the_last", "published in the last {text}", text)
            is Category -> tr("discovery.discovery_results.category", "category {value}", value)
            is Provider -> tr("discovery.discovery_results.provider", "provider {host}", host)
            is Size -> if (minimum) tr("discovery.discovery_results.size_at_least", "size at least {text}", text) else tr("discovery.discovery_results.size_at_most", "size at most {text}", text)
            is Seeders -> tr("discovery.discovery_results.at_least_seeders", "at least {count} seeders", count)
            is Freeleech -> if (wanted) "freeleech" else tr("discovery.discovery_results.a_download_that_counts", "a download that counts")
            is Files -> tr("discovery.discovery_results.at_least_files",
                "at {minimum, select, yes {least} other {most}} {count} files",
                minimum, count)
            is Grabs -> tr("discovery.discovery_results.at_least_downloads", "at least {count} downloads", count)
            is Season -> tr("discovery.discovery_results.season", "season {number}", number)
            is Episode -> season?.let { tr("discovery.discovery_results.season_episode", "season {value} episode {number}", it, number) } ?: tr("discovery.discovery_results.episode",
                "episode {number}",
                number)
            is TitlePattern -> tr("discovery.discovery_results.title_matching", "title matching {text}", text)
        }

        internal fun accepts(held: Boolean?): Boolean = if (negated) held != true else held == true

        /** Explain a failed term using the same observation that rejected it. */
        internal fun whyRejected(held: Boolean?): String =
            when {
                negated -> tr("discovery.discovery_results.excluded", "excluded: {describe}", describe())
                held == null && (this is Age || this is Publication) -> tr("discovery.discovery_results.the_feed_does_not_state_when_it",
                    "the feed does not state when it was published")
                held == null && this is Provider -> tr("discovery.discovery_results.the_provider_is_unknown", "the provider is unknown")
                held == null && (this is Category || this is Size || this is Seeders || this is Freeleech ||
                    this is Files || this is Grabs) ->
                    tr("discovery.discovery_results.the_listing_does_not_state_its",
                        "the listing does not state its {attribute}",
                        attribute())
                held == null -> tr("discovery.discovery_results.the_title_does_not_state_its",
                    "the title does not state its {attribute}",
                    attribute())
                else -> "not ${describe()}"
            }

        private fun attribute() = when (this) {
            is MinResolution, is MaxResolution, is Resolution -> "resolution"
            is AudioIs -> tr("discovery.discovery_results.audio_format", "audio format")
            is CodecIs -> "codec"
            is SourceIs -> "source"
            is Hdr -> "HDR"
            is LanguageIs -> "language"
            is Age, is Publication -> "date"
            is Category -> "category"
            is Provider -> "provider"
            is Size -> "size"
            is Seeders -> tr("discovery.discovery_results.seeder_count", "seeder count")
            is Freeleech -> tr("discovery.discovery_results.download_cost", "download cost")
            is Files -> tr("discovery.discovery_results.file_count", "file count")
            is Grabs -> tr("discovery.discovery_results.download_count", "download count")
            is Season -> "season"
            is Episode -> "episode"
            is TitlePattern -> "title"
        }
    }

    fun matches(title: String): Boolean = firstFailure(title, null, null, null, null, { _, _ -> Unit }, { _, _ -> Unit }) == null
    fun matches(entry: FeedEntry, now: Long, host: String? = null): Boolean =
        firstFailure(entry.title, entry.publishedAtMillis, now, entry, host, { _, _ -> Unit }, { _, _ -> Unit }) == null
    fun explain(entry: FeedEntry, now: Long, host: String? = null): String? =
        explain(entry.title, entry.publishedAtMillis, now, entry, host)

    /** Null when the item passes; otherwise the first reason it is hidden, in plain words. */
    fun explain(title: String, publishedAtMillis: Long? = null, now: Long? = null): String? =
        explain(title, publishedAtMillis, now, null, null)

    private fun explain(title: String, publishedAtMillis: Long?, now: Long?, entry: FeedEntry?, host: String?): String? =
        firstFailure(title, publishedAtMillis, now, entry, host,
            { word, excluded -> if (excluded) "contains \"$word\"" else "missing \"$word\"" }, Term::whyRejected)

    private inline fun <T : Any> firstFailure(
        title: String, publishedAtMillis: Long?, now: Long?, entry: FeedEntry?, host: String?,
        wordFailure: (String, Boolean) -> T, termFailure: (Term, Boolean?) -> T
    ): T? {
        if (include.isNotEmpty() || exclude.isNotEmpty()) {
            val t = title.lowercase(Locale.ROOT)
            include.firstOrNull { it !in t }?.let { return wordFailure(it, false) }
            exclude.firstOrNull { it in t }?.let { return wordFailure(it, true) }
        }
        if (terms.isEmpty()) return null
        val tags by lazy(LazyThreadSafetyMode.NONE) { ReleaseTags.of(title) }
        val readTags = { tags }
        for (term in terms) {
            val held = term.holds(readTags, title, entry, host, publishedAtMillis, now)
            if (!term.accepts(held)) return termFailure(term, held)
        }
        return null
    }

    val isEmpty: Boolean get() = include.isEmpty() && exclude.isEmpty() && terms.isEmpty()

    /** The whole filter in plain words, so a person can see what it will keep and hide. */
    fun describe(): String? {
        if (isEmpty) return null
        val keep = include.map { "\"$it\"" } + terms.filterNot { it.negated }.map { it.describe() }
        val hide = exclude.map { "\"$it\"" } + terms.filter { it.negated }.map { it.describe() }
        return listOfNotNull(
            keep.takeIf { it.isNotEmpty() }?.let { tr("discovery.discovery_results.showing_listings_with",
                "Showing listings with {value}",
                it.joinToString(", ")) },
            hide.takeIf { it.isNotEmpty() }?.let { tr("discovery.discovery_results.hiding", "Hiding {value}", it.joinToString(", ")) }
        ).joinToString(". ") +
            if (terms.any { !it.negated }) tr("discovery.discovery_results.listings_with_unknown_required_attributes_are_hidden",
                ". Listings with unknown required attributes are hidden.") else "."
    }

    companion object {
        private val KEYS = setOf("min", "max", "res", "codec", "audio", "source", "hdr", "age", "lang", "category",
            "provider", "minsize", "maxsize", "minseeds", "freeleech", "minfiles", "maxfiles", "mingrabs", "season", "episode", "regex")
        private val sizeToken = Regex("[0-9]{1,12}(?:\\.[0-9]{1,3})?[kmgt]?i?b")
        private val exactEpisode = Regex("s(\\d{1,3})e(\\d{1,3})")
        private val countedRepetition = Regex("\\{[0-9]")
        private val queryWhitespace = Regex("\\s+")
        private val relativeAge = Regex("([1-9][0-9]{0,3})([hdw])")
        private const val HOUR = 3_600_000L

        // Keep the existing reserved key so saved literal title searches retain their meaning.
        private val calendar = Regex("([0-9]{4}-[0-9]{2}-[0-9]{2})(?:[.][.]([0-9]{4}-[0-9]{2}-[0-9]{2}))?")

        private fun publication(value: String, negated: Boolean): Term.Publication? {
            val match = calendar.matchEntire(value) ?: return null
            return try {
                val first = java.time.LocalDate.parse(match.groupValues[1])
                val last = match.groups[2]?.let { java.time.LocalDate.parse(it.value) } ?: first
                if (first.year == 0 || last < first) return null
                val label = if (last == first) tr("discovery.discovery_results.on", "on {first}", first) else tr("discovery.discovery_results.from_through",
                    "from {first} through {last}",
                    first, last)
                Term.Publication(first.toEpochDay() * 24 * HOUR, last.plusDays(1).toEpochDay() * 24 * HOUR, label, negated)
            } catch (_: java.time.DateTimeException) {
                null
            }
        }

        fun parse(text: String): DiscoveryFilter {
            val words = text.take(200).split(queryWhitespace).filter { it.isNotEmpty() }
            val include = ArrayList<String>(); val exclude = ArrayList<String>()
            val terms = ArrayList<Term>(); val invalid = ArrayList<String>()
            for (word in words) {
                val negated = word.startsWith("-")
                val raw = if (negated) word.substring(1) else word
                val body = raw.lowercase(Locale.ROOT)
                if (body.isEmpty()) continue
                val key = body.substringBefore(':', "")
                if (key !in KEYS) { if (negated) exclude += body else include += body; continue }
                val value = (if (key == "regex") raw else body).substringAfter(':')
                val term = term(key, value, negated)
                if (term == null) invalid += word else terms += term
            }
            return DiscoveryFilter(include, exclude, terms, invalid)
        }

        private fun term(key: String, value: String, negated: Boolean): Term? = when (key) {
            "min" -> ReleaseTags.resolution(value)?.let { Term.MinResolution(it, negated) }
            "max" -> ReleaseTags.resolution(value)?.let { Term.MaxResolution(it, negated) }
            "res" -> ReleaseTags.resolution(value)?.let { Term.Resolution(it, negated) }
            "audio" -> ReleaseTags.Audio.entries.firstOrNull { value in it.aliases }
                ?.let { Term.AudioIs(it, negated) }
            "codec" -> ReleaseTags.Codec.entries.firstOrNull { value in it.words || value == it.name.lowercase(Locale.ROOT) }
                ?.let { Term.CodecIs(it, negated) }
            "source" -> ReleaseTags.Source.entries.firstOrNull { value in it.words || value == it.name.lowercase(Locale.ROOT) }
                ?.let { Term.SourceIs(it, negated) }
            "age" -> relativeAge.matchEntire(value)?.let { m ->
                val n = m.groupValues[1].toLong()
                val (unit, name) = when (m.groupValues[2]) { "h" -> HOUR to "hour"; "d" -> 24 * HOUR to "day"; else -> 168 * HOUR to "week" }
                (n * unit).takeIf { it <= 366 * 24 * HOUR }?.let { Term.Age(it, if (n == 1L) name else "$n ${name}s", negated) }
            } ?: publication(value, negated)
            "lang" -> ReleaseTags.Language.entries.firstOrNull { value in it.words || value == it.name.lowercase(Locale.ROOT) }
                ?.let { Term.LanguageIs(it, negated) }
            "hdr" -> when (value) { "yes", "on" -> Term.Hdr(true, negated); "no", "off" -> Term.Hdr(false, negated); else -> null }
            "category" -> value.replace('_', ' ').takeIf { it.isNotBlank() }?.let { Term.Category(it, negated) }
            "provider" -> value.takeIf { it.isNotBlank() }?.let { Term.Provider(it, negated) }
            "minsize", "maxsize" -> value.takeIf(sizeToken::matches)?.let(FeedParser::parseSize)
                ?.let { Term.Size(it, value, minimum = key == "minsize", negated = negated) }
            "minseeds" -> value.toIntOrNull()?.takeIf { it >= 0 }?.let { Term.Seeders(it, negated) }
            "freeleech" -> when (value) { "yes", "on" -> Term.Freeleech(true, negated); "no", "off" -> Term.Freeleech(false, negated); else -> null }
            "minfiles", "maxfiles" -> value.toIntOrNull()?.takeIf { it > 0 }?.let { Term.Files(it, key == "minfiles", negated) }
            "mingrabs" -> value.toIntOrNull()?.takeIf { it >= 0 }?.let { Term.Grabs(it, negated) }
            "season" -> value.toIntOrNull()?.takeIf { it in 0..999 }?.let { Term.Season(it, negated) }
            "episode" -> exactEpisode.matchEntire(value)?.let {
                Term.Episode(it.groupValues[2].toInt(), it.groupValues[1].toInt(), negated)
            } ?: value.toIntOrNull()?.takeIf { it in 0..999 }?.let { Term.Episode(it, null, negated) }
            "regex" -> if (value.isBlank() || value.length > 100 || countedRepetition.containsMatchIn(value)) null else try {
                Term.TitlePattern(Pattern.compile(value, Pattern.CASE_INSENSITIVE), value, negated)
            } catch (_: PatternSyntaxException) { null }
            else -> null
        }
    }
}

enum class DiscoverSort(private val labelMessage: Message) {
    NEWEST(message("discovery.discovery_results.newest", "Newest")), SEEDERS(message("discovery.discovery_results.most_seeders", "Most seeders")), SMALLEST(message("discovery.discovery_results.smallest", "Smallest")), LARGEST(message("discovery.discovery_results.largest", "Largest")), TITLE(message("discovery.discovery_results.title_a_z",
        "Title A–Z")),
    BEST_SEEDS(message("discovery.discovery_results.most_seeders_across_listings", "Most seeders across listings")), BEST_PEERS(message("discovery.discovery_results.most_peers_across_listings",
        "Most peers across listings")),
    HOSTS(message("discovery.discovery_results.most_hosts_in_latest_results", "Most hosts in latest results"));
    val label: String get() = labelMessage.text
}

internal enum class ListingGroupFilter(private val labelMessage: Message) {
    ALL(message("common.any", "Any")), MULTIPLE(message("discovery.discovery_results.several_subscriptions", "Several subscriptions")), SIZE_DISAGREEMENT(message("discovery.discovery_results.different_reported_sizes",
        "Different reported sizes")),
    SAME_SIZE(message("discovery.discovery_results.same_size_across_latest_hosts", "Same size across latest hosts"));
    val label: String get() = labelMessage.text

    fun exclusion(listings: List<DiscoverListing>): String? = when (this) {
        ALL -> null
        SAME_SIZE -> {
            val latest = listings.filterNot { it.earlier }
            when {
                latestHostCount(latest) < 2 -> tr("discovery.discovery_results.fewer_than_two_hosts_in_latest_matching",
                    "fewer than two hosts in latest matching results")
                latest.any { (it.entry.sizeBytes ?: 0L) <= 0L } -> tr("discovery.discovery_results.missing_size_in_latest_matching_results",
                    "missing size in latest matching results")
                latest.any { it.entry.sizeBytes != latest.first().entry.sizeBytes } -> tr("discovery.discovery_results.different_sizes_in_latest_matching_results",
                    "different sizes in latest matching results")
                else -> null
            }
        }
        MULTIPLE -> if (listings.mapNotNull { it.subscriptionId }.distinct().size < 2)
            tr("discovery.discovery_results.fewer_than_two_matching_subscriptions", "fewer than two matching subscriptions") else null
        SIZE_DISAGREEMENT -> if (listings.mapNotNull { it.entry.sizeBytes }.distinct().size < 2)
            tr("discovery.discovery_results.no_size_disagreement_among_matching_listings", "no size disagreement among matching listings") else null
    }
}

/** Count hostnames, never credentials, aliases, ports or repeated subscriptions. */
internal fun latestHostCount(listings: List<DiscoverListing>): Int = listings.asSequence()
    .filterNot { it.earlier }.map { it.host.trimEnd('.').lowercase() }.filter { it.isNotBlank() }.distinct().count()

internal enum class DiscoverySourceFilter(private val labelMessage: Message) {
    ALL(message("discovery.discovery_results.all_sources", "All sources")), MAGNET(message("discovery.discovery_results.magnets", "Magnets")), V1(message("discovery.discovery_results.v1_only", "V1 only")), V2(message("discovery.discovery_results.v2_only", "V2 only")), HYBRID(message("discovery.discovery_results.hybrid", "Hybrid")),
    FILE(message("discovery.discovery_results.torrent_link_only", "Torrent link only")), UNAVAILABLE(message("common.unavailable", "Unavailable"));
    val label: String get() = labelMessage.text

    fun accepts(entry: FeedEntry): Boolean {
        val topics = entry.magnetIdentity
        return when (this) {
            ALL -> true
            MAGNET -> topics != null
            V1 -> topics != null && topics.startsWith("btih:") && '/' !in topics
            V2 -> topics?.startsWith("btmh:") == true
            HYBRID -> topics?.contains("/btmh:") == true
            FILE -> entry.magnet == null && entry.torrentLink != null && !entry.conflictingIdentity
            UNAVAILABLE -> !entry.addable || entry.conflictingIdentity
        }
    }
}

internal object DiscoveryResults {
    val feeds = DiscoveryRequests()
    val searches = DiscoveryRequests()

    /** Subscription id → last feed refresh. Process memory only; turning Discovery off clears it. */
    val states = feeds.states
    /** Indexer id → result of the current search ([searchQuery]); cleared with the search. */
    val searchStates = searches.states
    val requestedPage = androidx.compose.runtime.mutableStateOf<IndexerPage?>(null)
    val searchQuery = androidx.compose.runtime.mutableStateOf<String?>(null)
    data class WatchedSearch(val queryId: String, val update: FeedRefreshState.Updated)
    val watchedSearches = mutableStateMapOf<String, WatchedSearch>()

    // Results outlive a composition, so its in-flight ownership must be shared as well.
    internal val changingEnabled = androidx.compose.runtime.mutableStateOf(false)
    fun clear() {
        feeds.clear()
        watchedSearches.clear()
        clearSearch()
    }

    fun clearSearch() {
        searches.clear()
        searchQuery.value = null
        requestedPage.value = null
    }

    fun startSearch(query: String, page: IndexerPage?) {
        clearSearch()
        searchQuery.value = query
        requestedPage.value = page
    }

    fun clearWatchedSearch(id: String) {
        val checked = watchedSearches.remove(id) ?: return
        if (searchStates[id] === checked.update) clearSearch()
    }

    /** Group matching parsed magnet identities while retaining each independently sourced listing. */
    internal fun rows(
        subscriptions: List<FeedSubscription>, states: Map<String, FeedRefreshState>,
        sort: DiscoverSort = DiscoverSort.NEWEST
    ): List<DiscoverRow> {
        val byKey = linkedMapOf<String, MutableList<DiscoverListing>>()
        subscriptions.forEach { sub ->
            val state = states[sub.id].fromCurrentSource(sub)
            val updated = when (state) {
                is FeedRefreshState.Updated -> state
                is FeedRefreshState.Failed -> state.previous
                else -> null
            } ?: return@forEach
            val authority = updated.authority
            if (authority != null && (!authority.current || authority.source != sub)) return@forEach
            updated.entries.forEachIndexed { index, entry ->
                val key = entry.magnetIdentity ?: "source:${sub.id}:$index"
                byKey.getOrPut(key, ::mutableListOf).add(
                    DiscoverListing(entry, sub.label, sub.host, updated,
                        earlier = state is FeedRefreshState.Failed, authority = authority, reviewKey = entry.reviewKey(sub.id),
                        watchMatch = index in updated.watchMatches, subscriptionId = sub.id)
                )
            }
        }
        return sortRows(byKey.map { (key, listings) -> DiscoverRow(key, listings) }, sort)
    }

    internal fun sortRows(rows: List<DiscoverRow>, sort: DiscoverSort): List<DiscoverRow> = when (sort) {
        DiscoverSort.HOSTS -> rows.map { it to latestHostCount(it.listings) }
            .sortedByDescending { it.second }.map { it.first }
        DiscoverSort.BEST_SEEDS, DiscoverSort.BEST_PEERS -> {
            // Reorder complete listings. Never add swarm counts or borrow another listing’s authority.
            val order = compareByDescending<DiscoverListing> {
                if (sort == DiscoverSort.BEST_SEEDS) it.entry.seeders else it.entry.peers
            }.thenBy { it.earlier }.thenByDescending { it.entry.publishedAtMillis }
            rows.map { if (it.listings.size == 1) it else it.copy(listings = it.listings.sortedWith(order)) }
                .sortedWith { a, b -> order.compare(a.preferred, b.preferred) }
        }
        DiscoverSort.SMALLEST -> rows.sortedWith(compareBy<DiscoverRow> { it.entry.sizeBytes == null }
            .thenBy { it.entry.sizeBytes })
        DiscoverSort.LARGEST -> rows.sortedByDescending { it.entry.sizeBytes }
        DiscoverSort.TITLE -> rows.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.entry.title })
        DiscoverSort.NEWEST -> rows.sortedByDescending { it.entry.publishedAtMillis ?: Long.MIN_VALUE }
        DiscoverSort.SEEDERS -> rows.sortedWith(compareByDescending<DiscoverRow> { it.entry.seeders ?: -1 }
            .thenByDescending { it.entry.publishedAtMillis ?: Long.MIN_VALUE })
    }

    data class FilteredRows(
        val visible: List<DiscoverRow>,
        val explanations: List<Pair<DiscoverListing, String>>,
        val hiddenCount: Int
    )

    private const val MAX_EXPLAINED = 50

    /** Keep exact provider facts together and retain only the explanations the screen can show. */
    internal fun filterRows(rows: List<DiscoverRow>, filter: DiscoveryFilter, now: Long, sort: DiscoverSort,
        providerId: String? = null, latestOnly: Boolean = false, watchOnly: Boolean = false,
        source: DiscoverySourceFilter = DiscoverySourceFilter.ALL,
        group: ListingGroupFilter = ListingGroupFilter.ALL,
        hiddenByHistory: (DiscoverListing) -> Boolean): FilteredRows {
        val explanations = mutableListOf<Pair<DiscoverListing, String>>()
        var hiddenCount = 0
        fun hide(listing: DiscoverListing, reason: String? = null): Boolean {
            hiddenCount++
            if (reason != null && explanations.size < MAX_EXPLAINED) explanations += listing to reason
            return true
        }
        fun excluded(listing: DiscoverListing): Boolean = when {
            providerId != null && listing.subscriptionId != providerId -> hide(listing, tr("discovery.discovery_results.from_another_subscription",
                "from another subscription"))
            latestOnly && listing.earlier -> hide(listing, tr("discovery.discovery_results.earlier_results_retained_after_a_failed_refresh",
                "earlier results retained after a failed refresh"))
            !source.accepts(listing.entry) ->
                hide(listing, if (explanations.size < MAX_EXPLAINED) tr("discovery.discovery_results.outside",
                    "outside {sourceLabel}",
                    source.label) else null)
            watchOnly && !listing.watchMatch -> hide(listing, tr("discovery.discovery_results.no_background_match", "no background match"))
            hiddenByHistory(listing) -> hide(listing, tr("discovery.discovery_results.already_reviewed", "already reviewed"))
            explanations.size < MAX_EXPLAINED ->
                filter.explain(listing.entry, now, listing.host)?.let { hide(listing, it) } ?: false
            !filter.matches(listing.entry, now, listing.host) -> hide(listing)
            else -> false
        }
        val filtered = rows.mapNotNull { row ->
            val matching = row.listings.filterNot(::excluded)
            if (matching.isEmpty()) return@mapNotNull null
            val exclusion = group.exclusion(matching)
            if (exclusion == null) {
                if (matching.size == row.listings.size) row else row.copy(listings = matching)
            }
            else {
                matching.forEach { hide(it, exclusion) }
                null
            }
        }
        return FilteredRows(sortRows(filtered, sort), explanations, hiddenCount)
    }

}
