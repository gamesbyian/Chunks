package io.github.gamesbyian.chunks.media

/**
 * The broad kinds a person browses transfers by. Adult content has no group of its own: it is only
 * ever shown under "Any type", never counted or offered as a choice.
 */
enum class MediaTypeGroup(val label: String) {
    MOVIES("Movies"), TV("TV"), VIDEO("Other video"), MUSIC("Music"), AUDIOBOOKS("Audiobooks"),
    BOOKS("Books"), COMICS("Comics"), MAGAZINES("Magazines"), GAMES("Games"), SOFTWARE("Software"),
    DISC_IMAGES("Disc images"), ARCHIVES("Archives"), DOCUMENTS("Documents"), IMAGES("Images"), OTHER("Other");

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
