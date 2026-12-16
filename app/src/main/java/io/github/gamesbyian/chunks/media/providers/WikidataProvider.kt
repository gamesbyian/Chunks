package io.github.gamesbyian.chunks.media.providers

import io.github.gamesbyian.chunks.media.Json
import io.github.gamesbyian.chunks.media.MediaAttribution
import io.github.gamesbyian.chunks.media.MediaCandidate
import io.github.gamesbyian.chunks.media.MediaHttp
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.media.MediaLookupQuery
import io.github.gamesbyian.chunks.media.MediaMetadataProvider
import io.github.gamesbyian.chunks.media.MediaProviderInfo
import io.github.gamesbyian.chunks.media.MediaProviderOutcome
import io.github.gamesbyian.chunks.media.ProviderHttp
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey

/**
 * Keyless film, TV, video game and comic/manga identity from Wikidata (`wbsearchentities`, CC0
 * data). Metadata only: Wikidata images are rarely posters or covers, so artwork is left to other
 * providers. Kind, year and creator come from the standardized English description ("1995 film
 * by Michael Mann", "2004 video game developed by Valve", "Japanese manga series by Eiichiro Oda");
 * the earliest kind noun decides, so "film based on Marvel Comics" stays a film. Entries that are
 * not a single work of that kind (franchises, game series, characters, studios, artists...) are
 * ignored. Wikimedia: identified clients ~200 req/min, ≤3 concurrent; we pace 1 s and honour Retry-After.
 */
class WikidataProvider : MediaMetadataProvider {
    override val info = MediaProviderInfo(
        id = ID, displayName = "Wikidata",
        kinds = setOf(MediaKind.MOVIE, MediaKind.TV_SERIES, MediaKind.TV_SEASON, MediaKind.TV_EPISODE,
            MediaKind.GAME, MediaKind.COMIC, MediaKind.MAGAZINE, MediaKind.SOFTWARE),
        license = "CC0", attribution = "Film, TV, game, comic, magazine and software identity from Wikidata (CC0)",
        termsUrl = "https://www.mediawiki.org/wiki/Wikimedia_APIs/Rate_limits", minIntervalMs = 1_000,
        apiHosts = setOf("www.wikidata.org"), artworkHosts = emptySet(), providesArtwork = false)

    override fun search(query: MediaLookupQuery, http: MediaHttp): MediaProviderOutcome {
        val (json, failure) = ProviderHttp.fetchJson(http, info,
            "https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&language=en&uselang=en&type=item&limit=12&search=" +
                ProviderHttp.enc(query.title))
        if (failure != null) return failure
        val items = json?.get("search") as? Json.Arr ?: return MediaProviderOutcome.BadSchema("Missing search")
        val candidates = items.items.mapNotNull { item ->
            val id = item["id"]?.string?.takeIf { it.matches(Regex("Q\\d{1,12}")) } ?: return@mapNotNull null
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
        return if (candidates.isEmpty()) MediaProviderOutcome.NotFound else MediaProviderOutcome.Found(candidates)
    }

    /** [kind] is MOVIE, TV_SERIES, GAME, COMIC, MAGAZINE or SOFTWARE. */
    internal data class Description(val kind: MediaKind, val year: Int?, val creator: String?) {
        val tv: Boolean get() = kind.isTv
    }

    companion object {
        const val ID = "wikidata"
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
            MediaKind.MAGAZINE to Regex("(?i)\\b(?:magazine|periodical)s?$|\\b(?:magazine|periodical)\\b(?= (?:published|founded|by|from|in|based)\\b)"),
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
