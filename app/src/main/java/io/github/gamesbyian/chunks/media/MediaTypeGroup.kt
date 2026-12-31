package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/**
 * The broad kinds a person browses transfers by. Adult content has no group of its own: it is only
 * ever shown under "Any type", never counted or offered as a choice.
 */
enum class MediaTypeGroup(private val labelMessage: Message) {
    MOVIES(message("common.movies", "Movies")), TV(Message { "TV" }), VIDEO(message("media.media_type_group.other_video", "Other video")), MUSIC(message("common.music", "Music")), AUDIOBOOKS(message("media.media_type_group.audiobooks", "Audiobooks")),
    BOOKS(message("common.books", "Books")), COMICS(message("common.comics", "Comics")), MAGAZINES(message("common.magazines", "Magazines")), GAMES(message("common.games", "Games")), SOFTWARE(message("common.software", "Software")),
    DISC_IMAGES(message("media.media_type_group.disc_images", "Disc images")), ARCHIVES(message("media.media_type_group.archives", "Archives")), DOCUMENTS(message("media.media_type_group.documents", "Documents")), IMAGES(message("common.images", "Images")), OTHER(message("common.other", "Other"));
    val label: String get() = labelMessage.text

    companion object {
        fun of(kind: MediaKind): MediaTypeGroup? = when (kind) {
            MediaKind.MOVIE -> MOVIES
            MediaKind.TV_SERIES, MediaKind.TV_SEASON, MediaKind.TV_EPISODE -> TV
            MediaKind.VIDEO -> VIDEO
            MediaKind.MUSIC_ALBUM, MediaKind.AUDIO -> MUSIC
            MediaKind.AUDIOBOOK -> AUDIOBOOKS
            MediaKind.BOOK -> BOOKS
            MediaKind.COMIC -> COMICS
            MediaKind.MAGAZINE -> MAGAZINES
            MediaKind.GAME -> GAMES
            MediaKind.SOFTWARE -> SOFTWARE
            MediaKind.DISC_IMAGE -> DISC_IMAGES
            MediaKind.ARCHIVE -> ARCHIVES
            MediaKind.DOCUMENT -> DOCUMENTS
            MediaKind.IMAGE -> IMAGES
            MediaKind.UNKNOWN -> OTHER
            MediaKind.ADULT -> null
        }

        /**
         * The group a transfer is browsed under: the person's category choice or confirmed match when
         * there is one, otherwise what its name says. A name recognized as adult always stays ungrouped.
         */
        fun forTransfer(originalName: String, chosen: MediaKind?): MediaTypeGroup? {
            val recognized = MediaRecognizer.recognize(originalName).kind
            if (recognized == MediaKind.ADULT) return null
            return of(chosen ?: recognized)
        }
    }
}
