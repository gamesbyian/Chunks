package io.github.gamesbyian.chunks.discovery

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.Job
import java.util.Locale

/** What one feed's last manual refresh produced, held in process memory only. */
sealed class FeedRefreshState {
    object Refreshing : FeedRefreshState()
    data class Updated(
        val feedTitle: String?,
        val entries: List<FeedEntry>,
        val atMillis: Long,
        val truncated: Boolean,
        val authority: FeedSubscriptionStore.SourceTicket? = null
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

/** One result row: an item, grouped across sources by v1 info-hash when known. */
internal data class DiscoverRow(
    val entry: FeedEntry,
    val feedLabels: List<String>,
    val authority: FeedSubscriptionStore.SourceTicket?,
    val reviewKey: String
) {
    override fun toString(): String = "DiscoverRow(private)"
}

/**
 * Release attributes read from a title alone (F06.14). Each is what the title *says*, not a
 * property of the bytes: a title can be wrong, and an attribute the title omits is unknown.
 */
object ReleaseTags {
    data class Tags(val resolution: Int?, val codec: Codec?, val source: Source?, val hdr: Boolean,
        val languages: Set<Language> = emptySet()) {
        fun summary(): String? = listOfNotNull(resolution?.let { if (it == 2160) "2160p (4K)" else "${it}p" },
            codec?.label, source?.label, if (hdr) "HDR" else null,
            languages.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.label }).joinToString(" · ").ifEmpty { null }
    }

    /** Languages a release title names; "multi" means several audio tracks, not which ones. */
    enum class Language(val label: String, val words: Set<String>) {
        ENGLISH("English", setOf("english", "eng")),
        FRENCH("French", setOf("french", "vff", "vfq", "truefrench")),
        GERMAN("German", setOf("german", "ger")),
        SPANISH("Spanish", setOf("spanish", "castellano", "latino")),
        ITALIAN("Italian", setOf("italian", "ita")),
        PORTUGUESE("Portuguese", setOf("portuguese")),
        RUSSIAN("Russian", setOf("russian", "rus")),
        JAPANESE("Japanese", setOf("japanese", "jpn")),
        KOREAN("Korean", setOf("korean", "kor")),
        CHINESE("Chinese", setOf("chinese", "mandarin", "cantonese")),
        HINDI("Hindi", setOf("hindi")),
        MULTI("Multiple languages", setOf("multi", "multilang", "dual"))
    }

    enum class Codec(val label: String, val words: Set<String>) {
        HEVC("H.265/HEVC", setOf("x265", "h265", "hevc")),
        H264("H.264/AVC", setOf("x264", "h264", "avc")),
        AV1("AV1", setOf("av1")),
        XVID("XviD/DivX", setOf("xvid", "divx"))
    }

    enum class Source(val label: String, val words: Set<String>) {
        WEB("WEB", setOf("web", "webdl", "webrip")),
        BLURAY("Blu-ray", setOf("bluray", "bdrip", "brrip", "bdremux", "bd")),
        HDTV("HDTV", setOf("hdtv", "pdtv")),
        DVD("DVD", setOf("dvd", "dvdrip", "dvdr")),
        CAM("CAM/telesync", setOf("cam", "camrip", "hdcam", "ts", "hdts", "telesync", "telecine"))
    }

    val RESOLUTIONS = listOf(360, 480, 540, 576, 720, 1080, 1440, 2160, 4320)

    /** Words split at anything that is not a letter or digit; "H.265" and "WEB-DL" are joined. */
    fun words(title: String): List<String> {
        val raw = title.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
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
        else -> Regex("(\\d{3,4})p").matchEntire(word)?.groupValues?.get(1)?.toInt()?.takeIf { it in RESOLUTIONS }
    }

    fun of(title: String): Tags {
        val w = words(title)
        // The highest stated resolution: a title may mention an upscale source.
        return Tags(
            resolution = w.mapNotNull(::resolution).maxOrNull(),
            codec = Codec.values().firstOrNull { c -> w.any { it in c.words } },
            source = Source.values().firstOrNull { s -> w.any { it in s.words } },
            hdr = w.any { it == "hdr" || it == "hdr10" || it == "hdr10plus" || it == "dv" },
            languages = Language.values().filter { l -> w.any { it in l.words } }.toSet())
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
        class CodecIs(val codec: ReleaseTags.Codec, negated: Boolean) : Term(negated)
        class SourceIs(val source: ReleaseTags.Source, negated: Boolean) : Term(negated)
        class Hdr(val wanted: Boolean, negated: Boolean) : Term(negated)
        class LanguageIs(val language: ReleaseTags.Language, negated: Boolean) : Term(negated)
        /** Published within [millis] of now, by the feed's own date. */
        class Age(val millis: Long, val text: String, negated: Boolean) : Term(negated)

        /** True, false, or null when the title (or, for age, the feed) does not state the attribute. */
        fun holds(t: ReleaseTags.Tags, publishedAtMillis: Long? = null, now: Long? = null): Boolean? = when (this) {
            is MinResolution -> t.resolution?.let { it >= p }
            is MaxResolution -> t.resolution?.let { it <= p }
            is Resolution -> t.resolution?.let { it == p }
            is CodecIs -> t.codec?.let { it == codec }
            is SourceIs -> t.source?.let { it == source }
            // HDR is only ever stated, never denied, by a title.
            is Hdr -> t.hdr == wanted
            // Most titles name no language; that is unknown, not "not this language".
            is LanguageIs -> if (t.languages.isEmpty()) null else language in t.languages
            // A date in the future (clock skew) counts as just published.
            is Age -> if (publishedAtMillis == null || now == null) null else now - publishedAtMillis <= millis
        }

        fun describe(): String = when (this) {
            is MinResolution -> "resolution ${p}p or higher"
            is MaxResolution -> "resolution ${p}p or lower"
            is Resolution -> "resolution ${p}p"
            is CodecIs -> "codec ${codec.label}"
            is SourceIs -> "source ${source.label}"
            is Hdr -> if (wanted) "HDR" else "no HDR"
            is LanguageIs -> "language ${language.label}"
            is Age -> "published in the last $text"
        }

        /** Why a title fails this term, or null when it passes. */
        fun failure(t: ReleaseTags.Tags, publishedAtMillis: Long? = null, now: Long? = null): String? {
            val holds = holds(t, publishedAtMillis, now)
            return when {
                !negated && holds == true -> null
                !negated && holds == null && this is Age -> "the feed does not state when it was published"
                !negated && holds == null -> "the title does not state its ${attribute()}"
                !negated -> "not ${describe()}"
                holds == true -> "excluded: ${describe()}"
                else -> null
            }
        }

        private fun attribute() = when (this) {
            is MinResolution, is MaxResolution, is Resolution -> "resolution"
            is CodecIs -> "codec"
            is SourceIs -> "source"
            is Hdr -> "HDR"
            is LanguageIs -> "language"
            is Age -> "date"
        }
    }

    fun matches(title: String): Boolean = explain(title) == null
    fun matches(entry: FeedEntry, now: Long): Boolean = explain(entry, now) == null
    fun explain(entry: FeedEntry, now: Long): String? = explain(entry.title, entry.publishedAtMillis, now)

    /** Null when the item passes; otherwise the first reason it is hidden, in plain words. */
    fun explain(title: String, publishedAtMillis: Long? = null, now: Long? = null): String? {
        val t = title.lowercase(Locale.ROOT)
        include.firstOrNull { it !in t }?.let { return "missing \"$it\"" }
        exclude.firstOrNull { it in t }?.let { return "contains \"$it\"" }
        if (terms.isEmpty()) return null
        val tags = ReleaseTags.of(title)
        return terms.firstNotNullOfOrNull { it.failure(tags, publishedAtMillis, now) }
    }

    val isEmpty: Boolean get() = include.isEmpty() && exclude.isEmpty() && terms.isEmpty()

    /** The whole filter in plain words, so a person can see what it will keep and hide. */
    fun describe(): String? {
        if (isEmpty) return null
        val keep = include.map { "\"$it\"" } + terms.filterNot { it.negated }.map { it.describe() }
        val hide = exclude.map { "\"$it\"" } + terms.filter { it.negated }.map { it.describe() }
        return listOfNotNull(
            keep.takeIf { it.isNotEmpty() }?.let { "Showing titles with " + it.joinToString(", ") },
            hide.takeIf { it.isNotEmpty() }?.let { "hiding " + it.joinToString(", ") }
        ).joinToString("; ").replaceFirstChar { it.uppercase() } +
            if (terms.any { !it.negated }) ". A title that does not state a required attribute is hidden." else "."
    }

    companion object {
        private val KEYS = setOf("min", "max", "res", "codec", "source", "hdr", "age", "lang")
        private const val HOUR = 3_600_000L

        fun parse(text: String): DiscoveryFilter {
            val words = text.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
            val include = ArrayList<String>(); val exclude = ArrayList<String>()
            val terms = ArrayList<Term>(); val invalid = ArrayList<String>()
            for (word in words) {
                val negated = word.startsWith("-")
                val body = if (negated) word.substring(1) else word
                if (body.isEmpty()) continue
                val key = body.substringBefore(':', "")
                if (key !in KEYS) { if (negated) exclude += body else include += body; continue }
                val term = term(key, body.substringAfter(':'), negated)
                if (term == null) invalid += word else terms += term
            }
            return DiscoveryFilter(include, exclude, terms, invalid)
        }

        private fun term(key: String, value: String, negated: Boolean): Term? = when (key) {
            "min" -> ReleaseTags.resolution(value)?.let { Term.MinResolution(it, negated) }
            "max" -> ReleaseTags.resolution(value)?.let { Term.MaxResolution(it, negated) }
            "res" -> ReleaseTags.resolution(value)?.let { Term.Resolution(it, negated) }
            "codec" -> ReleaseTags.Codec.values().firstOrNull { value in it.words || value == it.name.lowercase(Locale.ROOT) }
                ?.let { Term.CodecIs(it, negated) }
            "source" -> ReleaseTags.Source.values().firstOrNull { value in it.words || value == it.name.lowercase(Locale.ROOT) }
                ?.let { Term.SourceIs(it, negated) }
            "age" -> Regex("([1-9][0-9]{0,3})([hdw])").matchEntire(value)?.let { m ->
                val n = m.groupValues[1].toLong()
                val (unit, name) = when (m.groupValues[2]) { "h" -> HOUR to "hour"; "d" -> 24 * HOUR to "day"; else -> 168 * HOUR to "week" }
                (n * unit).takeIf { it <= 366 * 24 * HOUR }?.let { Term.Age(it, if (n == 1L) name else "$n ${name}s", negated) }
            }
            "lang" -> ReleaseTags.Language.values().firstOrNull { value in it.words || value == it.name.lowercase(Locale.ROOT) }
                ?.let { Term.LanguageIs(it, negated) }
            "hdr" -> when (value) { "yes", "on" -> Term.Hdr(true, negated); "no", "off" -> Term.Hdr(false, negated); else -> null }
            else -> null
        }
    }
}

enum class DiscoverSort(val label: String) { NEWEST("Newest"), SEEDERS("Most seeders") }

object DiscoveryResults {
    /** Subscription id → last feed refresh. Process memory only; turning Discovery off clears it. */
    val states = mutableStateMapOf<String, FeedRefreshState>()
    /** Indexer id → result of the current search ([searchQuery]); cleared with the search. */
    val searchStates = mutableStateMapOf<String, FeedRefreshState>()
    val searchQuery = androidx.compose.runtime.mutableStateOf<String?>(null)

    // Results outlive a composition, so its in-flight ownership must be shared as well.
    internal val changingEnabled = androidx.compose.runtime.mutableStateOf(false)
    internal val foregroundJobs = mutableStateMapOf<String, Job>()

    fun clear() {
        val activeJobs = foregroundJobs.values.toList()
        foregroundJobs.clear()
        activeJobs.forEach { it.cancel() }
        states.clear()
        clearSearch()
    }
    fun clearSearch() { searchStates.clear(); searchQuery.value = null }

    /**
     * Merge feeds in subscription order; an item seen in several feeds appears once, newest
     * first, listing every feed that carried it. A failed refresh keeps its older list.
     */
    internal fun rows(
        subscriptions: List<FeedSubscription>, states: Map<String, FeedRefreshState>,
        sort: DiscoverSort = DiscoverSort.NEWEST
    ): List<DiscoverRow> {
        data class Collected(
            val entry: FeedEntry,
            val labels: MutableList<String>,
            val authority: FeedSubscriptionStore.SourceTicket?
        )
        val byKey = LinkedHashMap<String, Collected>()
        subscriptions.forEach { sub ->
            val updated = when (val s = states[sub.id].fromCurrentSource(sub)) {
                is FeedRefreshState.Updated -> s
                is FeedRefreshState.Failed -> s.previous
                else -> null
            } ?: return@forEach
            val authority = updated.authority
            if (authority != null && (!authority.current || authority.source != sub)) return@forEach
            updated.entries.forEach { entry ->
                val reviewKey = entry.reviewKey(sub.id)
                val existing = byKey[reviewKey]
                if (existing == null) byKey[reviewKey] = Collected(entry, mutableListOf(sub.label), authority)
                else {
                    if (sub.label !in existing.labels) existing.labels += sub.label
                    // Prefer the copy that can actually be added (magnet over link over neither).
                    // Different indexers report different swarm counts; show the highest reported.
                    val useNew = rank(entry) > rank(existing.entry)
                    val best = if (useNew) entry else existing.entry
                    val seeders = listOfNotNull(entry.seeders, existing.entry.seeders).maxOrNull()
                    val peers = listOfNotNull(entry.peers, existing.entry.peers).maxOrNull()
                    byKey[reviewKey] = Collected(best.copy(seeders = seeders, peers = peers),
                        existing.labels, if (useNew) authority else existing.authority)
                }
            }
        }
        val rows = byKey.map { (key, collected) ->
            DiscoverRow(collected.entry, collected.labels.toList(), collected.authority, key)
        }
        return when (sort) {
            DiscoverSort.NEWEST -> rows.sortedByDescending { it.entry.publishedAtMillis ?: Long.MIN_VALUE }
            DiscoverSort.SEEDERS -> rows.sortedWith(compareByDescending<DiscoverRow> { it.entry.seeders ?: -1 }
                .thenByDescending { it.entry.publishedAtMillis ?: Long.MIN_VALUE })
        }
    }

    private fun rank(e: FeedEntry) = when { e.magnet != null -> 2; e.torrentLink != null -> 1; else -> 0 }
}
