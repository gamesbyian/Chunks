package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Presentation-only media identity types. Nothing here can rename, move or mutate a
 * transfer: the raw transfer name and torrent metainfo always remain authoritative.
 */
enum class MediaKind(private val labelMessage: Message) {
    MOVIE(message("common.movie", "Movie")), TV_SERIES(message("common.tv_series", "TV series")), TV_SEASON(message("media.media_model.tv_season", "TV season")), TV_EPISODE(message("common.tv_episode", "TV episode")),
    VIDEO(message("common.video", "Video")), MUSIC_ALBUM(message("media.media_model.album", "Album")), AUDIO(message("common.audio", "Audio")), AUDIOBOOK(message("common.audiobook", "Audiobook")), BOOK(message("common.book", "Book")),
    COMIC(message("common.comic", "Comic")), MAGAZINE(message("media.media_model.magazine", "Magazine")), GAME(message("common.game", "Game")), SOFTWARE(message("common.software", "Software")), DISC_IMAGE(message("media.media_model.disc_image",
        "Disc image")),
    ARCHIVE(message("common.archive", "Archive")), DOCUMENT(message("common.document", "Document")), IMAGE(message("common.images", "Images")), ADULT(message("media.media_model.adult", "Adult")), UNKNOWN(message("media.media_model.transfer", "Transfer"));
    val label: String get() = labelMessage.text

    val isTv: Boolean get() = this == TV_SERIES || this == TV_SEASON || this == TV_EPISODE

    /** Kinds that may be compared as the same family when matching provider records. */
    fun compatibleWith(other: MediaKind): Boolean = this == other || (isTv && other.isTv) ||
        (this == VIDEO && (other == MOVIE || other.isTv)) || (other == VIDEO && (this == MOVIE || isTv)) ||
        (this == AUDIO && (other == MUSIC_ALBUM || other == AUDIOBOOK)) ||
        (other == AUDIO && (this == MUSIC_ALBUM || this == AUDIOBOOK)) ||
        (this == AUDIOBOOK && other == BOOK) || (this == BOOK && other == AUDIOBOOK)
}

/** Ordinal confidence; never presented as a fabricated percentage. */
enum class MediaConfidence { NONE, LOW, MEDIUM, HIGH }

enum class ArtworkRole { SQUARE, POSTER, BANNER, THUMB }

/** Category preferences guide selection; decoded images always retain their actual proportions. */
val MediaKind.preferredArtworkRatio: Float get() = when (this) {
    MediaKind.MOVIE, MediaKind.TV_SERIES, MediaKind.TV_SEASON, MediaKind.TV_EPISODE,
    MediaKind.BOOK, MediaKind.COMIC -> 2f / 3f
    MediaKind.MAGAZINE -> 3f / 4f
    else -> 1f
}
val MediaKind.preferredArtworkRole: ArtworkRole get() =
    if (preferredArtworkRatio < 1f) ArtworkRole.POSTER else ArtworkRole.SQUARE

data class ArtworkCandidate(
    val provider: String,
    val url: String,
    val role: ArtworkRole,
    val width: Int? = null,
    val height: Int? = null,
    val language: String? = null,
    /** Set when the image depicts one specific season; never reused for another season. */
    val season: Int? = null,
    /** Found by the user's explicit "Find more images"; never chosen automatically ahead of the match's own images. */
    val gallery: Boolean = false,
    /** Who made the image and its licence ("Mozilla, MPL 2.0 · Wikimedia Commons"), shown in Details with the match. */
    val credit: String? = null
) {
    init {
        // Remote art is HTTPS only; "local:<digest>" names a user-imported derivative in app storage.
        require(url.startsWith("https://") || (provider == LOCAL_PROVIDER && url.matches(Regex("local:[0-9a-f]{40}")))) { tr("media.media_model.artwork_must_be_https",
            "Artwork must be HTTPS") }
        require(width == null || width > 0); require(height == null || height > 0)
    }
}

const val LOCAL_PROVIDER = "user"

/** A creator the provider record itself identifies, e.g. `musicbrainz:artist:<mbid>`; names alone never join. */
data class MediaCreatorRef(val id: String, val name: String) {
    init {
        require(id.length in 3..256 && id.matches(Regex("[a-z][a-z0-9-]*:[a-z][a-z0-9-]*:[A-Za-z0-9][A-Za-z0-9_.-]*")))
        require(name.isNotBlank() && name.length <= 200)
    }
    companion object {
        fun of(id: String, name: String?): MediaCreatorRef? = name?.trim()?.let { n -> runCatching { MediaCreatorRef(id, n) }.getOrNull() }
    }
}

data class MediaAttribution(val providerName: String, val license: String, val pageUrl: String?)

/** Named references kept, indexed and searched per record; the last ones are repeated cast credits. */
internal const val MAX_CREATOR_REFS = 48

/** A typed provider record normalized into Chunks terms. [ref] is the provider-scoped identity. */
data class MediaCandidate(
    val ref: MediaMetadataCacheKey,
    val kind: MediaKind,
    val title: String,
    val year: Int? = null,
    val originalTitle: String? = null,
    val creators: List<String> = emptyList(),
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String? = null,
    val overview: String? = null,
    val genres: List<String> = emptyList(),
    val artwork: List<ArtworkCandidate> = emptyList(),
    val attribution: MediaAttribution,
    /** Provider's own relevance hint; used only as a tie-breaker. */
    val providerScore: Double? = null,
    /** Other provider-scoped identifiers the record itself asserts (e.g. TVmaze → IMDb/TheTVDB). */
    val crossReferences: List<MediaMetadataCacheKey> = emptyList(),
    /** Alternative titles the record itself lists (romanized, translated, native script). */
    val aliases: List<String> = emptyList(),
    /** Provider-identified creators (artist, author); feeds exact Similar Transfers credits. */
    val creatorRefs: List<MediaCreatorRef> = emptyList(),
    /** Provider-identified film series this work belongs to (e.g. a TMDB collection). */
    val franchise: MediaCreatorRef? = null
) {
    init { require(title.isNotBlank()) }
}

/** What the user sees; matches TRANSFER-ARTWORK "Automatic / Suggested / Chosen by you / Couldn't identify". */
enum class MediaAssignmentState(private val labelMessage: Message) {
    NOT_LOOKED_UP(message("common.not_identified", "Not identified")),
    AUTOMATIC(message("common.automatic", "Automatic")),
    SUGGESTED(message("common.suggested", "Suggested")),
    CHOSEN_BY_USER(message("common.chosen_by_you", "Chosen by you")),
    COULDNT_IDENTIFY(message("media.media_model.couldnt_identify", "Couldn't identify")),
    CATEGORY_ART_BY_USER(message("media.media_model.category_art_chosen_by_you", "Category art chosen by you"));
    val label: String get() = labelMessage.text
}

/** Uniform fit, preserving every source edge even for unusual manual banners or narrow covers. */
fun artworkBounds(width: Int, height: Int, maxWidth: Float, maxHeight: Float): Pair<Float, Float> {
    require(width > 0 && height > 0 && maxWidth > 0 && maxHeight > 0)
    val scale = minOf(maxWidth / width, maxHeight / height)
    return width * scale to height * scale
}
