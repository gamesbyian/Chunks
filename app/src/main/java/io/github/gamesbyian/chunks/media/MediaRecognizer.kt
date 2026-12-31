package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.MediaNameInterpretation
import io.github.gamesbyian.chunks.model.MediaNameInterpreter
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/** One file from the authorized, already-known torrent file list. Never read from payload bytes here. */
data class MediaFileHint(val path: String, val sizeBytes: Long? = null) {
    init { require(sizeBytes == null || sizeBytes >= 0) }
}

data class MediaRecognitionInput(val name: String, val files: List<MediaFileHint> = emptyList())

/**
 * A *local proposal* about what a transfer contains. It is never a verified identity: provider
 * matching and user confirmation are separate steps. [raw] and [interpretation] keep the original
 * name and its lossless spans; [title] is a derived search/display candidate, not a rename.
 */
data class MediaRecognition(
    val raw: String,
    val recognizerVersion: Int,
    val interpretation: MediaNameInterpretation,
    val kind: MediaKind,
    val confidence: MediaConfidence,
    val title: String?,
    val year: Int? = null,
    val yearRange: IntRange? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val lastEpisode: Int? = null,
    val absoluteEpisode: Int? = null,
    val episodeTitle: String? = null,
    val issue: Int? = null,
    val volume: Int? = null,
    val artist: String? = null,
    val editions: List<String> = emptyList(),
    val evidence: List<String> = emptyList(),
    val ambiguities: Set<String> = emptySet(),
    /** Checksum-valid ISBN-13 found in a book's name or embedded metadata; a public edition identifier. */
    val isbn: String? = null,
    /** A periodical issue's date as the name writes it ("13 January 2024", "05.2024"). */
    val issueDate: String? = null,
    /** The last season of a multi-season pack ("Season 1-5" → 5). */
    val lastSeason: Int? = null
) {
    /** Online lookups must never be attempted for adult or private-category proposals by default. */
    val isSensitive: Boolean get() = kind == MediaKind.ADULT
}

/**
 * Conservative, deterministic recognizer layered on the shared [MediaNameInterpreter]. It adds
 * file-composition evidence, edition/season-pack/absolute-episode tokens and title/year selection.
 * Abstains (UNKNOWN / NONE) rather than guess.
 */
/** ISBN normalization: ISBN-10 is converted to ISBN-13; both checksums are verified. */
object Isbn {
    fun normalize(text: String): String? {
        val d = text.filter { it.isDigit() || it == 'X' || it == 'x' }.uppercase()
        return when (d.length) {
            13 -> d.takeIf { it.all(Char::isDigit) && (it.startsWith("978") || it.startsWith("979")) && check13(it) }
            10 -> d.takeIf { check10(it) }?.let { "978" + it.take(9) }?.let { it + digit13(it) }
            else -> null
        }
    }
    private fun check10(d: String): Boolean {
        if (!d.take(9).all(Char::isDigit) || !(d[9].isDigit() || d[9] == 'X')) return false
        val sum = (0 until 10).sumOf { i -> (10 - i) * (if (d[i] == 'X') 10 else d[i] - '0') }
        return sum % 11 == 0
    }
    private fun digit13(twelve: String): Char = ('0' + (10 - twelve.mapIndexed { i, c -> (c - '0') * (if (i % 2 == 0) 1 else 3) }.sum() % 10) % 10)
    private fun check13(d: String) = digit13(d.take(12)) == d[12]
}

object MediaRecognizer {
    const val VERSION = 2

    private enum class Bucket { VIDEO, AUDIO, AUDIOBOOK, EBOOK, DOCUMENT, COMIC, SOFTWARE, DISC, ARCHIVE, IMAGE, SIDECAR }

    private val bucketByExt: Map<String, Bucket> = buildMap {
        listOf("mkv", "mp4", "m4v", "avi", "webm", "mov", "wmv", "ts", "m2ts", "mpg", "mpeg", "flv").forEach { put(it, Bucket.VIDEO) }
        listOf("flac", "mp3", "m4a", "ogg", "opus", "wav", "aac", "alac", "ape", "wv", "dsf", "aiff").forEach { put(it, Bucket.AUDIO) }
        put("m4b", Bucket.AUDIOBOOK)
        listOf("epub", "mobi", "azw3", "azw", "fb2", "djvu").forEach { put(it, Bucket.EBOOK) }
        listOf("pdf", "doc", "docx", "odt", "rtf", "xls", "xlsx", "csv", "ppt", "pptx").forEach { put(it, Bucket.DOCUMENT) }
        listOf("cbz", "cbr", "cb7", "cbt").forEach { put(it, Bucket.COMIC) }
        listOf("apk", "aab", "exe", "msi", "dmg", "pkg", "deb", "rpm", "appimage", "xapk").forEach { put(it, Bucket.SOFTWARE) }
        listOf("iso", "img", "nrg", "mdf", "vhd", "vmdk", "qcow2").forEach { put(it, Bucket.DISC) }
        listOf("zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "xz", "zst").forEach { put(it, Bucket.ARCHIVE) }
        listOf("jpg", "jpeg", "png", "webp", "gif", "heic", "tif", "tiff", "bmp", "raw", "cr2", "nef").forEach { put(it, Bucket.IMAGE) }
        listOf("nfo", "srt", "ass", "ssa", "sub", "idx", "vtt", "sfv", "md5", "sha1", "txt", "url", "cue", "log", "m3u", "m3u8", "torrent", "par2").forEach { put(it, Bucket.SIDECAR) }
    }

    private const val B = "(?<![\\p{L}\\p{N}])"
    private const val E = "(?![\\p{L}\\p{N}])"
    private val siteTag = Regex("(?i)^\\s*(?:www\\.)?[a-z0-9-]{2,30}\\.(?:com|org|net|to|io|me|cc|tv|xyz|info|ws|se|ru|club|site|lol)(?:\\s*[-–_]+\\s*|\\s+)")
    private val leadingGroup = Regex("^\\s*[\\[【][^\\]】]{1,48}[\\]】]\\s*[-_.]?\\s*")
    private val episodeRx = Regex("(?i)${B}S(\\d{1,2})[ ._-]?E(\\d{1,3})(?:[-._ ]?E?(\\d{1,3}))?$E")
    private val altEpisodeRx = Regex("(?i)${B}(\\d{1,2})x(\\d{2,3})$E")
    private val seasonPackRx = Regex("(?i)${B}(?:S(\\d{1,2})(?:[-–]S?(\\d{1,2}))?|(?:Seasons?|Series|Saison|Staffel|Temporada|Stagione)[ ._-]?(\\d{1,2})(?:[-–](\\d{1,2}))?)$E")
    private val completeRx = Regex("(?i)${B}(?:complete(?:[ ._-]series)?|the[ ._-]complete[ ._-]series)$E")
    private val absoluteEpisodeRx = Regex("(?<=\\s)-\\s(\\d{2,4})(?:v\\d)?(?=\\s|$|\\[|\\()")
    private val yearRx = Regex("${B}\\(?((?:19|20)\\d{2})\\)?$E")
    private val yearRangeRx = Regex("${B}\\(?((?:19|20)\\d{2})\\s?[–—-]\\s?((?:19|20)\\d{2})\\)?$E")
    private val magazineRx = Regex("(?i)${B}(?:magazine|mag|zine)$E")
    private val issueRx = Regex("(?i)${B}(?:#|issue[ ._-]*|no\\.?\\s?)(\\d{1,4})$E")
    private val bareIssueRx = Regex("${B}(\\d{3})$E")
    private val volumeRx = Regex("(?i)${B}(?:vol(?:ume)?\\.?[ ._-]?|v)(\\d{1,3})$E")
    private const val RESOLUTION = "m?(?:2160p|1440p|1080[pi]|720p|576p|480p)"
    private val technicalRx = Regex("(?i)${B}(?:$RESOLUTION|4k|uhd|x26[45]|h[ .]?26[45]|hevc|avc|xvid|divx|av1|vp9|" +
        "blu-?ray|bdrip|brrip|bdremux|remux|dvdrip|dvd(?:5|9|r)?|hdtv|pdtv|web[ .-]?dl|web[ .-]?rip|webrip|hdrip|camrip|hdcam|telesync|" +
        "hdr10\\+?|hdr|dolby[ .-]?vision|dovi|sdr|10[ .-]?bit|8[ .-]?bit|aac(?:2\\.0|5\\.1)?|ac3|eac3|dd[p+]?(?:5\\.1|7\\.1|2\\.0)?|dts(?:-?hd)?|" +
        "truehd|atmos|flac|mp3|320kbps|24bit|16bit|lossless|amzn|dsnp|hmax|atvp|pcok|repack|proper|rerip|internal|" +
        "limited|multi|dual[ .-]?audio|subbed|dubbed|retail|p2p|epub|mobi|azw3|cbz|cbr|pdf|fitgirl|dodi|gog|codex|" +
        "plaza|skidrow|empress|elamigos|x64|x86|win64|win32)$E")
    private val editionRx = Regex("(?i)${B}(extended(?:[ ._-](?:cut|edition))?|unrated|uncut|remastered|director'?s[ ._-]cut|" +
        "theatrical(?:[ ._-]cut)?|imax|criterion|final[ ._-]cut|special[ ._-]edition|(?:\\d{1,3}(?:st|nd|rd|th)[ ._-]+)?anniversary(?:[ ._-]edition)?|" +
        "ultimate(?:[ ._-](?:cut|edition))?|collector'?s[ ._-]edition|deluxe(?:[ ._-]edition)?|open[ ._-]matte|redux)$E")
    private val gamePlatformRx = Regex("(?i)${B}(?:ps[2-5]|psp|vita|xbox(?:360|[ ._-]?one|[ ._-]?series)?|nsw|switch|wii[ ._-]?u?|3ds|nds|gba|pc[ ._-]?game|gog|fitgirl|dodi|codex|plaza|skidrow|empress|elamigos)$E")
    private val audiobookRx = Regex("(?i)${B}(?:audiobook|audio[ ._-]?book|unabridged|abridged|narrated[ ._-]by|m4b)$E")
    private val adultRx = Regex("(?i)${B}(?:xxx|porn|nsfw|hentai|onlyfans|brazzers|18\\+)$E")
    private val musicHintRx = Regex("(?i)${B}(?:discography|album|ep|single|ost|soundtrack|flac|mp3|320kbps|v0|24bit|16bit|lossless|web[ .-]?flac|cd[ ._-]?rip)$E")
    // Explicit format tokens in a folder/pack name ("Dune (epub)", "Saga 001 [cbz]"), like "[FLAC]" for music.
    private val ebookFormatRx = Regex("(?i)${B}(?:epub|mobi|azw3)$E")
    private val comicFormatRx = Regex("(?i)${B}(?:cbz|cbr)$E")
    // Scanned/digital comic release tags ("Saga v01 (2012) (Digital) (Zone-Empire)").
    private val comicReleaseRx = Regex("(?i)[(\\[]\\s*(?:digital|c2c|digital[ ._-]empire|zone[ ._-]empire|webrip[ ._-]comic)\\s*[)\\]]")
    // A name-only periodical: day-optional dated issue ("13 January 2024") or an explicit "Issue 310".
    private val datedIssueRx = Regex("(?i)${B}(?:\\d{1,2}(?:st|nd|rd|th)?[ ._-]+)?(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|" +
        "sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?|spring|summer|autumn|fall|winter)[ ._-]+(?:1[89]\\d{2}|20\\d{2})$E")
    private val usDatedIssueRx = Regex("(?i)${B}(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|" +
        "sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)[ ._-]+\\d{1,2}(?:st|nd|rd|th)?,?[ ._-]+(?:1[89]\\d{2}|20\\d{2})$E")
    private val numericIssueRx = Regex("${B}(?:0[1-9]|1[0-2])[./-](?:19|20)\\d{2}$E")
    private fun datedIssue(stem: String) = listOf(datedIssueRx, usDatedIssueRx, numericIssueRx)
        .mapNotNull { it.find(stem) }.minByOrNull { it.range.first }
    private val issueWordRx = Regex("(?i)${B}issue[ ._-]*(\\d{1,4})$E")
    private val documentFormatRx = Regex("(?i)${B}pdf$E")
    // Software: a version number together with a platform/architecture word ("Blender 4.1 Linux x64").
    private val softwarePlatformRx = Regex("(?i)${B}(?:x64|x86|amd64|arm64|win(?:64|32)|windows|macos|mac[ ._-]?os[ ._-]?x|linux|portable|multilingual|multilanguage)$E")
    // An architecture alone is enough: "Office 2021 Pro Plus x64".
    private val softwareArchRx = Regex("(?i)${B}(?:x64|x86|amd64|arm64|win(?:64|32))$E")
    // Several works in one transfer: a discography, box set, "50 Book Collection" or "Complete Saga".
    // Its name is not one work's title, so it is classified but never looked up as one.
    private val multiWorkPackRx = Regex("(?i)${B}(?:discography|anthology|box[ ._-]?set|complete[ ._-](?:saga|works|collection)|" +
        "\\d{1,4}[ ._-]?(?:books?|novels?|albums?|films?|movies?|games?|comics?)(?:[ ._-]+(?:pack|bundle|collection))?)$E")
    private val versionRx = Regex("(?i)${B}v?\\d{1,4}(?:\\.\\d{1,4}){1,3}[a-z]?$E")
    // Game release groups, only as a trailing "-GROUP" suffix so title words ("Rune Factory") never match.
    private val gameGroupSuffixRx = Regex("(?i)-(?:rune|tenoke|flt|darksiders|razor1911|hoodlum|cpy|reloaded|prophet|tinyiso|dinobytes|kaos|simplex|doge|goldberg|skidrow|codex|plaza|empress|gog)\\s*$")
    /** A "year" after next year is a title number ("Cyberpunk 2077", "Blade Runner 2049" before 2049). */
    private fun plausibleYear(y: Int) = y <= java.time.Year.now().value + 1
    // A compilation's "VA - Title": no single artist to search by.
    private val variousArtistsRx = Regex("(?i)v\\.?\\s?a\\.?|various(?:\\s+artists)?")
    private val musicTitleTokensRx = Regex("(?i)\\s*[\\[(](?:flac|mp3|320|v0|24bit|16bit|web|cd|vinyl|lossless|[0-9]{2,3}\\s?kbps)[^\\])]*[\\])]")

    private data class Marker(val start: Int, val end: Int, val what: String)

    fun recognize(input: MediaRecognitionInput): MediaRecognition = withIsbn(recognizeName(input))

    /** A book named with an ISBN gains it as typed evidence, and the number leaves the title. */
    private fun withIsbn(r: MediaRecognition): MediaRecognition {
        if (r.kind != MediaKind.BOOK && r.kind != MediaKind.AUDIOBOOK) return r
        val leaf = r.raw.substringAfterLast('/')
        val m = isbnRx.findAll(leaf).firstNotNullOfOrNull { m -> Isbn.normalize(m.value)?.let { m to it } } ?: return r
        val title = r.title?.replace(m.first.value, "")?.replace(Regex("(?i)\\bisbn\\b[:\\s-]*"), "")
            ?.replace(Regex("\\s+"), " ")?.trim(' ', '-', '_', '.', '(', ')', '[', ']')?.ifEmpty { null } ?: r.title
        return r.copy(isbn = m.second, title = title, evidence = r.evidence + tr("media.media_recognizer.isbn_in_the_name",
            "ISBN in the name"))
    }
    private val isbnRx = Regex("(?<![\\dX])(?:97[89][- ]?)?\\d(?:[- ]?\\d){8}[- ]?[\\dXx](?![\\dX])")

    private fun recognizeName(input: MediaRecognitionInput): MediaRecognition {
        val raw = input.name
        val interpretation = MediaNameInterpreter.interpret(raw)
        val evidence = mutableListOf<String>()
        val ambiguities = interpretation.ambiguities.toMutableSet()

        val leaf = raw.substring(maxOf(raw.lastIndexOf('/'), raw.lastIndexOf('\\')) + 1).trim()
        val extSpan = interpretation.spans.lastOrNull { it.kind.name == "EXTENSION" }
        val nameExt = leaf.substringAfterLast('.', "").lowercase(Locale.ROOT).takeIf { it.length in 2..8 && it in bucketByExt }
        var stem = if (nameExt != null) leaf.substring(0, leaf.length - nameExt.length - 1) else if (extSpan != null) leaf.removeSuffix(extSpan.literal) else leaf
        // Site tags first (they contain dots), then dot/underscore separators when dots dominate spaces.
        stem = stem.replace(siteTag, "")
        val dotted = stem.count { it == '.' } >= 2 && stem.count { it == '.' } > stem.count { it == ' ' }
        // Keep decimal dots ("DD5.1", "2.0"); every other dot/underscore is a word separator.
        var working = if (dotted) stem.replace('_', ' ').replace(Regex("(?<!\\d)\\.|\\.(?!\\d)"), " ") else stem.replace('_', ' ')
        working = working.replace(siteTag, "").replace(leadingGroup, "").replace(leadingGroup, "")
        stem = working

        // --- composition evidence ---
        val composition = composition(input.files, adultRx.containsMatchIn(stem))
        val dominant = composition.bucket
        composition.evidence?.let(evidence::add)

        val episodeMatches = (episodeRx.findAll(stem) + altEpisodeRx.findAll(stem)).toList()
        val markers = mutableListOf<Marker>()
        var season: Int? = null; var episode: Int? = null; var lastEpisode: Int? = null
        if (episodeMatches.size == 1) {
            val m = episodeMatches.single()
            season = m.groupValues[1].toIntOrNull(); episode = m.groupValues[2].toIntOrNull()
            lastEpisode = m.groupValues.getOrNull(3)?.takeIf { it.isNotEmpty() }?.toIntOrNull()
            if (lastEpisode != null && episode != null && lastEpisode <= episode) lastEpisode = null
            markers.add(Marker(m.range.first, m.range.last + 1, "episode"))
            evidence.add(tr("media.media_recognizer.episode_marker", "Episode marker {mValue}", m.value.trim()))
        } else if (episodeMatches.size > 1) {
            ambiguities.add("multiple-episode-markers")
            markers.add(Marker(episodeMatches.minOf { it.range.first }, stem.length, "episode"))
        }
        var seasonPack = false
        var seasonRangeEnd: Int? = null
        if (season == null) {
            seasonPackRx.find(stem)?.let { m ->
                val s = (m.groupValues[1].ifEmpty { m.groupValues[3] }).toIntOrNull()
                if (s != null) {
                    season = s; seasonPack = true
                    seasonRangeEnd = (m.groupValues[2].ifEmpty { m.groupValues[4] }).toIntOrNull()?.takeIf { it > s }
                    markers.add(Marker(m.range.first, m.range.last + 1, "season"))
                    evidence.add(tr("media.media_recognizer.season_marker", "Season marker {mValue}", m.value.trim()))
                }
            }
        }
        completeRx.find(stem)?.let { markers.add(Marker(it.range.first, it.range.last + 1, "complete")) }
        var absolute: Int? = null
        var absoluteEvidence: String? = null
        // " - 1989" is an album or title year, not episode 1989.
        if (season == null) absoluteEpisodeRx.findAll(stem).firstOrNull { it.groupValues[1].toInt() !in 1900..2099 }?.let { m ->
            absolute = m.groupValues[1].toIntOrNull()
            markers.add(Marker(m.range.first, m.range.last + 1, "absolute"))
            ambiguities.add("absolute-episode-number")
            tr("media.media_recognizer.absolute_episode_number", "Absolute episode number {groupValues}", m.groupValues[1]).let { evidence.add(it); absoluteEvidence = it }
        }

        // Year range suppresses its endpoints as release years.
        val range = yearRangeRx.find(stem)
        var yearRange: IntRange? = null
        if (range != null) {
            val a = range.groupValues[1].toInt(); val b = range.groupValues[2].toInt()
            if (b >= a && plausibleYear(b)) { yearRange = a..b; markers.add(Marker(range.range.first, range.range.last + 1, "year-range")) }
        }
        val years = yearRx.findAll(stem).filter { y -> (range == null || y.range.last < range.range.first || y.range.first > range.range.last) &&
            plausibleYear(y.groupValues[1].toInt()) }.toList()
        // A leading number is usually the title ("1917", "2012"); choose the last non-leading year.
        val yearMatch = years.lastOrNull { it.range.first > 0 && stem.substring(0, it.range.first).isNotBlank() }
        val year = yearMatch?.groupValues?.get(1)?.toInt()
        if (yearMatch != null) {
            markers.add(Marker(yearMatch.range.first, yearMatch.range.last + 1, "year"))
            evidence.add(tr("media.media_recognizer.release_year", "Release year {year}", year))
            if (years.count { it.range.first > 0 } > 1) ambiguities.add("multiple-release-years")
        }

        val editions = editionRx.findAll(stem).map { m ->
            markers.add(Marker(m.range.first, m.range.last + 1, "edition"))
            normalizeEdition(m.groupValues[1])
        }.distinct().toList()
        technicalRx.findAll(stem).forEach { markers.add(Marker(it.range.first, it.range.last + 1, "technical")) }
        // Bracketed technical groups like "[1080p]" or "(FLAC)" also stop the title.
        Regex("[\\[(][^\\])]*[\\])]").findAll(stem).forEach { m ->
            if (technicalRx.containsMatchIn(m.value) || Regex("(?i)[0-9a-f]{8}").matches(m.value.trim('[', ']', '(', ')'))) {
                markers.add(Marker(m.range.first, m.range.last + 1, "technical"))
            }
        }

        val gameSuffix = gameGroupSuffixRx.find(stem)
        gameSuffix?.let { markers.add(Marker(it.range.first, it.range.last + 1, "technical")) }
        val gameHint = gamePlatformRx.containsMatchIn(stem) || gameSuffix != null
        val comicRelease = comicReleaseRx.find(stem)
        comicRelease?.let { markers.add(Marker(it.range.first, it.range.last + 1, "technical")) }
        val audiobookHint = audiobookRx.containsMatchIn(stem) || dominant == Bucket.AUDIOBOOK
        audiobookRx.findAll(stem).forEach { markers.add(Marker(it.range.first, it.range.last + 1, "audiobook")) }

        // --- kind ---
        val hasVideoTokens = markers.any { it.what == "technical" } && Regex("(?i)${B}(?:$RESOLUTION|x26[45]|hevc|blu-?ray|web[ .-]?dl|webrip|hdtv|remux|bdrip|dvdrip)$E").containsMatchIn(stem)
        val effectiveBucket = dominant ?: nameExt?.let { bucketByExt[it] }?.takeIf { it != Bucket.SIDECAR }
        var kind = when {
            composition.adult -> MediaKind.ADULT
            effectiveBucket == Bucket.VIDEO || (effectiveBucket == null && (hasVideoTokens || episodeMatches.isNotEmpty() || seasonPack)) -> when {
                episode != null -> MediaKind.TV_EPISODE
                seasonPack || episodeMatches.size > 1 || composition.multipleVideoEpisodes -> MediaKind.TV_SEASON
                absolute != null -> MediaKind.TV_EPISODE
                year != null -> MediaKind.MOVIE
                else -> MediaKind.VIDEO
            }
            audiobookHint && (effectiveBucket == Bucket.AUDIO || effectiveBucket == Bucket.AUDIOBOOK || effectiveBucket == null) -> MediaKind.AUDIOBOOK
            effectiveBucket == Bucket.AUDIO -> MediaKind.MUSIC_ALBUM
            effectiveBucket == null && musicHintRx.containsMatchIn(stem) && Regex("(?i)${B}(?:flac|mp3|320kbps|v0|24bit|16bit|lossless)$E").containsMatchIn(stem) -> MediaKind.MUSIC_ALBUM
            effectiveBucket == Bucket.EBOOK -> MediaKind.BOOK
            effectiveBucket == null && (comicFormatRx.containsMatchIn(stem) || comicRelease != null) -> MediaKind.COMIC
            effectiveBucket == null && ebookFormatRx.containsMatchIn(stem) -> MediaKind.BOOK
            effectiveBucket == Bucket.COMIC -> MediaKind.COMIC
            effectiveBucket == Bucket.DOCUMENT -> MediaKind.DOCUMENT
            gameHint -> MediaKind.GAME
            effectiveBucket == Bucket.SOFTWARE -> MediaKind.SOFTWARE
            (effectiveBucket == null || effectiveBucket == Bucket.ARCHIVE) && !hasVideoTokens &&
                (softwareArchRx.containsMatchIn(stem) || softwarePlatformRx.containsMatchIn(stem) && versionRx.containsMatchIn(stem)) -> MediaKind.SOFTWARE
            effectiveBucket == null && !hasVideoTokens && documentFormatRx.containsMatchIn(stem) -> MediaKind.DOCUMENT
            // A date alone never makes a periodical: "Bank Statement 03-2024" is not looked up online.
            effectiveBucket == null && !hasVideoTokens && season == null &&
                (magazineRx.containsMatchIn(stem) || (issueWordRx.containsMatchIn(stem) && yearMatch != null)) -> MediaKind.MAGAZINE
            effectiveBucket == Bucket.DISC -> MediaKind.DISC_IMAGE
            effectiveBucket == Bucket.IMAGE -> MediaKind.IMAGE
            effectiveBucket == Bucket.ARCHIVE -> MediaKind.ARCHIVE
            else -> MediaKind.UNKNOWN
        }
        var issueDate: String? = null
        // Periodicals: an explicit magazine word, or a month/season dated issue, in a book or document.
        if (((kind == MediaKind.BOOK || kind == MediaKind.DOCUMENT) &&
            (magazineRx.containsMatchIn(stem) || datedIssueRx.containsMatchIn(stem) ||
                (issueWordRx.containsMatchIn(stem) && yearMatch != null))) || kind == MediaKind.MAGAZINE) {
            kind = MediaKind.MAGAZINE
            issueDate = datedIssue(stem)?.value?.trim()
            datedIssue(stem)?.takeIf { it.range.first > 0 }?.let { markers.add(Marker(it.range.first, it.range.last + 1, "issue-date")) }
            magazineRx.find(stem)?.takeIf { it.range.first > 0 }?.let { markers.add(Marker(it.range.first, it.range.last + 1, "magazine")) }
            evidence.add(tr("media.media_recognizer.dated_or_labelled_magazine_issue", "Dated or labelled magazine issue"))
        }
        if (kind == MediaKind.TV_SEASON && episodeMatches.size > 1) ambiguities.add("episode-list-not-verified")
        if (seasonRangeEnd != null) ambiguities.add("multi-season-pack")

        // Comics: issue/volume markers; a bare 3-digit number is an issue only inside comic composition.
        var issue: Int? = null; var volume: Int? = null
        if (kind == MediaKind.COMIC || kind == MediaKind.MAGAZINE) {
            val im = issueRx.find(stem) ?: if (kind == MediaKind.MAGAZINE) null else bareIssueRx.findAll(stem).lastOrNull()?.takeIf { yearMatch == null || it.range.first != yearMatch.range.first }
            if (im != null) { issue = im.groupValues[1].toInt(); markers.add(Marker(im.range.first, im.range.last + 1, "issue")); evidence.add("Issue #$issue") }
            volumeRx.find(stem)?.let { v -> volume = v.groupValues[1].toInt(); markers.add(Marker(v.range.first, v.range.last + 1, "volume")) }
        }

        if (kind == MediaKind.SOFTWARE || kind == MediaKind.GAME) {
            versionRx.findAll(stem).forEach { markers.add(Marker(it.range.first, it.range.last + 1, "version")) }
            softwarePlatformRx.findAll(stem).forEach { markers.add(Marker(it.range.first, it.range.last + 1, "technical")) }
        }
        // --- title ---
        // "Complete" marks a TV pack; in "Beethoven - Complete Symphonies" it is part of the title.
        val video = kind.isTv || kind == MediaKind.MOVIE || kind == MediaKind.VIDEO
        val cutoff = markers.filter { it.start > 0 && (video || it.what != "complete") }.minOfOrNull { it.start } ?: stem.length
        var title = clean(stem.substring(0, cutoff))
        if (title.isEmpty() && yearMatch == null && years.isNotEmpty()) title = years.first().groupValues[1]
        var artist: String? = null
        if (kind == MediaKind.MUSIC_ALBUM || kind == MediaKind.AUDIOBOOK || kind == MediaKind.BOOK) {
            val musicTitle = clean(stem.substring(0, cutoff).replace(musicTitleTokensRx, ""))
            val parts = musicTitle.split(Regex("\\s[-–—]\\s"), limit = 2)
            if (parts.size == 2 && parts.all { it.isNotBlank() }) {
                artist = clean(parts[0]).takeUnless { variousArtistsRx.matches(it) }; title = clean(parts[1])
                evidence.add(tr("media.media_recognizer.creator_title_separator", "Creator – title separator"))
            } else title = musicTitle
        }
        val episodeTitle = episodeMatches.singleOrNull()?.let { m ->
            val after = stem.substring(m.range.last + 1)
            val stop = markers.filter { it.start > m.range.last }.minOfOrNull { it.start - m.range.last - 1 } ?: after.length
            clean(after.substring(0, stop.coerceIn(0, after.length))).takeIf { it.length in 2..80 }
        }

        val pack = !kind.isTv && kind != MediaKind.ADULT && multiWorkPackRx.containsMatchIn(stem)
        if (pack) { ambiguities.add("multi-work-pack"); evidence.add(tr("media.media_recognizer.several_works_in_one_transfer",
            "Several works in one transfer")) }
        // " - 13" before "January 2024" or a track number is only an episode in video.
        if (!video && absolute != null) {
            evidence.remove(absoluteEvidence)
            absolute = null; ambiguities.remove("absolute-episode-number")
        }
        // --- confidence ---
        val confidence = when {
            title.isEmpty() -> MediaConfidence.NONE
            pack -> MediaConfidence.NONE
            kind == MediaKind.UNKNOWN -> MediaConfidence.NONE
            kind == MediaKind.ADULT -> MediaConfidence.LOW
            kind == MediaKind.TV_EPISODE && season != null -> MediaConfidence.HIGH
            kind == MediaKind.TV_SEASON && season != null -> MediaConfidence.MEDIUM
            kind == MediaKind.MOVIE && year != null && (effectiveBucket == Bucket.VIDEO || hasVideoTokens) -> MediaConfidence.MEDIUM
            (kind == MediaKind.MUSIC_ALBUM || kind == MediaKind.BOOK) && artist != null -> MediaConfidence.MEDIUM
            kind == MediaKind.BOOK || kind == MediaKind.COMIC || kind == MediaKind.AUDIOBOOK -> MediaConfidence.LOW
            else -> MediaConfidence.LOW
        }
        if (ambiguities.isNotEmpty() && confidence == MediaConfidence.HIGH && "multiple-episode-markers" in ambiguities) {
            return finish(raw, interpretation, kind, MediaConfidence.MEDIUM, title, year, yearRange, season, episode, lastEpisode,
                absolute, episodeTitle, issue, volume, artist, editions, evidence, ambiguities).copy(issueDate = issueDate, lastSeason = seasonRangeEnd)
        }
        return finish(raw, interpretation, kind, confidence, title, year, yearRange, season, episode, lastEpisode,
            absolute, episodeTitle, issue, volume, artist, editions, evidence, ambiguities).copy(issueDate = issueDate, lastSeason = seasonRangeEnd)
    }

    fun recognize(name: String, files: List<MediaFileHint> = emptyList()) = recognize(MediaRecognitionInput(name, files))

    /**
     * Refine a proposal with the file's own embedded tags (album/artist/year), which are stronger
     * evidence than filename parsing for music and audiobooks. Still a local proposal, never a
     * verified catalog identity; the raw name and its spans are untouched.
     */
    fun withEmbeddedTags(r: MediaRecognition, tags: io.github.gamesbyian.chunks.media.inspection.EmbeddedMediaTags): MediaRecognition {
        // A discography or collection holds several works: one file's tags never name the whole transfer.
        if ("multi-work-pack" in r.ambiguities) return r
        if (r.kind == MediaKind.ADULT || !tags.hasIdentity) return r
        if (tags.format == io.github.gamesbyian.chunks.media.inspection.EmbeddedTagFormat.COMIC_INFO) {
            if (r.kind != MediaKind.COMIC && r.kind != MediaKind.UNKNOWN && r.kind != MediaKind.ARCHIVE) return r
            return r.copy(kind = MediaKind.COMIC, title = tags.album, issue = tags.track ?: r.issue, year = tags.year ?: r.year,
                artist = tags.artist ?: r.artist, confidence = MediaConfidence.HIGH, evidence = r.evidence + tr("media.media_recognizer.embedded_comicinfo",
                    "Embedded ComicInfo"))
        }
        if (tags.format == io.github.gamesbyian.chunks.media.inspection.EmbeddedTagFormat.EPUB) {
            if (r.kind != MediaKind.BOOK && r.kind != MediaKind.UNKNOWN && r.kind != MediaKind.DOCUMENT) return r
            return r.copy(kind = MediaKind.BOOK, title = tags.album, year = tags.year ?: r.year, artist = tags.artist ?: r.artist,
                isbn = tags.isbn ?: r.isbn,
                confidence = if (tags.artist != null) MediaConfidence.HIGH else MediaConfidence.MEDIUM,
                evidence = r.evidence + tr("media.media_recognizer.embedded_epub_metadata", "Embedded EPUB metadata"))
        }
        val audiobook = r.kind == MediaKind.AUDIOBOOK || tags.format == io.github.gamesbyian.chunks.media.inspection.EmbeddedTagFormat.MP4 &&
            Regex("(?i)audiobook|unabridged|abridged").containsMatchIn(tags.album ?: "")
        val kind = when {
            audiobook -> MediaKind.AUDIOBOOK
            r.kind == MediaKind.MUSIC_ALBUM || r.kind == MediaKind.AUDIO || r.kind == MediaKind.UNKNOWN -> MediaKind.MUSIC_ALBUM
            else -> return r // embedded audio tags never reclassify video, books or software
        }
        val album = if (kind == MediaKind.AUDIOBOOK) tags.album!!.replace(Regex("(?i)\\s*[\\[(](?:un)?abridged[\\])]"), "").trim() else tags.album!!
        return r.copy(kind = kind, title = album, artist = tags.albumArtist ?: tags.artist, year = tags.year ?: r.year,
            confidence = MediaConfidence.HIGH, evidence = r.evidence + tr("media.media_recognizer.embedded_tags",
                "Embedded {tagsFormatName} tags",
                tags.format.name))
    }

    private fun finish(raw: String, interpretation: MediaNameInterpretation, kind: MediaKind, confidence: MediaConfidence,
                       title: String, year: Int?, yearRange: IntRange?, season: Int?, episode: Int?, lastEpisode: Int?,
                       absolute: Int?, episodeTitle: String?, issue: Int?, volume: Int?, artist: String?,
                       editions: List<String>, evidence: List<String>, ambiguities: Set<String>) =
        MediaRecognition(raw, VERSION, interpretation, kind, confidence, title.ifEmpty { null }, year, yearRange,
            season, episode, lastEpisode, absolute, episodeTitle, issue, volume, artist?.ifEmpty { null }, editions,
            evidence, ambiguities)

    private data class Composition(
        val bucket: Bucket?,
        val evidence: String?,
        val multipleVideoEpisodes: Boolean,
        val adult: Boolean
    )

    private class FileKindEvidence {
        var count = 0
        var bytes = 0.0
        val extensions = linkedSetOf<String>()
    }

    private fun composition(files: List<MediaFileHint>, adultName: Boolean): Composition {
        val kinds = linkedMapOf<Bucket, FileKindEvidence>()
        var adult = adultName
        var primary = 0
        var totalBytes = 0.0
        var allSized = true
        var firstEpisode: String? = null
        var multipleVideoEpisodes = false
        for (file in files) {
            if (!adult) adult = adultRx.containsMatchIn(file.path)
            val leaf = file.path.substringAfterLast('/')
            val extension = leaf.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val bucket = bucketByExt[extension] ?: continue
            if (bucket == Bucket.SIDECAR) continue
            val evidence = kinds.getOrPut(bucket, ::FileKindEvidence)
            primary++
            evidence.count++
            val size = file.sizeBytes
            if (size == null) allSized = false
            else {
                val bytes = size.toDouble()
                totalBytes += bytes
                evidence.bytes += bytes
            }
            if (evidence.extensions.size < 3) evidence.extensions.add(extension)
            if (bucket == Bucket.VIDEO && !multipleVideoEpisodes) {
                episodeRx.find(leaf)?.let { episode ->
                    val key = episode.groupValues[1] + "x" + episode.groupValues[2]
                    if (firstEpisode == null) firstEpisode = key
                    else if (firstEpisode != key) multipleVideoEpisodes = true
                }
            }
        }
        // If any primary size is unknown, count files. Keep the first reported kind on a tie.
        fun weight(evidence: FileKindEvidence) = if (allSized) evidence.bytes else evidence.count.toDouble()
        val dominant = kinds.entries.maxByOrNull { weight(it.value) }
            ?: return Composition(null, null, false, adult)
        val total = if (allSized && totalBytes > 0) totalBytes else primary.toDouble()
        if (weight(dominant.value) / total < 0.6)
            return Composition(null, tr("media.media_recognizer.mixed_file_types_not_classified", "Mixed file types; not classified"), multipleVideoEpisodes, adult)
        val extensions = dominant.value.extensions.joinToString("/") { ".$it" }
        return Composition(dominant.key, tr("media.media_recognizer.mostly_files_of",
            "Mostly {extensions} files ({dominantValueCount} of {filesCount})",
            extensions, dominant.value.count, files.size),
            multipleVideoEpisodes, adult)
    }

    private fun clean(s: String): String = s.replace(Regex("[\\[\\](){}]"), " ")
        .replace(Regex("\\s+"), " ").trim(' ', '-', '–', '—', '.', ',', ':', ';', '+', '~', '_')
        .replace(Regex("\\s+"), " ").trim()

    private fun normalizeEdition(token: String): String {
        val t = token.lowercase(Locale.ROOT).replace(Regex("[ ._-]+"), " ")
        return when {
            t.startsWith("extended") -> "Extended"
            t == "unrated" -> "Unrated"
            t == "uncut" -> "Uncut"
            t == "remastered" -> "Remastered"
            t.startsWith("director") || t == "dc" -> tr("media.media_recognizer.directors_cut", "Director's Cut")
            t.startsWith("theatrical") -> "Theatrical"
            t == "imax" -> "IMAX"
            t == "criterion" -> "Criterion"
            t == "final cut" -> tr("media.media_recognizer.final_cut", "Final Cut")
            t.startsWith("special") -> tr("media.media_recognizer.special_edition", "Special Edition")
            t.contains("anniversary") -> Regex("^\\d{1,3}(?:st|nd|rd|th)").find(t)?.let { tr("media.media_recognizer.anniversary_edition",
                "{value} Anniversary Edition",
                it.value) } ?: tr("media.media_recognizer.anniversary_edition_2",
                "Anniversary Edition")
            t.startsWith("ultimate") -> tr("media.media_recognizer.ultimate_edition", "Ultimate Edition")
            t.startsWith("collector") -> tr("media.media_recognizer.collectors_edition", "Collector's Edition")
            t.startsWith("deluxe") -> tr("media.media_recognizer.deluxe_edition", "Deluxe Edition")
            t == "open matte" -> tr("media.media_recognizer.open_matte", "Open Matte")
            t == "redux" -> "Redux"
            else -> token
        }
    }
}
