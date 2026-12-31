package io.github.gamesbyian.chunks.media.providers

import io.github.gamesbyian.chunks.media.Json
import io.github.gamesbyian.chunks.media.ArtworkCandidate
import io.github.gamesbyian.chunks.media.MediaAttribution
import io.github.gamesbyian.chunks.media.preferredArtworkRole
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
 * Keyless film, TV, video game and comic/manga identity from Wikidata (`wbsearchentities`, CC0
 * data). Wikidata images are rarely film posters, so only a software logo or a magazine, comic or game
 * cover/logo the item states (P154/P18) is fetched, as a Wikimedia Commons thumbnail credited to its
 * author and licence; everything else is left to other providers. Kind, year and creator come from the standardized English description ("1995 film
 * by Michael Mann", "2004 video game developed by Valve", "Japanese manga series by Eiichiro Oda");
 * the earliest kind noun decides, so "film based on Marvel Comics" stays a film. Entries that are
 * not a single work of that kind (franchises, game series, characters, studios, artists...) are
 * ignored. Wikimedia: identified clients ~200 req/min, ≤3 concurrent; we pace 1 s and honour Retry-After.
 */
class WikidataProvider(private val clock: () -> Long = System::currentTimeMillis) : MediaMetadataProvider {
    /** The query service is throttled separately and more strictly: no request to it before this time. */
    @Volatile private var queryServiceUntil = 0L

    override val info = MediaProviderInfo(
        id = ID, displayName = "Wikidata",
        kinds = setOf(MediaKind.MOVIE, MediaKind.TV_SERIES, MediaKind.TV_SEASON, MediaKind.TV_EPISODE,
            MediaKind.GAME, MediaKind.COMIC, MediaKind.MAGAZINE, MediaKind.SOFTWARE),
        license = "CC0", attribution = tr("providers.wikidata_provider.film_tv_game_comic_magazine_and_software",
            "Film, TV, game, comic, magazine and software identity from Wikidata (CC0); logos and covers from Wikimedia Commons under " +
            "each image's own licence, credited in Details"),
        termsUrl = "https://www.mediawiki.org/wiki/Wikimedia_APIs/Rate_limits", minIntervalMs = 1_000,
        apiHosts = setOf("www.wikidata.org", "query.wikidata.org", "commons.wikimedia.org"), artworkHosts = setOf("upload.wikimedia.org"),
        // Commons images come only with a Wikidata match's own refine: never a reason to retry for art.
        artworkKinds = emptySet())

    override fun search(query: MediaLookupQuery, http: MediaHttp): MediaProviderOutcome {
        return ProviderHttp.searchJson(http, info,
            "https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&language=en&uselang=en&type=item&limit=12&search=" +
                ProviderHttp.enc(query.title)) { json ->
            val items = json.get("search") as? Json.Arr ?: return@searchJson MediaProviderOutcome.BadSchema(tr("providers.wikidata_provider.missing_search",
                "Missing search"))
            val candidates = items.items.mapNotNull { item ->
                val id = item["id"]?.string?.takeIf { it.matches(QID) } ?: return@mapNotNull null
                val label = item["label"]?.string?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val desc = item["description"]?.string ?: return@mapNotNull null
                val parsed = describe(desc) ?: return@mapNotNull null
                if (!parsed.kind.compatibleWith(query.kind)) return@mapNotNull null
                MediaCandidate(
                    ref = MediaMetadataCacheKey(ID, "item", id), kind = parsed.kind,
                    title = label, year = parsed.year, creators = listOfNotNull(parsed.creator), overview = desc,
                    attribution = MediaAttribution("Wikidata", "CC0", "https://www.wikidata.org/wiki/$id"),
                    aliases = item["aliases"]?.array?.mapNotNull { it.string }?.take(8) ?: emptyList())
            }
            if (candidates.isEmpty()) MediaProviderOutcome.NotFound else MediaProviderOutcome.Found(candidates)
        }
    }

    override val refinesWithoutSeason: Boolean get() = true

    /**
     * A matched item gains what its own statements say: IMDb (P345) and TMDB (P4947 film, P4983
     * TV) ids, so the same work relates across providers; its series (P179) for films and games; the works it
     * follows, is followed by (P155/P156, on the item or on its series statement) or is based on (P144); its
     * fictional universe (P1434) and characters (P674);
     * and cast (P161), screenwriters (P58) or authors (P50) as `wikidata:writer:`/`wikidata:cast:` credits, named
     * from one bounded labels request. Deprecated statements are ignored; any failure keeps [candidate].
     */
    override fun refine(candidate: MediaCandidate, query: MediaLookupQuery, http: MediaHttp): MediaCandidate {
        if (candidate.ref.provider != ID) return candidate
        val qid = candidate.ref.externalId.takeIf { it.matches(QID) } ?: return candidate
        val json = ProviderHttp.readJson(http, info,
            "https://www.wikidata.org/w/api.php?action=wbgetentities&format=json&props=claims&ids=$qid") ?: return candidate
        val claims = json["entities"]?.get(qid)?.get("claims") ?: return candidate
        fun strings(property: String) = claimValues(claims, property).mapNotNull { it.string }
        fun items(property: String) = claimValues(claims, property)
            .mapNotNull { it["id"]?.string?.takeIf { id -> id.matches(QID) } }.distinct()

        val film = candidate.kind == MediaKind.MOVIE
        val story = film || candidate.kind.isTv || candidate.kind == MediaKind.GAME || candidate.kind == MediaKind.COMIC
        val adaptations = if (story) items("P144").toList() else emptyList()
        val xrefs = buildList {
            strings("P345").firstOrNull { it.matches(Regex("tt\\d{5,10}")) }?.let { add(MediaMetadataCacheKey("imdb", "title", it)) }
            if (film) strings("P4947").firstOrNull { it.matches(DIGITS) }?.let { add(MediaMetadataCacheKey("tmdb", "movie", it)) }
            if (candidate.kind.isTv) strings("P4983").firstOrNull { it.matches(DIGITS) }?.let { add(MediaMetadataCacheKey("tmdb", "tv", it)) }
            // AniList's ids for the same anime (P8729) or manga (P8731), so it joins AniList's record and adaptations.
            if (candidate.kind.isTv) strings("P8729").singleOrNull { it.matches(DIGITS) }?.let { add(MediaMetadataCacheKey("anilist", "anime", it)) }
            if (candidate.kind == MediaKind.COMIC) strings("P8731").singleOrNull { it.matches(DIGITS) }?.let { add(MediaMetadataCacheKey("anilist", "manga", it)) }
            // The work a film or show is based on (P144), when Wikidata states its Open Library work ID (P648).
            if (film || candidate.kind.isTv) adaptations.firstOrNull()?.let { basis -> singleClaim(basis, "P648", OL_WORK, http) }
                ?.let { add(MediaMetadataCacheKey("openlibrary", "based-on", it)) }
            if (story) {
                fun order(property: String) = (items(property) + claims["P179"]?.array.orEmpty()
                    .filter { it["rank"]?.string != "deprecated" }.flatMap { it["qualifiers"]?.get(property)?.array.orEmpty() }
                    .mapNotNull { it["datavalue"]?.get("value")?.get("id")?.string?.takeIf { id -> id.matches(QID) } }).toSet() - qid
                val before = order("P155"); val after = order("P156")
                // The same work stated on both sides has no usable order.
                (before - after).take(2).forEach { add(MediaMetadataCacheKey(ID, "follows", it)) }
                (after - before).take(2).forEach { add(MediaMetadataCacheKey(ID, "followed-by", it)) }
                adaptations.asSequence().filterNot { it == qid }.take(2).forEach { add(MediaMetadataCacheKey(ID, "based-on-item", it)) }
            }
        }
        val cast = if (film || candidate.kind.isTv) items("P161").take(6).toList() else emptyList()
        val writers = when {
            film -> items("P58")
            candidate.kind == MediaKind.COMIC || candidate.kind == MediaKind.GAME -> items("P50")
            else -> emptySequence()
        }.take(4).toList()
        val series = if (film || candidate.kind == MediaKind.GAME) items("P179").singleOrNull() else null
        // Main subjects (P921): shared themes ("artificial intelligence") relate works; one that is a
        // MusicBrainz artist (P434) makes a film a biopic "about" that performer.
        val subjects = if (film || candidate.kind.isTv || candidate.kind == MediaKind.GAME || candidate.kind == MediaKind.COMIC)
            items("P921").take(2).toList() else emptyList()
        val universes = if (story) items("P1434").take(2).toList() else emptyList()
        val characters = if (story) items("P674").take(4).toList() else emptyList()
        // P175 explicitly credits a performer. Cast membership alone implies no music credit.
        val directors = if (film) items("P57").take(3).toList() else emptyList()
        val performers = if (film || candidate.kind.isTv) items("P175").take(4).toList() else emptyList()
        val composers = if (film || candidate.kind.isTv || candidate.kind == MediaKind.GAME)
            items("P86").take(3).toList() else emptyList()
        // Subjects first: the labels request (24 ids) and the stored credits are both bounded; cast comes last.
        val ids = (subjects + universes + characters + writers + listOfNotNull(series) + directors + performers + composers + cast).distinct()
        val names = if (ids.isEmpty()) emptyMap() else labels(ids, http)
        val aboutArtists = if (film) subjects.mapNotNull { q ->
            val name = names[q] ?: return@mapNotNull null
            singleClaim(q, "P434", MB_ID, http)?.let { MediaCreatorRef.of("wikidata:about-artist:$it", name) }
        } else emptyList()
        fun ref(prefix: String, q: String) = names[q]?.let { MediaCreatorRef.of("wikidata:$prefix:$q", it) }
        // Role-qualified like TMDB's refs, so a writer and an actor credit stay distinct.
        // The same people in other sources: Wikidata's TMDB person (P4985), Open Library author (P648) and
        // TVmaze person (P11449) IDs, so a work relates to TMDB, TVmaze or Open Library credits of that person.
        val bridgedWriters = writers.take(2).filter { it in names }
        val bridgedCast = cast.take(4).filter { it in names }
        val namedPerformers = performers.filter { it in names }
        val namedComposers = composers.filter { it in names }
        val namedDirectors = directors.filter { it in names }
        val people = peopleIds(bridgedWriters + namedDirectors + bridgedCast + namedPerformers + namedComposers, http)
        val directorBridges = namedDirectors.flatMap { q ->
            val ids = people?.get(q) ?: PersonIds()
            listOfNotNull(ids.tmdb?.let { MediaCreatorRef.of("wikidata:tmdb-director:$it", names[q]) },
                ids.tvmaze?.let { MediaCreatorRef.of("wikidata:tvmaze-director:$it", names[q]) })
        }
        val composerRefs = namedComposers.flatMap { q ->
            val ids = people?.get(q)
            listOfNotNull(ids?.artist?.let { MediaCreatorRef.of("wikidata:composer:$it", names[q]) },
                ids?.tmdb?.let { MediaCreatorRef.of("wikidata:tmdb-composer:$it", names[q]) })
        }
        val performerRefs = namedPerformers.mapNotNull { q ->
            people?.get(q)?.artist?.let { MediaCreatorRef.of("wikidata:performer:$it", names[q]) }
        }
        val writerBridges = bridgedWriters.flatMap { q ->
            val ids = people?.get(q) ?: if (people != null) PersonIds() else
                // The query service did not answer: the first two writers' TMDB/Open Library IDs, one small request each.
                PersonIds(singleClaim(q, "P4985", DIGITS, http), singleClaim(q, "P648", OL_AUTHOR, http))
            listOfNotNull(ids.tmdb?.let { MediaCreatorRef.of("wikidata:tmdb-writer:$it", names[q]) },
                ids.openLibrary?.let { MediaCreatorRef.of("wikidata:ol-author:$it", names[q]) },
                ids.tvmaze?.let { MediaCreatorRef.of("wikidata:tvmaze-writer:$it", names[q]) })
        }
        val castBridges = bridgedCast.flatMap { q ->
            val ids = people?.get(q) ?: PersonIds()
            listOfNotNull(ids.tmdb?.let { MediaCreatorRef.of("wikidata:tmdb-cast:$it", names[q]) },
                ids.tvmaze?.let { MediaCreatorRef.of("wikidata:tvmaze-cast:$it", names[q]) })
        }
        val credited = aboutArtists +
            writers.mapNotNull { ref("writer", it) } + writerBridges + subjects.mapNotNull { ref("topic", it) } +
            universes.mapNotNull { ref("universe", it) } + characters.mapNotNull { ref("character", it) } +
            directors.mapNotNull { ref("director", it) } + directorBridges + performerRefs + composerRefs + cast.mapNotNull { ref("cast", it) } + castBridges +
            // An ambiguous or absent cross-provider identifier does not erase the actual P86/P175 credit.
            namedComposers.mapNotNull { ref("score-credit", it) } +
            namedPerformers.mapNotNull { ref("performance-credit", it) }
        val image = if (candidate.artwork.isEmpty()) firstImageFile(candidate.kind, ::strings)
            ?.let { commonsImage(it, candidate.kind, http) } else null
        if (xrefs.isEmpty() && credited.isEmpty() && series == null && image == null) return candidate
        return candidate.copy(
            artwork = listOfNotNull(image).ifEmpty { candidate.artwork },
            crossReferences = (candidate.crossReferences + xrefs).distinct(),
            creatorRefs = (candidate.creatorRefs + credited).distinctBy { it.id },
            franchise = series?.let { ref("collection", it) } ?: candidate.franchise)
    }

    /** Use a logo (P154) for software and games and prefer a cover (P18) for print. */
    private fun firstImageFile(kind: MediaKind, strings: (String) -> Sequence<String>): String? {
        fun image(property: String): String? = strings(property).firstOrNull {
            it.length <= 240 && it.none(Char::isISOControl) && COMMONS_FILE.matches(it)
        }
        return when (kind) {
            MediaKind.SOFTWARE, MediaKind.GAME -> image("P154")
            MediaKind.MAGAZINE -> image("P18") ?: image("P154")
            MediaKind.COMIC -> image("P18")
            else -> null
        }
    }

    /**
     * A 500 px Commons thumbnail of [file], with its author and licence (one small imageinfo
     * request). Without a stated licence, or off the upload host, there is no image.
     */
    private fun commonsImage(file: String, kind: MediaKind, http: MediaHttp): ArtworkCandidate? {
        val json = ProviderHttp.readJson(http, info,
            "https://commons.wikimedia.org/w/api.php?action=query&format=json&prop=imageinfo&iiprop=url%7Cextmetadata" +
                "&iiextmetadatafilter=LicenseShortName%7CArtist&iiurlwidth=500&titles=" + ProviderHttp.enc("File:$file")) ?: return null
        val info = (json["query"]?.get("pages") as? Json.Obj)?.members?.values?.firstOrNull()?.get("imageinfo")?.array?.firstOrNull() ?: return null
        val url = info["thumburl"]?.string?.takeIf { it.startsWith("https://upload.wikimedia.org/") } ?: return null
        val meta = info["extmetadata"]
        val license = ProviderHttp.plain(meta?.get("LicenseShortName")?.get("value")?.string)?.trim()?.take(60)?.takeIf { it.isNotEmpty() } ?: return null
        val artist = ProviderHttp.plain(meta?.get("Artist")?.get("value")?.string)?.replace(Regex("\\s+"), " ")?.trim()?.take(80)?.takeIf { it.isNotEmpty() }
        return runCatching {
            ArtworkCandidate(ID, url, kind.preferredArtworkRole, info["thumbwidth"]?.int?.takeIf { it > 0 }, info["thumbheight"]?.int?.takeIf { it > 0 },
                credit = tr("providers.wikidata_provider.wikimedia_commons",
                    "{listOfNotNull} · Wikimedia Commons",
                    listOfNotNull(artist, license).joinToString(", ")))
        }.getOrNull()
    }

    private data class PersonIds(val tmdb: String? = null, val openLibrary: String? = null, val tvmaze: String? = null, val artist: String? = null)

    /**
     * TMDB person, Open Library author TVmaze person and MusicBrainz artist IDs for up to 10 people in one Wikidata Query Service
     * request (best-rank statements only; a person with two values for one ID has none). Null when the
     * service did not answer, so the caller can fall back; empty when nobody has any.
     */
    private fun peopleIds(qids: List<String>, http: MediaHttp): Map<String, PersonIds>? {
        val wanted = qids.filter { it.matches(QID) }.distinct().take(10)
        if (wanted.isEmpty()) return emptyMap()
        val now = clock()
        if (now < queryServiceUntil) return null
        val sparql = "SELECT ?p ?tmdb ?ol ?tvm ?mb WHERE { VALUES ?p { ${wanted.joinToString(" ") { "wd:$it" }} } " +
            "OPTIONAL { ?p wdt:P4985 ?tmdb } OPTIONAL { ?p wdt:P648 ?ol } OPTIONAL { ?p wdt:P11449 ?tvm } OPTIONAL { ?p wdt:P434 ?mb } }"
        val json = ProviderHttp.readJson(http, info,
            "https://query.wikidata.org/sparql?format=json&query=" + ProviderHttp.enc(sparql), now = clock,
            onFailure = { failure ->
                // Retry-After sets at least a minute. Other failures rest the service for ten minutes.
                val delay = (failure as? MediaProviderOutcome.RateLimited)?.retryAfterMs
                queryServiceUntil = now + (delay?.coerceAtLeast(60_000L) ?: 600_000L)
            }) ?: return null
        val rows = json["results"]?.get("bindings")?.array ?: return null
        class Values {
            val tmdb = mutableSetOf<String>()
            val ol = mutableSetOf<String>()
            val tvm = mutableSetOf<String>()
            val mb = mutableSetOf<String>()
        }
        val found = HashMap<String, Values>()
        rows.forEach { row ->
            val q = row["p"]?.get("value")?.string?.substringAfterLast('/')?.takeIf { it in wanted } ?: return@forEach
            val sets = found.getOrPut(q) { Values() }
            row["tmdb"]?.get("value")?.string?.takeIf { it.matches(DIGITS) }?.let { sets.tmdb.add(it) }
            row["ol"]?.get("value")?.string?.takeIf { it.matches(OL_AUTHOR) }?.let { sets.ol.add(it) }
            row["tvm"]?.get("value")?.string?.takeIf { it.matches(DIGITS) }?.let { sets.tvm.add(it) }
            row["mb"]?.get("value")?.string?.let { sets.mb.add(it) }
        }
        return found.mapValues { (_, s) -> PersonIds(s.tmdb.singleOrNull(), s.ol.singleOrNull(),
            s.tvm.singleOrNull(), s.mb.singleOrNull()?.takeIf { it.matches(MB_ID) && it != MusicBrainzProvider.VARIOUS_ARTISTS }) }
    }

    private fun claimValues(claims: Json?, property: String): Sequence<Json> =
        claims?.get(property)?.array.orEmpty().asSequence()
            .filter { it["rank"]?.string != "deprecated" }
            .mapNotNull { it["mainsnak"]?.takeIf { snak -> snak["snaktype"]?.string == "value" } }
            .mapNotNull { it["datavalue"]?.get("value") }

    /** The one value of [property] on [qid] that matches [shape] (one small request); null when absent or ambiguous. */
    private fun singleClaim(qid: String, property: String, shape: Regex, http: MediaHttp): String? {
        val json = ProviderHttp.readJson(http, info,
            "https://www.wikidata.org/w/api.php?action=wbgetclaims&format=json&entity=$qid&property=$property") ?: return null
        return claimValues(json["claims"], property)
            .mapNotNull { it.string?.takeIf(shape::matches) }.distinct().singleOrNull()
    }

    /** English labels for at most 24 items in one request; missing labels are simply absent. */
    private fun labels(ids: List<String>, http: MediaHttp): Map<String, String> {
        val json = ProviderHttp.readJson(http, info,
            "https://www.wikidata.org/w/api.php?action=wbgetentities&format=json&props=labels&languages=en&ids=" +
                ids.take(24).joinToString("%7C")) ?: return emptyMap()
        return json["entities"]?.obj.orEmpty().mapNotNull { (q, e) ->
            e["labels"]?.get("en")?.get("value")?.string?.trim()?.takeIf { it.isNotEmpty() && q.matches(QID) }?.let { q to it.take(200) }
        }.toMap()
    }

    /** [kind] is MOVIE, TV_SERIES, GAME, COMIC, MAGAZINE or SOFTWARE. */
    internal data class Description(val kind: MediaKind, val year: Int?, val creator: String?) {
        val tv: Boolean get() = kind.isTv
    }

    companion object {
        const val ID = "wikidata"
        private val QID = Regex("Q\\d{1,12}")
        private val DIGITS = Regex("\\d{1,12}")
        private val OL_WORK = Regex("OL\\d{1,12}W")
        private val OL_AUTHOR = Regex("OL\\d{1,12}A")
        private val COMMONS_FILE = Regex("(?i)[^#<>\\[\\]|{}/]+\\.(?:png|jpe?g|svg|gif|webp)")
        private val MB_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private const val KIND_NOUN = "(?:film|television|tv|video ?game|computer game|game|comic(?: book)?|manga|manhwa|manhua|anime)"
        private val notAWork = Regex("(?i)\\b$KIND_NOUN\\s+(?:series of films|franchise|festival|character|award|studio|company|" +
            "director|actor|actress|producer|soundtrack|score|genre|episode list|developer|publisher|engine|console|artist|writer|" +
            "imprint|label)\\b|\\b(?:film|video ?game|game|media) series\\b|\\bseries of (?:films|video games|games)\\b|" +
            "\\bcharacter\\b|\\bwikimedia\\b|(?<!graphic )\\bnovel\\b|\\bsong\\b|\\balbum\\b|\\bcartoonist\\b|\\bmangaka\\b|" +
            "\\bmagazine (?:editor|publisher|founder|writer|article|cover|issue)\\b|\\bsoftware (?:company|developer|engineer|" +
            "publisher|license|licence|house|architect|framework|library|bug|vulnerability)\\b|\\bprogrammer\\b")
        /** Non-work head nouns, checked before any "developed by …" clause (which may name a company). */
        private val notAWorkHead = Regex("(?i)\\b(?:company|corporation|organi[sz]ation|foundation|conglomerate|file format|" +
            "programming language|protocol)s?$")
        private val byClause = Regex("(?i)\\s+(?:(?:developed|created|published|written|directed|produced|founded|edited) )?by\\s+.*$")
        private val kinds = listOf(
            // A periodical names itself as the head noun ("Japanese manga anthology magazine").
            // Newspapers and journals are periodicals too ("British weekly newspaper": The Economist).
            // Not a work's subject or source: "film about a newspaper", "series based on the magazine".
            MediaKind.MAGAZINE to Regex("(?i)(?<!about )(?<!about a )(?<!about the )(?<!based on )(?<!based on a )(?<!based on the )" +
                "\\b(?:magazine|periodical|newspaper|journal|newsletter)s?$|" +
                "\\b(?:magazine|periodical|newspaper|journal|newsletter)\\b(?= (?:published|founded|by|from|in|based)\\b)"),
            MediaKind.GAME to Regex("(?i)\\b(?:video ?game|computer game)\\b"),
            MediaKind.COMIC to Regex("(?i)\\b(?:comic(?: book)?s?|manga|manhwa|manhua|graphic novel|webcomic)\\b"),
            MediaKind.TV_SERIES to Regex("(?i)\\b(?:television|tv) (?:series|show|programme|program|miniseries|sitcom|drama)\\b"),
            MediaKind.MOVIE to Regex("(?i)\\b(?:film|movie|motion picture)\\b"),
            MediaKind.SOFTWARE to Regex("(?i)\\b(?:software|operating system|web browser|linux distribution|office suite|" +
                "media player|text editor|source-code editor|image editor|video editor|file manager|e-?mail client|bittorrent client)\\b"))
        private val year = Regex("\\b(1[89]\\d{2}|20\\d{2})\\b")
        private val by = Regex("(?i)\\b(?:directed by|developed by|created by|written by|by)\\s+([^,;()]{3,60})$")

        internal fun describe(desc: String): Description? {
            if (notAWork.containsMatchIn(desc) || notAWorkHead.containsMatchIn(desc.trim().replace(byClause, ""))) return null
            // The work's own kind is named first; later nouns describe its source ("based on the comic").
            val kind = kinds.first().takeIf { it.second.containsMatchIn(desc.trim()) }?.first
                ?: kinds.drop(1).mapNotNull { (k, rx) -> rx.find(desc)?.let { k to it.range.first } }.minByOrNull { it.second }?.first
                ?: return null
            return Description(kind, year.find(desc)?.value?.toIntOrNull(),
                if (kind.isTv || kind == MediaKind.MAGAZINE) null else by.find(desc.trim())?.groupValues?.get(1)?.trim())
        }
    }
}
