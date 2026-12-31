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
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

/**
 * TMDB v3 movie/TV search. Requires the **user's own** API key or read-access token: Chunks never
 * ships a shared credential. TMDB's free tier is noncommercial with mandatory attribution
 * ("This product uses the TMDB API but is not endorsed or certified by TMDB").
 */
class TmdbProvider(private val credential: () -> String?) : MediaMetadataProvider {
    override val info = MediaProviderInfo(
        id = ID, displayName = "TMDB",
        kinds = setOf(MediaKind.MOVIE, MediaKind.TV_SERIES, MediaKind.TV_SEASON, MediaKind.TV_EPISODE),
        license = tr("providers.tmdb_provider.tmdb_terms_noncommercial_attribution_required",
            "TMDB terms (noncommercial, attribution required)"),
        attribution = tr("providers.tmdb_provider.this_product_uses_the_tmdb_api_but",
            "This product uses the TMDB API but is not endorsed or certified by TMDB"),
        termsUrl = "https://www.themoviedb.org/api-terms-of-use", minIntervalMs = 250,
        apiHosts = setOf("api.themoviedb.org"), artworkHosts = setOf("image.tmdb.org"),
        requiresUserKey = true)

    override fun isConfigured(): Boolean = credential()?.let { isPlausibleCredential(it) } == true

    override fun search(query: MediaLookupQuery, http: MediaHttp): MediaProviderOutcome {
        val key = credential()?.trim()?.takeIf { isPlausibleCredential(it) } ?: return MediaProviderOutcome.Unauthorized
        val movie = query.kind == MediaKind.MOVIE
        val path = if (movie) "search/movie" else "search/tv"
        val yearParam = query.year?.let { if (movie) "&year=$it" else "&first_air_date_year=$it" } ?: ""
        val api = Api(key, http)
        return api.search(
            "$path?query=${ProviderHttp.enc(query.title)}$yearParam&include_adult=false"
        ) { json ->
            val results = json.get("results") as? Json.Arr ?: return@search MediaProviderOutcome.BadSchema(tr("providers.tmdb_provider.missing_results",
                "Missing results"))
            val candidates = results.items.take(10).mapNotNull { r ->
                val id = r["id"]?.long ?: return@mapNotNull null
                if (r["adult"]?.bool == true) return@mapNotNull null
                val title = (if (movie) r["title"] else r["name"])?.string?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val original = (if (movie) r["original_title"] else r["original_name"])?.string?.takeIf { it != title }
                val date = (if (movie) r["release_date"] else r["first_air_date"])?.string
                MediaCandidate(
                    ref = MediaMetadataCacheKey(ID, if (movie) "movie" else "tv", id.toString()),
                    kind = if (movie) MediaKind.MOVIE else MediaKind.TV_SERIES, title = title, originalTitle = original,
                    year = ProviderHttp.year(date), overview = ProviderHttp.plain(r["overview"]?.string),
                    artwork = listOfNotNull(
                        r["poster_path"]?.string?.let(::imagePath)?.let { ArtworkCandidate(ID, "https://image.tmdb.org/t/p/w500$it", ArtworkRole.POSTER) },
                        r["backdrop_path"]?.string?.let(::imagePath)?.let { ArtworkCandidate(ID, "https://image.tmdb.org/t/p/w780$it", ArtworkRole.BANNER) }),
                    attribution = MediaAttribution("TMDB", info.license, "https://www.themoviedb.org/${if (movie) "movie" else "tv"}/$id"),
                    providerScore = r["popularity"]?.double?.let { minOf(1.0, it / 100.0) })
            }
            if (candidates.isEmpty()) MediaProviderOutcome.NotFound else MediaProviderOutcome.Found(candidates)
        }
    }

    override val refinesWithoutSeason: Boolean get() = true

    /**
     * A matched movie gains its film series (TMDB collection), billed cast (top six) and writing credits; a matched TV show gains its
     * billed cast plus, for a known season, that season's poster, and for a known episode its title,
     * overview, still and episode-only writers. Provider-qualified refs; any failure keeps what is known.
     */
    override fun refine(candidate: MediaCandidate, query: MediaLookupQuery, http: MediaHttp): MediaCandidate {
        if (candidate.ref.provider != ID) return candidate
        val id = candidate.ref.externalId.takeIf { it.matches(MEDIA_ID) } ?: return candidate
        val key = credential()?.trim()?.takeIf { isPlausibleCredential(it) } ?: return candidate
        val api = Api(key, http)
        return when (candidate.ref.entityType) {
            "movie" -> api.get("movie/$id?append_to_response=credits")?.let { json ->
                val franchise = json["belongs_to_collection"]?.let { col ->
                    col["id"]?.long?.let { MediaCreatorRef.of("tmdb:collection:$it", col["name"]?.string) } }
                val credits = json["credits"]
                val credited = withXrefs(if (credits == null) candidate else withCredits(candidate, cast(credits), crew(credits)),
                    json["imdb_id"]?.string, null)
                franchise?.let { credited.copy(franchise = it) } ?: credited
            } ?: candidate
            "tv" -> {
                val season = query.season
                val episode = query.episode
                // The exact season/episode is checked first: a show without it (e.g. while telling
                // same-title shows apart) costs one request and gains nothing.
                val placed = when {
                    season == null -> candidate
                    episode != null -> episode(candidate, api.get("tv/$id/season/$season/episode/$episode"), season, episode)
                    else -> season(candidate, api.get("tv/$id/season/$season"), season)
                }
                if (season != null && placed === candidate) return candidate
                api.get("tv/$id?append_to_response=credits,external_ids")?.let { show ->
                    val credited = show["credits"]?.let { withCredits(placed, cast(it), emptyList()) } ?: placed
                    withXrefs(credited, show["external_ids"]?.get("imdb_id")?.string, show["external_ids"]?.get("tvdb_id")?.long)
                } ?: placed
            }
            else -> candidate
        }
    }

    override val offersMoreArtwork get() = isConfigured()

    /** The movie's or show's posters and backdrops, English or language-neutral first. */
    override fun moreArtwork(candidate: MediaCandidate, http: MediaHttp): List<ArtworkCandidate> {
        if (candidate.ref.provider != ID) return emptyList()
        val type = candidate.ref.entityType.takeIf { it == "movie" || it == "tv" } ?: return emptyList()
        val id = candidate.ref.externalId.takeIf { it.matches(MEDIA_ID) } ?: return emptyList()
        val key = credential()?.trim()?.takeIf { isPlausibleCredential(it) } ?: return emptyList()
        val api = Api(key, http)
        fun list(json: Json, field: String, role: ArtworkRole, size: String, max: Int, season: Int? = null) = (json[field] as? Json.Arr)?.items.orEmpty()
            .sortedByDescending { it["vote_average"]?.double ?: 0.0 }.asSequence().mapNotNull { i ->
                val path = i["file_path"]?.string?.let(::imagePath) ?: return@mapNotNull null
                runCatching { ArtworkCandidate(ID, "https://image.tmdb.org/t/p/$size$path", role, i["width"]?.int?.takeIf { it > 0 },
                    i["height"]?.int?.takeIf { it > 0 }, i["iso_639_1"]?.string?.takeIf { it.matches(LANGUAGE) }, season, gallery = true) }.getOrNull()
            }.take(max).toList()
        // A season's own posters come first for a season or episode match; they never serve another season.
        val season = candidate.season?.takeIf { type == "tv" && it in 0..999 }
        val seasonPosters = season?.let { s -> api.get("tv/$id/season/$s/images?include_image_language=en,null")
            ?.let { list(it, "posters", ArtworkRole.POSTER, "w500", 8, s) } }.orEmpty()
        val json = api.get("$type/$id/images?include_image_language=en,null") ?: return seasonPosters
        return (seasonPosters + list(json, "posters", ArtworkRole.POSTER, "w500", 10) + list(json, "backdrops", ArtworkRole.BANNER, "w780", 8))
            .distinctBy { it.url }
    }

    private inner class Api(private val key: String, private val http: MediaHttp) {
        // A v4 read-access token is a JWT and goes in the header; a v3 key is a query parameter.
        private val bearer = key.startsWith("eyJ")
        private val headers = if (bearer) mapOf("Authorization" to "Bearer $key") else emptyMap()
        private val encodedKey = if (bearer) null else ProviderHttp.enc(key)

        fun get(path: String): Json? = ProviderHttp.readJson(http, info, url(path), headers)

        fun search(path: String, decode: (Json) -> MediaProviderOutcome): MediaProviderOutcome =
            ProviderHttp.searchJson(http, info, url(path), headers, decode = decode)

        private fun url(path: String): String {
            val base = "https://api.themoviedb.org/3/$path"
            val key = encodedKey ?: return base
            val separator = if ('?' in path) '&' else '?'
            return "$base${separator}api_key=$key"
        }
    }

    /** IMDb/TheTVDB ids TMDB states for this record let the same work relate across providers. */
    private fun withXrefs(c: MediaCandidate, imdb: String?, tvdb: Long?): MediaCandidate {
        val add = listOfNotNull(
            imdb?.takeIf { it.matches(Regex("tt\\d{5,10}")) }?.let { MediaMetadataCacheKey("imdb", "title", it) },
            tvdb?.takeIf { it > 0 }?.let { MediaMetadataCacheKey("thetvdb", "series", it.toString()) })
        return if (add.isEmpty()) c else c.copy(crossReferences = (c.crossReferences + add).distinct())
    }

    private fun withCredits(c: MediaCandidate, cast: List<MediaCreatorRef>, crew: List<MediaCreatorRef>) =
        if (cast.isEmpty() && crew.isEmpty()) c else c.copy(creatorRefs = (c.creatorRefs + crew + cast).distinctBy { it.id })

    private fun cast(json: Json) = json["cast"]?.array.orEmpty().sortedBy { it["order"]?.long ?: Long.MAX_VALUE }.take(6)
        .mapNotNull { c -> c["id"]?.long?.let { MediaCreatorRef.of("tmdb:cast:$it", c["name"]?.string) } }.distinctBy { it.id }

    private fun crew(json: Json): List<MediaCreatorRef> {
        val writers = linkedMapOf<Long, MediaCreatorRef>()
        val directors = linkedMapOf<Long, MediaCreatorRef>()
        val composers = linkedMapOf<Long, MediaCreatorRef>()
        for (row in json["crew"]?.array.orEmpty()) {
            if (writers.size == 4 && directors.size == 3 && composers.size == 3) break
            val id = row["id"]?.long ?: continue
            val job = row["job"]?.string
            val name = row["name"]?.string
            if (writers.size < 4 && id !in writers && (row["department"]?.string == "Writing" || job in WRITING_JOBS))
                MediaCreatorRef.of("tmdb:writer:$id", name)?.let { writers[id] = it }
            if (directors.size < 3 && id > 0 && id !in directors && job == "Director")
                MediaCreatorRef.of("tmdb:director:$id", name)?.let { directors[id] = it }
            // Music supervision, orchestration, sound editing and cast are not score credits.
            if (composers.size < 3 && id > 0 && id !in composers && job == "Original Music Composer")
                MediaCreatorRef.of("tmdb:composer:$id", name)?.let { composers[id] = it }
        }
        return buildList {
            addAll(writers.values)
            addAll(directors.values)
            addAll(composers.values)
        }
    }

    private fun episode(c: MediaCandidate, json: Json?, season: Int, episode: Int): MediaCandidate {
        val name = json?.get("name")?.string?.takeIf { it.isNotBlank() } ?: return c
        val still = json["still_path"]?.string?.let(::imagePath)?.let { ArtworkCandidate(ID, "https://image.tmdb.org/t/p/w780$it", ArtworkRole.BANNER) }
        return c.copy(kind = MediaKind.TV_EPISODE, season = json["season_number"]?.int ?: season,
            episode = json["episode_number"]?.int ?: episode, episodeTitle = name,
            overview = ProviderHttp.plain(json["overview"]?.string)?.takeIf { it.isNotBlank() } ?: c.overview,
            creatorRefs = (crew(json) + c.creatorRefs).distinctBy { it.id },
            artwork = c.artwork.filter { it.role != ArtworkRole.BANNER } + listOfNotNull(still) +
                c.artwork.filter { it.role == ArtworkRole.BANNER })
    }

    private fun season(c: MediaCandidate, json: Json?, season: Int): MediaCandidate {
        if (json?.get("season_number")?.int != season) return c
        // Season-specific art is preferred only once that exact season is established.
        val poster = json["poster_path"]?.string?.let(::imagePath)
            ?.let { ArtworkCandidate(ID, "https://image.tmdb.org/t/p/w500$it", ArtworkRole.POSTER, season = season) }
        return c.copy(kind = MediaKind.TV_SEASON, season = season, artwork = listOfNotNull(poster) + c.artwork)
    }

    private fun imagePath(p: String): String? = p.takeIf {
        // TMDB image IDs may contain URL-safe '-'/'_'. Keep a single bounded
        // root filename: never accept traversal, query strings or external URLs.
        it.matches(IMAGE_PATH)
    }

    companion object {
        const val ID = "tmdb"
        private val IMAGE_PATH = Regex("/[A-Za-z0-9_-]{1,120}\\.(?:jpg|png)")
        private val LANGUAGE = Regex("[a-z]{2}")
        private val MEDIA_ID = Regex("\\d{1,12}")
        private val WRITING_JOBS by localized { setOf("Screenplay", "Writer", "Story", "Novel", "Author", "Characters") }
        fun isPlausibleCredential(s: String): Boolean {
            val t = s.trim()
            return t.matches(Regex("[0-9a-f]{32}")) || t.matches(Regex("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"))
        }
    }
}
