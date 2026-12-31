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
 * TVmaze public API: no key, CC BY-SA 4.0 with attribution/link-back, "at least 20 calls / 10 s"
 * per IP (we use 1 call per 600 ms). Show images are posters; episode images are landscape stills.
 * Verified 2026-11-05 at https://www.tvmaze.com/api.
 */
class TvMazeProvider : MediaMetadataProvider {
    override val info = MediaProviderInfo(
        id = ID, displayName = "TVmaze",
        kinds = setOf(MediaKind.TV_SERIES, MediaKind.TV_SEASON, MediaKind.TV_EPISODE),
        license = "CC BY-SA 4.0", attribution = tr("providers.tv_maze_provider.tv_data_and_images_from_tvmaze_cc",
            "TV data and images from TVmaze (CC BY-SA)"),
        termsUrl = "https://www.tvmaze.com/api", minIntervalMs = 600,
        apiHosts = setOf("api.tvmaze.com"), artworkHosts = setOf("static.tvmaze.com"))

    override fun search(query: MediaLookupQuery, http: MediaHttp): MediaProviderOutcome {
        return ProviderHttp.searchJson(http, info, "https://api.tvmaze.com/search/shows?q=${ProviderHttp.enc(query.title)}") { json ->
            val items = (json as? Json.Arr)?.items ?: return@searchJson MediaProviderOutcome.BadSchema(tr("providers.tv_maze_provider.expected_array",
                "Expected array"))
            // TVmaze "weight" (0..100 popularity) is a better tiebreaker than its fuzzy search score.
            val candidates = items.mapNotNull { item -> item["show"]?.let { show(it, it["weight"]?.double?.div(100.0)) } }
            if (candidates.isEmpty()) MediaProviderOutcome.NotFound else MediaProviderOutcome.Found(candidates)
        }
    }

    override fun refine(candidate: MediaCandidate, query: MediaLookupQuery, http: MediaHttp): MediaCandidate {
        val id = candidate.ref.externalId
        val season = query.season ?: return candidate
        val episode = query.episode
        val withCast = actors(id, http).let { cast -> if (cast.isEmpty()) candidate
            else candidate.copy(creatorRefs = (candidate.creatorRefs + cast).distinctBy { it.id }) }
        return refineSeason(withCast, id, season, episode, http)
    }

    private fun refineSeason(candidate: MediaCandidate, id: String, season: Int, episode: Int?, http: MediaHttp): MediaCandidate {
        if (episode != null) {
            val json = ProviderHttp.readJson(http, info,
                "https://api.tvmaze.com/shows/${ProviderHttp.enc(id)}/episodebynumber?season=$season&number=$episode") ?: return candidate
            val name = json["name"]?.string ?: return candidate
            val still = image(json["image"], ArtworkRole.BANNER)
            val crew = json["id"]?.long?.let { episodeCrew(it, http) } ?: emptyList()
            return candidate.copy(creatorRefs = (crew + candidate.creatorRefs).distinctBy { it.id },
                kind = MediaKind.TV_EPISODE, season = json["season"]?.int ?: season,
                episode = json["number"]?.int ?: episode, episodeTitle = name,
                overview = ProviderHttp.plain(json["summary"]?.string) ?: candidate.overview,
                artwork = candidate.artwork + listOfNotNull(still),
                attribution = candidate.attribution.copy(pageUrl = json["url"]?.string?.takeIf { it.startsWith("https://www.tvmaze.com/") } ?: candidate.attribution.pageUrl))
        }
        val json = ProviderHttp.readJson(http, info, "https://api.tvmaze.com/shows/${ProviderHttp.enc(id)}/seasons") ?: return candidate
        val s = json.array.firstOrNull { it["number"]?.int == season } ?: return candidate
        // Season-specific art is preferred only once that exact season is established.
        val poster = image(s["image"], ArtworkRole.POSTER)?.copy(season = season)
        return candidate.copy(kind = MediaKind.TV_SEASON, season = season,
            artwork = listOfNotNull(poster) + candidate.artwork)
    }

    private fun show(s: Json, score: Double?): MediaCandidate? {
        val id = s["id"]?.long ?: return null
        val name = s["name"]?.string?.takeIf { it.isNotBlank() } ?: return null
        val externals = s["externals"]
        val cross = listOfNotNull(
            externals?.get("imdb")?.string?.takeIf { it.matches(Regex("tt\\d{5,10}")) }?.let { MediaMetadataCacheKey("imdb", "title", it) },
            externals?.get("thetvdb")?.long?.let { MediaMetadataCacheKey("thetvdb", "series", it.toString()) })
        val network = s["network"]?.get("name")?.string ?: s["webChannel"]?.get("name")?.string
        return MediaCandidate(
            ref = MediaMetadataCacheKey(ID, "show", id.toString()), kind = MediaKind.TV_SERIES, title = name,
            year = ProviderHttp.year(s["premiered"]?.string),
            creators = listOfNotNull(network),
            overview = ProviderHttp.plain(s["summary"]?.string),
            genres = s["genres"].let { g -> g?.array?.mapNotNull { it.string } ?: emptyList() }.take(5),
            artwork = listOfNotNull(image(s["image"], ArtworkRole.POSTER)),
            attribution = MediaAttribution("TVmaze", info.license,
                s["url"]?.string?.takeIf { it.startsWith("https://www.tvmaze.com/") }),
            providerScore = score, crossReferences = cross)
    }

    /** Show-level main cast in billing order (self appearances excluded); failures add nothing. */
    private fun actors(showId: String, http: MediaHttp): List<MediaCreatorRef> {
        val json = ProviderHttp.readJson(http, info, "https://api.tvmaze.com/shows/${ProviderHttp.enc(showId)}/cast") as? Json.Arr ?: return emptyList()
        return json.items.asSequence().filter { it["self"]?.bool != true }
            .mapNotNull { c -> val p = c["person"]; p?.get("id")?.long?.let { MediaCreatorRef.of("tvmaze:cast:$it", p["name"]?.string) } }
            .distinctBy { it.id }.take(6).toList()
    }

    override val offersMoreArtwork get() = true

    /** The show's image gallery: posters, banners and backgrounds (typography/logos are skipped). */
    override fun moreArtwork(candidate: MediaCandidate, http: MediaHttp): List<ArtworkCandidate> {
        if (candidate.ref.provider != ID || candidate.ref.entityType != "show") return emptyList()
        val id = candidate.ref.externalId.takeIf { it.matches(Regex("\\d{1,10}")) } ?: return emptyList()
        val json = ProviderHttp.readJson(http, info, "https://api.tvmaze.com/shows/$id/images") as? Json.Arr ?: return emptyList()
        val images = json.items.asSequence()
        val ordered = images.filter { it["main"]?.bool == true } + images.filter { it["main"]?.bool != true }
        return ordered.mapNotNull { img ->
            val role = when (img["type"]?.string) { "poster" -> ArtworkRole.POSTER; "banner", "background" -> ArtworkRole.BANNER; else -> null }
                ?: return@mapNotNull null
            val res = img["resolutions"]?.let { it["original"] ?: it["medium"] } ?: return@mapNotNull null
            val url = res["url"]?.string?.takeIf { it.startsWith("https://static.tvmaze.com/") } ?: return@mapNotNull null
            runCatching { ArtworkCandidate(ID, url, role, res["width"]?.int?.takeIf { it > 0 }, res["height"]?.int?.takeIf { it > 0 }, gallery = true) }.getOrNull()
        }.distinctBy { it.url }.take(MORE_IMAGES).toList()
    }

    /** Episode-specific writing and directing credits; absent or failed lookups add nothing. */
    private fun episodeCrew(episodeId: Long, http: MediaHttp): List<MediaCreatorRef> {
        val json = ProviderHttp.readJson(http, info, "https://api.tvmaze.com/episodes/$episodeId/guestcrew") as? Json.Arr ?: return emptyList()
        val writers = json.items.asSequence().filter { it["guestCrewType"]?.string?.lowercase()?.let { t -> WRITING.any { w -> t.contains(w) } } == true }
            .mapNotNull { c -> val p = c["person"]; p?.get("id")?.long?.let { MediaCreatorRef.of("tvmaze:person:$it", p["name"]?.string) } }
            .distinctBy { it.id }.take(4).toList()
        val directors = json.items.asSequence().filter { it["guestCrewType"]?.string == "Director" }.mapNotNull { row ->
            val person = row["person"] ?: return@mapNotNull null
            person["id"]?.long?.takeIf { it > 0 }?.let { MediaCreatorRef.of("tvmaze:director:$it", person["name"]?.string) }
        }.distinctBy { it.id }.take(3).toList()
        return writers + directors
    }

    private fun image(img: Json?, role: ArtworkRole): ArtworkCandidate? {
        val url = img?.get("original")?.string ?: img?.get("medium")?.string ?: return null
        if (!url.startsWith("https://static.tvmaze.com/")) return null
        return ArtworkCandidate(ID, url, role)
    }

    companion object {
        const val ID = "tvmaze"
        private const val MORE_IMAGES = 16
        private val WRITING = listOf("writer", "written", "story", "teleplay")
    }
}
