package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.MediaNameCategory
import io.github.gamesbyian.chunks.model.MediaNameInterpreter
import io.github.gamesbyian.chunks.model.MediaNameSpanKind
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only **Fix for Plex** recommendations (docs/PLEX-FILENAME-REPAIR.md).
 *
 * Pure and offline: it reads a name string and returns a classification with the smallest
 * character edits that the documented Plex conventions justify. It never renames, reads a file,
 * queries a server or claims that Plex will actually match anything. Retention is the default:
 * resolution, source, codec, release group, dots, case and the extension are never changed, and
 * nothing is invented (no year, episode or title from weak inference). When two readings are
 * equally plausible, or the documentation does not say a form fails, the row is Needs review.
 */
object PlexNameAnalyzer {
    /** Bumped whenever a rule changes, so a saved proposal can be told apart from a newer one. */
    const val VERSION = 1

    val TV_SOURCE: String get() = tr("media.plex_name_analyzer.plex_support_naming_and_organizing_your_tv",
        "Plex Support: Naming and organizing your TV show files (last modified 2026-11-30)")
    val MOVIE_SOURCE: String get() = tr("media.plex_name_analyzer.plex_support_naming_and_organizing_your_movie",
        "Plex Support: Naming and organizing your Movie files")

    enum class Bucket(private val labelMessage: Message) {
        SAFE(message("media.plex_name_analyzer.safe_minimal_fix", "Safe minimal fix")),
        REVIEW(message("common.needs_review", "Needs review")),
        COMPATIBLE(message("media.plex_name_analyzer.already_compatible", "Already compatible")),
        UNSUPPORTED(message("media.plex_name_analyzer.unsupported", "Unsupported"));
        val label: String get() = labelMessage.text
    }

    enum class Kind { MOVIE, TV_EPISODE, TV_DATED, NOT_VIDEO }

    /** One replacement of `raw[start, endExclusive)` (empty for an insertion). Offsets are into the raw path. */
    data class Edit(val start: Int, val endExclusive: Int, val replacement: String) {
        init { require(start >= 0 && endExclusive >= start && (replacement.isNotEmpty() || endExclusive > start)) }
    }

    data class Reason(val code: String, val message: String, val source: String?)

    data class Finding(
        val raw: String,
        val kind: Kind,
        val bucket: Bucket,
        val edits: List<Edit>,
        val reasons: List<Reason>
    ) {
        /** The proposed name; equal to [raw] when there is nothing to suggest. */
        val proposed: String get() = apply(raw, edits)
        val changed: Boolean get() = edits.isNotEmpty()
    }

    internal val videoExtensions = setOf("mkv", "mp4", "m4v", "avi", "webm", "mov", "ts", "m2ts", "wmv", "mpg", "mpeg")
    internal val subtitleExtensions = setOf("srt", "ass", "ssa", "sub", "idx", "vtt", "smi")
    private val isoDate = Regex("(?<![\\p{N}])(?:19|20)\\d{2}([-. ])(?:0[1-9]|1[0-2])\\1(?:0[1-9]|[12]\\d|3[01])(?![\\p{N}])")
    private val dayFirstDate = Regex("(?<![\\p{N}])(?:0[1-9]|[12]\\d|3[01])([-. ])(?:0[1-9]|1[0-2])\\1(?:19|20)\\d{2}(?![\\p{N}])")
    private val alternate = Regex("(?i)^(\\d{1,2})(x)(\\d{1,3})$")
    private val standard = Regex("(?i)^(s)(\\d{1,2})(e)(\\d{1,3})(?:([-._ ]?)(e?)(\\d{1,3}))?$")
    private val seasonFolder = Regex("(?i)^season[ ._-]*(\\d{1,3})$")
    private val specialsFolder = Regex("(?i)^specials$")
    /** Season words Plex does not document; the TV article requires the English word "Season". */
    private val foreignSeasonFolder = Regex("(?i)^(staffel|saison|temporada|stagione|seizoen|sezon|säsong|sæson|sesong|kausi|сезон)([ ._-]*)(\\d{1,3})$")

    fun analyze(raw: String): Finding {
        val interpretation = MediaNameInterpreter.interpret(raw)
        val leafStart = maxOf(raw.lastIndexOf('/'), raw.lastIndexOf('\\')) + 1
        val leaf = raw.substring(leafStart)
        val ext = leaf.substringAfterLast('.', "").lowercase()
        if (ext in subtitleExtensions) return Finding(raw, Kind.NOT_VIDEO, Bucket.UNSUPPORTED, emptyList(), listOf(
            Reason("sidecar", tr("media.plex_name_analyzer.subtitle_and_other_companion_files_are_planned",
                "Subtitle and other companion files are planned separately from their video, never renamed by matching names."), null)))
        if (ext !in videoExtensions && interpretation.category != MediaNameCategory.VIDEO &&
            interpretation.category != MediaNameCategory.TV_EPISODE) {
            return Finding(raw, Kind.NOT_VIDEO, Bucket.UNSUPPORTED, emptyList(), listOf(
                Reason("not-video", tr("media.plex_name_analyzer.not_a_video_file_fix_for_plex",
                    "Not a video file. Fix for Plex checks movie and TV video names only."), null)))
        }
        val stem = leaf.substringBeforeLast('.', leaf)
        val episodeSpans = interpretation.spans.filter { it.kind == MediaNameSpanKind.EPISODE }
        val ambiguous = interpretation.ambiguities
        if (episodeSpans.isNotEmpty() || "multiple-episode-markers" in ambiguous || "invalid-episode-range" in ambiguous) {
            return tv(raw, leafStart, interpretation, ambiguous)
        }
        if (isoDate.containsMatchIn(stem) || dayFirstDate.containsMatchIn(stem)) {
            return Finding(raw, Kind.TV_DATED, Bucket.COMPATIBLE, emptyList(), listOf(Reason("dated-episode",
                tr("media.plex_name_analyzer.a_date_based_episode_year_month_day",
                    "A date-based episode (year-month-day or day-month-year with dashes, dots or spaces) is a documented TV form."), TV_SOURCE)))
        }
        return movie(raw, interpretation, ambiguous)
    }

    private fun tv(raw: String, leafStart: Int, interpretation: io.github.gamesbyian.chunks.model.MediaNameInterpretation,
        ambiguous: Set<String>): Finding {
        val reasons = mutableListOf<Reason>()
        val edits = mutableListOf<Edit>()
        var review = false
        if ("multiple-episode-markers" in ambiguous) {
            return Finding(raw, Kind.TV_EPISODE, Bucket.REVIEW, emptyList(), listOf(Reason("multiple-episode-markers",
                tr("media.plex_name_analyzer.more_than_one_season_and_episode_marker",
                    "More than one season and episode marker. Chunks will not choose between them."), TV_SOURCE)))
        }
        if ("invalid-episode-range" in ambiguous) {
            return Finding(raw, Kind.TV_EPISODE, Bucket.REVIEW, emptyList(), listOf(Reason("invalid-episode-range",
                tr("media.plex_name_analyzer.the_episode_range_ends_before_it_starts",
                    "The episode range ends before it starts. Chunks will not guess the intended episodes."), TV_SOURCE)))
        }
        val span = interpretation.spans.first { it.kind == MediaNameSpanKind.EPISODE }
        val hint = interpretation.episode!!
        val alt = alternate.matchEntire(span.literal)
        val std = standard.matchEntire(span.literal)
        when {
            alt != null -> {
                // "1x01" is not described by the TV article; the documented notation is sXXeXX.
                val upper = alt.groupValues[2] == "X"
                val season = alt.groupValues[1].padStart(2, '0')
                val episode = alt.groupValues[3].padStart(2, '0')
                edits += Edit(span.start, span.endExclusive,
                    (if (upper) "S" else "s") + season + (if (upper) "E" else "e") + episode)
                review = true
                reasons += Reason("alternate-episode-notation",
                    tr("media.plex_name_analyzer.is_not_the_documented_season_and_episode",
                        "\"{literal}\" is not the documented season and episode notation (sXXeXX). Plex may still read it.",
                        span.literal), TV_SOURCE)
            }
            std != null && std.groupValues[7].isNotEmpty() -> {
                if ("episode-range-requires-file-inventory" in ambiguous) {
                    return Finding(raw, Kind.TV_EPISODE, Bucket.REVIEW, emptyList(), listOf(Reason("long-episode-range",
                        tr("media.plex_name_analyzer.a_range_this_long_may_be_a",
                            "A range this long may be a season pack label rather than one file's episodes."), TV_SOURCE)))
                }
                // Documented multi-episode form: sXXeYY-eZZ. Insert only the missing "-" and/or "e".
                val separator = std.groups[5]!!
                val e = std.groups[6]!!
                val missingDash = separator.value != "-"
                val missingE = e.value.isEmpty()
                if (missingDash || missingE) {
                    val letter = if (std.groupValues[3] == "E") "E" else "e"
                    val at = span.start + std.groups[7]!!.range.first
                    val from = span.start + separator.range.first.coerceAtMost(std.groups[7]!!.range.first)
                    edits += Edit(from, at, "-" + (if (missingE) letter else e.value))
                    review = true
                    reasons += Reason("multi-episode-notation",
                        tr("media.plex_name_analyzer.the_documented_multi_episode_form_is_sxxeyy",
                            "The documented multi-episode form is sXXeYY-eZZ. \"{literal}\" may still be read by Plex.",
                            span.literal), TV_SOURCE)
                } else {
                    reasons += Reason("multi-episode", tr("media.plex_name_analyzer.a_multi_episode_file_in_the_documented",
                        "A multi-episode file in the documented sXXeYY-eZZ form. Apps list each episode, and playing any of them " +
                        "plays the whole file."), TV_SOURCE)
                }
            }
            else -> reasons += Reason("episode", tr("media.plex_name_analyzer.season_episode_in_the_documented_sxxexx_notation",
                "Season {season}, episode {firstEpisode} in the documented sXXeXX notation.",
                hint.season, hint.firstEpisode), TV_SOURCE)
        }
        // Folder topology: the season folder must use the English word "Season" and should agree with the marker.
        val segments = raw.substring(0, leafStart).trimEnd('/', '\\')
        val parentStart = maxOf(segments.lastIndexOf('/'), segments.lastIndexOf('\\')) + 1
        val parent = segments.substring(parentStart)
        val foreign = foreignSeasonFolder.matchEntire(parent)
        val folderSeason = seasonFolder.matchEntire(parent)?.groupValues?.get(1)?.toIntOrNull()
            ?: if (specialsFolder.matches(parent)) 0 else foreign?.groupValues?.get(3)?.toIntOrNull()
        if (foreign != null) {
            edits += Edit(parentStart, parentStart + foreign.groupValues[1].length, "Season")
            reasons += Reason("season-folder-word",
                tr("media.plex_name_analyzer.season_folders_use_the_english_word_season",
                    "Season folders use the English word \"Season\" even for content in another language. This edit renames the " +
                    "folder \"{parent}\".",
                    parent), TV_SOURCE)
        }
        if (folderSeason != null && folderSeason != hint.season) {
            review = true
            reasons += Reason("season-folder-mismatch",
                tr("media.plex_name_analyzer.the_folder_says_season_but_the_file",
                    "The folder \"{parent}\" says season {folderSeason} but the file says season {season}. Chunks will not choose.",
                    parent, folderSeason, hint.season), TV_SOURCE)
        }
        val bucket = when {
            review -> Bucket.REVIEW
            edits.isNotEmpty() -> Bucket.SAFE
            else -> Bucket.COMPATIBLE
        }
        return Finding(raw, Kind.TV_EPISODE, bucket, edits.sortedBy { it.start }, reasons)
    }

    private fun movie(raw: String, interpretation: io.github.gamesbyian.chunks.model.MediaNameInterpretation,
        ambiguous: Set<String>): Finding {
        if ("multiple-release-years" in ambiguous) return Finding(raw, Kind.MOVIE, Bucket.REVIEW, emptyList(), listOf(Reason(
            "multiple-years", tr("media.plex_name_analyzer.more_than_one_year_like_number_a",
                "More than one year-like number. A title can contain a year, so Chunks will not choose the release year."), MOVIE_SOURCE)))
        val year = interpretation.spans.firstOrNull { it.kind == MediaNameSpanKind.YEAR }
        if (year == null) return Finding(raw, Kind.MOVIE, Bucket.REVIEW, emptyList(), listOf(Reason("no-year",
            tr("media.plex_name_analyzer.if_this_is_a_movie_plexs_form",
                "If this is a movie, Plex's form is \"MovieName (release year)\". No year is in the name, and Chunks will not invent " +
                "one."), MOVIE_SOURCE)))
        if (interpretation.titleCandidate == null) return Finding(raw, Kind.MOVIE, Bucket.REVIEW, emptyList(), listOf(Reason("year-only",
            tr("media.plex_name_analyzer.the_only_text_before_the_extension_is",
                "The only text before the extension is a year, which may be the title itself."), MOVIE_SOURCE)))
        val wrapped = year.start > 0 && raw[year.start - 1] == '(' &&
            year.endExclusive < raw.length && raw[year.endExclusive] == ')'
        if (wrapped) return Finding(raw, Kind.MOVIE, Bucket.COMPATIBLE, emptyList(), listOf(Reason("year-in-parentheses",
            tr("media.plex_name_analyzer.the_release_year_is_in_parentheses_after",
                "The release year is in parentheses after the title. Other release details were left as they are."), MOVIE_SOURCE)))
        // A bare year may already be read correctly; the parenthesized form is a suggestion, not a proven fix.
        return Finding(raw, Kind.MOVIE, Bucket.REVIEW,
            listOf(Edit(year.start, year.start, "("), Edit(year.endExclusive, year.endExclusive, ")")),
            listOf(Reason("bare-year", tr("media.plex_name_analyzer.plexs_documented_form_puts_the_release_year",
                "Plex's documented form puts the release year in parentheses. Only the parentheses would be added; Plex may already " +
                "read this name correctly."), MOVIE_SOURCE)))
    }

    /** Applies non-overlapping edits from last to first so earlier offsets stay valid. */
    fun apply(raw: String, edits: List<Edit>): String {
        val sorted = edits.sortedBy { it.start }
        require(sorted.zipWithNext().all { (a, b) -> a.endExclusive <= b.start }) { tr("media.plex_name_analyzer.overlapping_edits",
            "overlapping edits") }
        val out = StringBuilder(raw)
        for (edit in sorted.asReversed()) out.replace(edit.start, edit.endExclusive, edit.replacement)
        return out.toString()
    }
}
