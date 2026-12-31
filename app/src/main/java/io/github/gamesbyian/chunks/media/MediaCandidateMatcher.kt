package io.github.gamesbyian.chunks.media

import kotlin.math.abs
import io.github.gamesbyian.chunks.l10n.tr

data class ScoredCandidate(
    val candidate: MediaCandidate,
    val score: Double,
    val titleSimilarity: Double,
    val eligible: Boolean,
    val reasons: List<String>
)

sealed class MediaMatchDecision {
    abstract val ranked: List<ScoredCandidate>
    /** One eligible record clearly fits. May be applied automatically (still correctable). */
    data class Confident(val best: ScoredCandidate, override val ranked: List<ScoredCandidate>) : MediaMatchDecision()
    /**
     * Several records fit similarly well, so none is an identification. [probable] is the one the evidence
     * favours, if any: it may lend its artwork provisionally, and nothing else.
     */
    data class Ambiguous(override val ranked: List<ScoredCandidate>, val reason: String,
                         val probable: ScoredCandidate? = null) : MediaMatchDecision()
    data class NoMatch(override val ranked: List<ScoredCandidate>) : MediaMatchDecision()
}

/**
 * Deterministic, explainable scoring. Title equality is never sufficient on its own when several
 * works share it: a disambiguating year, creator or episode title is required for a confident result.
 */
object MediaCandidateMatcher {
    const val MIN_TITLE_SIMILARITY = 0.78
    const val CONFIDENT_TITLE_SIMILARITY = 0.92
    const val CLOSE_MARGIN = 0.06
    const val PREFIX_ONLY_SIMILARITY = 0.9
    /** How much more prominent than its closest rival a record must be before its artwork is used provisionally. */
    const val PROMINENCE_RATIO = 3.0
    /** Below this a provider's own relevance is noise (TMDB popularity 3). */
    const val MIN_PROMINENCE = 0.03

    fun score(query: MediaLookupQuery, c: MediaCandidate, episodeTitle: String? = null): ScoredCandidate {
        val reasons = mutableListOf<String>()
        var eligible = query.kind.compatibleWith(c.kind)
        if (!eligible) reasons.add(tr("media.media_candidate_matcher.different_kind", "Different kind ({kindLabel})", c.kind.label))
        val names = listOfNotNull(c.title, c.originalTitle) + c.aliases.take(12)
        val full = names.maxOf { MediaText.similarity(query.title, it) }
        // "Frieren" vs "Frieren: Beyond Journey's End": a title-before-subtitle match is capped below the
        // confidence threshold, so it can only ever be Suggested, never applied automatically.
        val prefix = names.mapNotNull { n -> n.substringBefore(':', "").takeIf { it.isNotBlank() } }
            .maxOfOrNull { minOf(MediaText.similarity(query.title, it), PREFIX_ONLY_SIMILARITY) } ?: 0.0
        val sim = maxOf(full, prefix)
        if (sim >= 1.0) reasons.add(tr("media.media_candidate_matcher.title_matches", "Title matches")) else if (sim >= MIN_TITLE_SIMILARITY) reasons.add(tr("media.media_candidate_matcher.title_is_similar",
            "Title is similar"))
        else { reasons.add(tr("media.media_candidate_matcher.title_differs", "Title differs")); eligible = false }
        var score = sim * 0.8

        val qy = query.year; val cy = c.year
        if (qy != null && cy != null) {
            val d = abs(qy - cy)
            when (query.kind) {
                MediaKind.MOVIE -> if (d == 0) {
                    score += 0.15; reasons.add(tr("media.media_candidate_matcher.same_year", "Same year {cy}", cy))
                } else {
                    // A one-year tolerance can attach a different release's identity/poster.
                    // The torrent's explicit movie year is a disambiguator, not a soft hint.
                    eligible = false; reasons.add(tr("media.media_candidate_matcher.different_movie_release_year",
                        "Different movie release year ({cy})",
                        cy))
                }
                MediaKind.GAME -> when {
                    d == 0 -> { score += 0.15; reasons.add(tr("media.media_candidate_matcher.same_year", "Same year {cy}", cy)) }
                    d == 1 -> { score += 0.05; reasons.add(tr("media.media_candidate_matcher.year_within_one", "Year within one ({cy})", cy)) }
                    else -> { eligible = false; reasons.add(tr("media.media_candidate_matcher.different_year", "Different year ({cy})", cy)) }
                }
                MediaKind.MUSIC_ALBUM -> if (d == 0) { score += 0.12; reasons.add(tr("media.media_candidate_matcher.same_year",
                    "Same year {cy}",
                    cy)) }
                    else { score -= 0.08; reasons.add(tr("media.media_candidate_matcher.different_year", "Different year ({cy})", cy)) }
                MediaKind.TV_SERIES, MediaKind.TV_SEASON, MediaKind.TV_EPISODE ->
                    if (d == 0) { score += 0.12; reasons.add(tr("media.media_candidate_matcher.premiered", "Premiered {cy}", cy)) }
                    else if (qy < cy) { eligible = false; reasons.add(tr("media.media_candidate_matcher.premiered_after",
                        "Premiered after {qy} ({cy})",
                        qy, cy)) }
                else -> if (d == 0) score += 0.05 // book editions and reprints rarely share the original year
            }
        } else if (qy != null && cy == null && query.kind == MediaKind.MOVIE) {
            // Unknown provider year cannot establish the exact release requested.
            eligible = false
            reasons.add(tr("media.media_candidate_matcher.provider_movie_release_year_unknown", "Provider movie release year unknown"))
        }
        query.creator?.let { want ->
            val best = c.creators.maxOfOrNull { MediaText.similarity(want, it) } ?: 0.0
            if (best >= 0.85) { score += 0.1; reasons.add(tr("media.media_candidate_matcher.creator_matches", "Creator matches")) }
            else if (query.kind == MediaKind.MUSIC_ALBUM || (c.creators.isNotEmpty() && query.kind == MediaKind.BOOK)) {
                eligible = false; reasons.add(tr("media.media_candidate_matcher.different_creator", "Different creator"))
            }
        }
        if (episodeTitle != null && c.episodeTitle != null) {
            val es = MediaText.similarity(episodeTitle, c.episodeTitle)
            if (es >= 0.85) { score += 0.12; reasons.add(tr("media.media_candidate_matcher.episode_title_matches", "Episode title matches")) }
            else if (es < 0.5) { score -= 0.12; reasons.add(tr("media.media_candidate_matcher.episode_title_differs",
                "Episode title differs")) }
        }
        if (c.year == null && c.artwork.isEmpty()) { score -= 0.04; reasons.add(tr("media.media_candidate_matcher.sparse_record",
            "Sparse record")) }
        score += 0.02 * (c.providerScore ?: 0.0).coerceIn(0.0, 1.0)
        return ScoredCandidate(c, score, sim, eligible, reasons)
    }

    fun match(
        query: MediaLookupQuery,
        candidates: List<MediaCandidate>,
        episodeTitle: String? = null,
        exactTitleOnly: Boolean = false
    ): MediaMatchDecision {
        val scored = if (exactTitleOnly) {
            // A nonexact result must not mask a later exact title with the same reference.
            candidates.asSequence().map { score(query, it, episodeTitle) }
                .filter { it.titleSimilarity == 1.0 }.distinctBy { it.candidate.ref }.toList()
        } else {
            candidates.distinctBy { it.ref }.map { score(query, it, episodeTitle) }
        }
        val ranked = mergeDuplicates(scored.sortedWith(
            compareByDescending<ScoredCandidate> { it.eligible }.thenByDescending { it.score }
                .thenBy { it.candidate.ref.provider }.thenBy { it.candidate.ref.externalId }))
        val eligible = ranked.filter { it.eligible }
        val best = eligible.firstOrNull() ?: return MediaMatchDecision.NoMatch(ranked)
        if (best.titleSimilarity < CONFIDENT_TITLE_SIMILARITY) return MediaMatchDecision.Ambiguous(ranked, tr("media.media_candidate_matcher.closest_title_is_not_an_exact_match",
            "Closest title is not an exact match"),
            probable = best.takeIf { it.titleSimilarity >= PREFIX_ONLY_SIMILARITY && leads(it, closeRivals(it, eligible)) })
        val rivals = closeRivals(best, eligible)
        val rival = rivals.firstOrNull()
        if (rival != null) {
            val sameTitle = MediaText.withoutArticle(MediaText.normalize(rival.candidate.title)) ==
                MediaText.withoutArticle(MediaText.normalize(best.candidate.title))
            return MediaMatchDecision.Ambiguous(ranked, if (sameTitle) tr("media.media_candidate_matcher.several_works_share_this_title",
                "Several works share this title") else tr("media.media_candidate_matcher.several_close_matches",
                "Several close matches"),
                probable = best.takeIf { leads(it, rivals) })
        }
        return MediaMatchDecision.Confident(best, ranked)
    }

    private fun closeRivals(best: ScoredCandidate, eligible: List<ScoredCandidate>) =
        eligible.filter { it !== best && it.score > best.score - CLOSE_MARGIN }

    /**
     * Whether [best] is much the likelier meaning of a shared title. Each rival must be far less prominent at
     * the same provider, or an empty listing beside a described one. Two well-known works never lead each other.
     */
    private fun leads(best: ScoredCandidate, rivals: List<ScoredCandidate>): Boolean {
        val c = best.candidate
        if (c.artwork.isEmpty()) return false
        return rivals.all { r ->
            val other = r.candidate
            if (other.ref.provider != c.ref.provider) return@all false
            val mine = c.providerScore ?: 0.0
            val theirs = other.providerScore ?: 0.0
            (mine >= MIN_PROMINENCE && mine >= theirs * PROMINENCE_RATIO) ||
                (other.artwork.isEmpty() && other.overview.isNullOrBlank() && mine >= theirs)
        }
    }

    /**
     * One work can be listed twice by the same provider. Records with the same title, year and kind are one
     * work only when something specific agrees too: a shared external id, image or description. A shared title
     * and year alone never merges, because different productions do share both.
     */
    fun sameRecord(a: MediaCandidate, b: MediaCandidate): Boolean {
        if (a.ref == b.ref) return true
        if (a.kind != b.kind || a.year != b.year || a.season != b.season || a.episode != b.episode) return false
        fun title(c: MediaCandidate) = MediaText.withoutArticle(MediaText.normalize(c.title))
        if (title(a) != title(b)) return false
        // One provider's record can name the other provider's record outright.
        if (a.ref in b.crossReferences || b.ref in a.crossReferences) return true
        // Two records that name different ids at the same registry are different works, whatever else they share.
        val conflicting = a.crossReferences.any { x -> x.provider in IDENTITY_REGISTRIES && b.crossReferences.any {
            it.provider == x.provider && it.entityType == x.entityType && it.externalId != x.externalId } }
        if (conflicting) return false
        if (a.crossReferences.any { x -> x.provider in IDENTITY_REGISTRIES && x in b.crossReferences }) return true
        val images = a.artwork.mapTo(HashSet()) { it.url }
        if (b.artwork.any { it.url in images }) return true
        val described = a.overview?.let(MediaText::normalize)?.takeIf { it.length >= 40 } ?: return false
        return described == b.overview?.let(MediaText::normalize)
    }

    /** Keeps the first contender for each work in provider-result order. */
    internal fun distinctWorks(candidates: Sequence<MediaCandidate>): List<MediaCandidate> = buildList {
        for (candidate in candidates) {
            if (none { sameRecord(it, candidate) }) add(candidate)
        }
    }

    private val IDENTITY_REGISTRIES = setOf("imdb", "thetvdb", "tmdb")

    /** Keeps the best-ranked record of each work, with the images its duplicates add. */
    private fun mergeDuplicates(ranked: List<ScoredCandidate>): List<ScoredCandidate> {
        val kept = ArrayList<ScoredCandidate>()
        for (next in ranked) {
            val at = kept.indexOfFirst { it.eligible == next.eligible && sameRecord(it.candidate, next.candidate) }
            if (at < 0) { kept.add(next); continue }
            val first = kept[at]
            val art = (first.candidate.artwork + next.candidate.artwork).distinctBy { it.url }
            kept[at] = first.copy(candidate = first.candidate.copy(artwork = art,
                overview = first.candidate.overview ?: next.candidate.overview))
        }
        return kept
    }
}
