package io.github.gamesbyian.chunks.media.providers

import io.github.gamesbyian.chunks.media.ArtworkCandidate
import io.github.gamesbyian.chunks.media.ArtworkRole
import io.github.gamesbyian.chunks.media.Json
import io.github.gamesbyian.chunks.media.MediaAttribution
import io.github.gamesbyian.chunks.media.MediaCandidate
import io.github.gamesbyian.chunks.media.MediaCreatorRef
import io.github.gamesbyian.chunks.media.MediaHttp
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.media.MediaLookupQuery
import io.github.gamesbyian.chunks.media.MediaMetadataProvider
import io.github.gamesbyian.chunks.media.MediaProviderInfo
import io.github.gamesbyian.chunks.media.MediaProviderOutcome
import io.github.gamesbyian.chunks.media.ProviderHttp
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import io.github.gamesbyian.chunks.l10n.tr

/**
 * MusicBrainz WS/2 release-group search + Cover Art Archive front image. No key; meaningful
 * User-Agent required; ~1 request/second per IP (we use 1.1 s). Core data CC0; CAA images have
 * their own rights and may 404 (handled as missing artwork). The release *group* is the album
 * identity; an artist portrait is never used as album art.
 */
class MusicBrainzProvider : MediaMetadataProvider {
    override val info = MediaProviderInfo(
        id = ID, displayName = "MusicBrainz",
        kinds = setOf(MediaKind.MUSIC_ALBUM),
        license = tr("providers.music_brainz_provider.cc0_data_cover_images_their_owners_via",
            "CC0 (data); cover images © their owners via Cover Art Archive"),
        attribution = tr("providers.music_brainz_provider.album_data_from_musicbrainz_covers_from_the",
            "Album data from MusicBrainz; covers from the Cover Art Archive"),
        termsUrl = "https://musicbrainz.org/doc/MusicBrainz_API", minIntervalMs = 1_100,
        apiHosts = setOf("musicbrainz.org"),
        artworkHosts = setOf("coverartarchive.org", ".archive.org"))

    override fun search(query: MediaLookupQuery, http: MediaHttp): MediaProviderOutcome {
        val lucene = buildString {
            append("releasegroup:\"").append(luceneEscape(query.title)).append('"')
            query.creator?.let { append(" AND artist:\"").append(luceneEscape(it)).append('"') }
        }
        return ProviderHttp.searchJson(http, info,
            "https://musicbrainz.org/ws/2/release-group/?query=${ProviderHttp.enc(lucene)}&fmt=json&limit=8") { json ->
            val groups = json.get("release-groups") as? Json.Arr ?: return@searchJson MediaProviderOutcome.BadSchema("Missing release-groups")
            val candidates = groups.items.mapNotNull { g ->
                val id = g["id"]?.string?.takeIf { it.matches(UUID) } ?: return@mapNotNull null
                val title = g["title"]?.string?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val credits = g["artist-credit"]?.array ?: emptyList()
                val artists = credits.mapNotNull { it["name"]?.string }
                // The "Various Artists" placeholder would relate every compilation to every other.
                val artistRefs = credits.mapNotNull { c -> c["artist"]?.get("id")?.string?.takeIf { it.matches(UUID) && it != VARIOUS_ARTISTS }
                    ?.let { MediaCreatorRef.of("$ID:artist:$it", c["artist"]?.get("name")?.string ?: c["name"]?.string) } }.take(4)
                val secondary = g["secondary-types"]?.array?.mapNotNull { it.string } ?: emptyList()
                MediaCandidate(
                    ref = MediaMetadataCacheKey(ID, "release-group", id), kind = MediaKind.MUSIC_ALBUM, title = title,
                    year = ProviderHttp.year(g["first-release-date"]?.string), creators = artists, creatorRefs = artistRefs,
                    genres = listOfNotNull(g["primary-type"]?.string) + secondary,
                    artwork = listOf(ArtworkCandidate(ID, "https://coverartarchive.org/release-group/$id/front-500", ArtworkRole.SQUARE, 500, 500)),
                    attribution = MediaAttribution("MusicBrainz", "CC0", "https://musicbrainz.org/release-group/$id"),
                    providerScore = g["score"]?.double?.div(100.0))
            }
            if (candidates.isEmpty()) MediaProviderOutcome.NotFound else MediaProviderOutcome.Found(candidates)
        }
    }

    override val refinesWithoutSeason: Boolean get() = true

    /**
     * A matched release group gains its community genres (top three by votes) from one lookup with
     * `inc=genres`; its release types stay after them. Any failure keeps [candidate].
     */
    override fun refine(candidate: MediaCandidate, query: MediaLookupQuery, http: MediaHttp): MediaCandidate {
        if (candidate.ref.provider != ID || candidate.ref.entityType != "release-group") return candidate
        val id = candidate.ref.externalId.takeIf { it.matches(UUID) } ?: return candidate
        val json = ProviderHttp.readJson(http, info, "https://musicbrainz.org/ws/2/release-group/$id?inc=genres&fmt=json") ?: return candidate
        val genres = json["genres"]?.array.orEmpty()
            .mapNotNull { g -> g["name"]?.string?.trim()?.takeIf { it.isNotEmpty() && it.length <= 40 }?.let { it to (g["count"]?.long ?: 0) } }
            .filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }.distinct().take(3)
        if (genres.isEmpty()) return candidate
        return candidate.copy(genres = (genres + candidate.genres).distinct().take(5))
    }

    override val offersMoreArtwork get() = true

    /** Front covers of this release group's individual releases (editions) that the Cover Art Archive holds. */
    override fun moreArtwork(candidate: MediaCandidate, http: MediaHttp): List<ArtworkCandidate> {
        if (candidate.ref.provider != ID || candidate.ref.entityType != "release-group") return emptyList()
        val id = candidate.ref.externalId.takeIf { it.matches(UUID) } ?: return emptyList()
        val json = ProviderHttp.readJson(http, info, "https://musicbrainz.org/ws/2/release?release-group=$id&fmt=json&limit=25") ?: return emptyList()
        return (json["releases"] as? Json.Arr)?.items.orEmpty().asSequence()
            .filter { it["cover-art-archive"]?.get("front")?.bool == true }
            .mapNotNull { r -> r["id"]?.string?.takeIf { it.matches(UUID) } }.distinct().take(12)
            .map { ArtworkCandidate(ID, "https://coverartarchive.org/release/$it/front-500", ArtworkRole.SQUARE, gallery = true) }
            .toList()
    }

    private fun luceneEscape(s: String) = s.replace(Regex("([+\\-!(){}\\[\\]^\"~*?:\\\\/]|&&|\\|\\|)"), "\\\\$1")

    companion object {
        internal const val VARIOUS_ARTISTS = "89ad4ac3-39f7-470e-963a-56509c546377"
        const val ID = "musicbrainz"
        private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
