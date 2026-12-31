package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.l10n.tr

/** An artist, author or film series that a confirmed match's own provider record identifies. Never made from a name alone. */
data class MediaImageGroup(val ref: MediaCreatorRef, val noun: String) {
    /** "releases by Name", "films in Name". */
    val label: String get() = when (noun) {
        ARTIST -> tr("media.media_image_groups.releases_by", "releases by {refName}", ref.name)
        AUTHOR -> tr("media.media_image_groups.books_by", "books by {refName}", ref.name)
        else -> tr("media.media_image_groups.films_in", "films in {refName}", ref.name)
    }
    companion object {
        const val ARTIST = "artist"
        const val AUTHOR = "author"
        val SERIES: String get() = tr("common.film_series", "film series")
        // MusicBrainz's record for compilations stands for no artist at all.
        private const val VARIOUS_ARTISTS = "89ad4ac3-39f7-470e-963a-56509c546377"

        fun of(match: MediaCandidate): List<MediaImageGroup> {
            fun credited(noun: String, vararg prefixes: String) = match.creatorRefs.filter { ref ->
                prefixes.any(ref.id::startsWith) && !ref.id.endsWith(VARIOUS_ARTISTS)
            }.map { MediaImageGroup(it, noun) }
            return when (match.kind) {
                MediaKind.MUSIC_ALBUM, MediaKind.AUDIO -> credited(ARTIST, "musicbrainz:artist:")
                MediaKind.BOOK, MediaKind.AUDIOBOOK -> credited(AUTHOR, "openlibrary:author:")
                MediaKind.COMIC -> credited(AUTHOR, "anilist:writer:")
                MediaKind.MOVIE -> listOfNotNull(match.franchise?.takeIf { it.id.startsWith("tmdb:collection:") }
                    ?.let { MediaImageGroup(it, SERIES) })
                else -> emptyList()
            }.distinctBy { it.ref.id }.take(4)
        }
    }
}

/** One image for transfers identified later as part of [group]. Narrower title and season rules, and any own choice, win. */
data class MediaGroupImageRule(val group: MediaImageGroup, val image: ArtworkCandidate, val createdAtMs: Long) {
    companion object {
        /** The newest rule for one of [match]'s own groups. */
        fun best(rules: List<MediaGroupImageRule>, match: MediaCandidate): MediaGroupImageRule? {
            if (rules.isEmpty()) return null
            val ids = MediaImageGroup.of(match).map { it.ref.id }
            return rules.lastOrNull { it.group.ref.id in ids }
        }
    }
}
