package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.MediaContentMember
import io.github.gamesbyian.chunks.model.MediaCreditRole
import io.github.gamesbyian.chunks.model.MediaPersonCredit
import io.github.gamesbyian.chunks.model.MediaTransferMembers
import io.github.gamesbyian.chunks.model.MediaWorkLink
import io.github.gamesbyian.chunks.model.UnifiedTransferKey

/**
 * Feeds confirmed media identities into the shared, offline [io.github.gamesbyian.chunks.model.MediaRelationIndex]
 * (Similar Transfers) instead of building a parallel resolver. Only AUTOMATIC or CHOSEN_BY_USER
 * matches count for media facets; unconfirmed transfers retain their exact torrent key, but no facets.
 * Facets are provider-qualified (`tvmaze:show:475`), so equal titles never join on their own.
 */
object MediaRelationBridge {
    private val qualifiedId = Regex("[a-z][a-z0-9-]*:[a-z][a-z0-9-]*:[A-Za-z0-9][A-Za-z0-9_.-]*")

    fun members(key: UnifiedTransferKey, assignment: TransferMediaAssignment?): MediaTransferMembers {
        val unidentified = MediaTransferMembers(key, emptyList())
        val m = assignment?.takeIf { it.key == MediaTransferKey.of(key) }?.displayMatch ?: return unidentified
        val id = "${m.ref.provider}:${m.ref.entityType}:${m.ref.externalId}"
        if (id.length !in 3..256 || !qualifiedId.matches(id)) return unidentified
        if (m.kind.isTv && (m.season?.let { it < 0 } == true || m.episode?.let { it < 0 } == true)) return unidentified
        val member = when {
            m.kind.isTv && m.season != null && m.episode != null ->
                MediaContentMember("media:episode", seriesId = id, season = m.season, episode = m.episode, credits = credits(m),
                    equivalentIds = equivalents(m), storyIds = stories(m, id), specificTopics = topics(m),
                links = links(m, id), universes = named(m, "wikidata:universe:", 2), characters = named(m, "wikidata:character:", 4),
                source = m.attribution.providerName.takeIf(String::isNotBlank))
            m.kind.isTv -> MediaContentMember("media:series", seriesId = id, credits = credits(m), equivalentIds = equivalents(m),
                storyIds = stories(m, id), specificTopics = topics(m),
                links = links(m, id), universes = named(m, "wikidata:universe:", 2), characters = named(m, "wikidata:character:", 4),
                source = m.attribution.providerName.takeIf(String::isNotBlank))
            else -> MediaContentMember("media:work", workId = id, credits = credits(m), equivalentIds = equivalents(m),
                storyIds = stories(m, id), specificTopics = topics(m),
                links = links(m, id), universes = named(m, "wikidata:universe:", 2), characters = named(m, "wikidata:character:", 4),
                source = m.attribution.providerName.takeIf(String::isNotBlank),
                // A provider-identified film series joins its films ("Same series"); a name alone never does.
                seriesId = m.franchise?.id?.takeIf { (m.kind == MediaKind.MOVIE || m.kind == MediaKind.GAME) &&
                    it.startsWith("${m.ref.provider}:collection:") })
        }
        return MediaTransferMembers(key, listOf(member))
    }

    /**
     * Cross-provider ids the record itself states for the same show or film: an IMDb title (shows and
     * films alike) or a TheTVDB series (shows only). Other cross-references (e.g. per-season anime ids) are
     * not treated as equivalent.
     */
    private fun equivalents(m: MediaCandidate): Set<String> = m.crossReferences.mapNotNull { x ->
        when {
            x.provider == "imdb" && x.entityType == "title" && x.externalId.matches(IMDB) -> "imdb:title:${x.externalId}"
            // A TMDB id another provider states equals that TMDB record's own facet id.
            x.provider == "tmdb" && x.externalId.matches(DIGITS) &&
                (x.entityType == "movie" && m.kind == MediaKind.MOVIE || x.entityType == "tv" && m.kind.isTv) ->
                "tmdb:${x.entityType}:${x.externalId}"
            x.provider == "thetvdb" && x.entityType == "series" && m.kind.isTv && x.externalId.matches(DIGITS) ->
                "thetvdb:series:${x.externalId}"
            // Wikidata's stated AniList anime id equals that AniList record's own facet id.
            x.provider == "anilist" && x.entityType == "anime" && m.kind.isTv && m.ref.provider != "anilist" &&
                x.externalId.matches(DIGITS) -> "anilist:anime:${x.externalId}"
            else -> null
        }
    }.distinct().take(4).toSet()

    /**
     * An Open Library book work is its own story; a film or show carries the Open Library work it is
     * stated to be based on (`openlibrary:based-on:OL…W`, from Wikidata P144 → P648).
     */
    private fun stories(m: MediaCandidate, id: String): Set<String> = when {
        m.ref.provider == "openlibrary" && m.ref.entityType == "work" && (m.kind == MediaKind.BOOK || m.kind == MediaKind.AUDIOBOOK) -> setOf(id)
        m.kind == MediaKind.MOVIE || m.kind.isTv -> m.crossReferences.mapNotNull {
            when {
                it.provider == "openlibrary" && it.entityType == "based-on" && it.externalId.matches(OL_WORK) -> "openlibrary:work:${it.externalId}"
                // AniList's SOURCE manga: anime adapting the same manga, and that manga itself, share a story.
                it.provider == "anilist" && it.entityType == "source-manga" && m.ref.provider == "anilist" && it.externalId.matches(DIGITS) ->
                    "anilist:manga:${it.externalId}"
                else -> null
            }
        }.take(2).toSet()
        // A manga Wikidata states AniList's id for is its own story.
        m.kind == MediaKind.COMIC -> m.crossReferences.filter { it.provider == "anilist" && it.entityType == "manga" && it.externalId.matches(DIGITS) }
            .map { "anilist:manga:${it.externalId}" }.take(1).toSet()
        else -> emptySet()
    }
    private val OL_WORK = Regex("OL\\d{1,12}W")

    private val IMDB = Regex("tt\\d{5,10}")
    private val DIGITS = Regex("\\d{1,12}")

    /**
     * Only identities from providers whose role is known: MusicBrainz artists perform, Open Library
     * authors write, TVmaze episode guest-crew writers write that episode, TVmaze main cast act in the show,
     * TMDB cast act in that film or show, TMDB writing credits write that film or episode.
     */
    internal fun credits(m: MediaCandidate): Set<MediaPersonCredit> = m.creatorRefs.take(MAX_CREATOR_REFS).mapNotNull { c ->
        if (m.ref.provider == "wikidata" && m.kind == MediaKind.MOVIE &&
            (c.id.startsWith("wikidata:tmdb-director:") || c.id.startsWith("wikidata:tvmaze-director:"))) {
            val linked = c.id.removePrefix("wikidata:").replace("-director:", ":director:")
            return@mapNotNull runCatching { MediaPersonCredit(linked, MediaCreditRole.DIRECTOR, c.name) }.getOrNull()
        }
        if (m.ref.provider == "wikidata" && (m.kind == MediaKind.MOVIE || m.kind.isTv || m.kind == MediaKind.GAME)) {
            val nativeRole = when (c.id.substringBeforeLast(':')) {
                "wikidata:score-credit" -> MediaCreditRole.COMPOSER
                "wikidata:performance-credit" -> MediaCreditRole.PERFORMER.takeUnless { m.kind == MediaKind.GAME }
                else -> null
            }
            if (nativeRole != null) {
                val q = c.id.substringAfterLast(':')
                if (!q.matches(Regex("Q[1-9][0-9]{0,18}"))) return@mapNotNull null
                return@mapNotNull MediaPersonCredit("wikidata:musician:$q", nativeRole, c.name)
            }
        }
        if (c.id.startsWith("wikidata:tmdb-composer:") && m.ref.provider == "wikidata" &&
            (m.kind == MediaKind.MOVIE || m.kind.isTv || m.kind == MediaKind.GAME))
            return@mapNotNull runCatching { MediaPersonCredit("tmdb:composer:" + c.id.removePrefix("wikidata:tmdb-composer:"),
                MediaCreditRole.COMPOSER, c.name) }.getOrNull()
        if (c.id.startsWith("wikidata:composer:") && m.ref.provider == "wikidata" &&
            (m.kind == MediaKind.MOVIE || m.kind.isTv || m.kind == MediaKind.GAME))
            return@mapNotNull runCatching { MediaPersonCredit("musicbrainz:artist:" + c.id.removePrefix("wikidata:composer:"),
                MediaCreditRole.COMPOSER, c.name) }.getOrNull()
        if (c.id.startsWith("wikidata:performer:") && (m.kind == MediaKind.MOVIE || m.kind.isTv) && m.ref.provider == "wikidata")
            return@mapNotNull runCatching { MediaPersonCredit("musicbrainz:artist:" + c.id.removePrefix("wikidata:performer:"),
                MediaCreditRole.PERFORMER, c.name) }.getOrNull()
        // Wikidata states the film's main subject is this MusicBrainz artist: the same person/group ID albums use.
        if (c.id.startsWith("wikidata:about-artist:") && m.kind == MediaKind.MOVIE && m.ref.provider == "wikidata")
            return@mapNotNull runCatching { MediaPersonCredit("musicbrainz:artist:" + c.id.removePrefix("wikidata:about-artist:"),
                MediaCreditRole.BIOGRAPHICAL_SUBJECT, c.name) }.getOrNull()
        // Wikidata states this writer's TMDB person or Open Library author ID: the same person those sources credit.
        if (m.ref.provider == "wikidata" && (m.kind == MediaKind.MOVIE || m.kind == MediaKind.COMIC || m.kind == MediaKind.GAME)) {
            val bridged = when {
                c.id.startsWith("wikidata:tmdb-writer:") -> "tmdb:writer:" + c.id.removePrefix("wikidata:tmdb-writer:")
                c.id.startsWith("wikidata:ol-author:") -> "openlibrary:author:" + c.id.removePrefix("wikidata:ol-author:")
                c.id.startsWith("wikidata:tvmaze-writer:") -> "tvmaze:person:" + c.id.removePrefix("wikidata:tvmaze-writer:")
                else -> null
            }
            if (bridged != null) return@mapNotNull runCatching { MediaPersonCredit(bridged, MediaCreditRole.WRITER, c.name) }.getOrNull()
        }
        // The same for cast: Wikidata's stated TMDB or TVmaze person ID is the person those sources list as cast.
        if (m.ref.provider == "wikidata" && (m.kind == MediaKind.MOVIE || m.kind.isTv)) {
            val actor = when {
                c.id.startsWith("wikidata:tmdb-cast:") -> "tmdb:cast:" + c.id.removePrefix("wikidata:tmdb-cast:")
                c.id.startsWith("wikidata:tvmaze-cast:") -> "tvmaze:cast:" + c.id.removePrefix("wikidata:tvmaze-cast:")
                else -> null
            }
            if (actor != null) return@mapNotNull runCatching { MediaPersonCredit(actor, MediaCreditRole.ACTOR, c.name) }.getOrNull()
        }
        val role = when {
            c.id.startsWith("musicbrainz:artist:") && m.kind == MediaKind.MUSIC_ALBUM -> MediaCreditRole.PERFORMER
            c.id.startsWith("openlibrary:author:") && (m.kind == MediaKind.BOOK || m.kind == MediaKind.AUDIOBOOK) -> MediaCreditRole.WRITER
            c.id.startsWith("tvmaze:person:") && m.kind == MediaKind.TV_EPISODE && m.ref.provider == "tvmaze" -> MediaCreditRole.WRITER
            c.id.startsWith("tvmaze:cast:") && m.kind.isTv && m.ref.provider == "tvmaze" -> MediaCreditRole.ACTOR
            c.id.startsWith("tmdb:cast:") && (m.kind == MediaKind.MOVIE || m.kind.isTv) && m.ref.provider == "tmdb" -> MediaCreditRole.ACTOR
            c.id.startsWith("tmdb:composer:") && m.ref.provider == "tmdb" &&
                (m.kind == MediaKind.MOVIE || m.kind == MediaKind.TV_EPISODE) -> MediaCreditRole.COMPOSER
            c.id.startsWith("tmdb:director:") && m.ref.provider == "tmdb" &&
                (m.kind == MediaKind.MOVIE || m.kind == MediaKind.TV_EPISODE) -> MediaCreditRole.DIRECTOR
            c.id.startsWith("tvmaze:director:") && m.ref.provider == "tvmaze" && m.kind == MediaKind.TV_EPISODE -> MediaCreditRole.DIRECTOR
            c.id.startsWith("wikidata:director:") && m.ref.provider == "wikidata" && m.kind == MediaKind.MOVIE -> MediaCreditRole.DIRECTOR
            c.id.startsWith("tmdb:writer:") && (m.kind == MediaKind.MOVIE || m.kind == MediaKind.TV_EPISODE) &&
                m.ref.provider == "tmdb" -> MediaCreditRole.WRITER
            c.id.startsWith("anilist:writer:") && m.kind.isTv && m.ref.provider == "anilist" -> MediaCreditRole.WRITER
            c.id.startsWith("wikidata:cast:") && (m.kind == MediaKind.MOVIE || m.kind.isTv) && m.ref.provider == "wikidata" -> MediaCreditRole.ACTOR
            c.id.startsWith("wikidata:writer:") && m.ref.provider == "wikidata" &&
                (m.kind == MediaKind.MOVIE || m.kind == MediaKind.COMIC || m.kind == MediaKind.GAME) -> MediaCreditRole.WRITER
            else -> return@mapNotNull null
        }
        runCatching { MediaPersonCredit(c.id, role, c.name) }.getOrNull()
    }.toSet()

    /** A Wikidata work's stated main subjects (P921), by item, with their English names. */
    private fun topics(m: MediaCandidate) = named(m, "wikidata:topic:", 2)

    private fun named(m: MediaCandidate, prefix: String, most: Int): Map<String, String> =
        if (m.ref.provider != "wikidata") emptyMap()
        else m.creatorRefs.filter { it.id.startsWith(prefix) }.take(most).associate { it.id to it.name }

    /** Another Wikidata item this one states it follows, is followed by or is based on, named by that item's facet ID. */
    private fun links(m: MediaCandidate, own: String): Map<String, MediaWorkLink> =
        if (m.ref.provider != "wikidata") emptyMap() else m.crossReferences.mapNotNull { x ->
            val link = when (x.entityType.takeIf { x.provider == "wikidata" && x.externalId.matches(QID) }) {
                "follows" -> MediaWorkLink.FOLLOWS
                "followed-by" -> MediaWorkLink.FOLLOWED_BY
                "based-on-item" -> MediaWorkLink.BASED_ON
                else -> return@mapNotNull null
            }
            ("wikidata:item:${x.externalId}" to link).takeIf { it.first != own }
        }.take(8).toMap()
    private val QID = Regex("Q[1-9][0-9]{0,18}")

    /** Builds index input for the caller's already-authorized, visible inventory. */
    fun members(entries: Collection<Pair<UnifiedTransferKey, TransferMediaAssignment?>>): List<MediaTransferMembers> =
        entries.distinctBy { it.first }.map { (k, a) -> members(k, a) }
}
