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
 * Open Library search (work level) + Covers API. No key; low-volume human-initiated lookups only:
 * 1 req/s unidentified, identified User-Agent recommended. Not to be used as bulk backend.
 * We request only a few small fields and `?default=false` so missing covers 404 cleanly.
 */
class OpenLibraryProvider : MediaMetadataProvider {
    override val info = MediaProviderInfo(
        id = ID, displayName = tr("providers.open_library_provider.open_library", "Open Library"),
        kinds = setOf(MediaKind.BOOK, MediaKind.AUDIOBOOK),
        license = tr("providers.open_library_provider.open_library_data_covers_their_owners", "Open Library data; covers © their owners"),
        attribution = tr("providers.open_library_provider.book_data_and_covers_from_open_library",
            "Book data and covers from Open Library (Internet Archive)"),
        termsUrl = "https://openlibrary.org/developers/api", minIntervalMs = 1_100,
        apiHosts = setOf("openlibrary.org"),
        artworkHosts = setOf("covers.openlibrary.org", ".archive.org"))

    override fun search(query: MediaLookupQuery, http: MediaHttp): MediaProviderOutcome {
        // An exact edition identifier first; the title search remains the fallback.
        query.isbn?.let { isbn ->
            when (val exact = searchUrl(http, "q=isbn:$isbn&limit=3")) {
                is MediaProviderOutcome.Found, is MediaProviderOutcome.RateLimited, MediaProviderOutcome.Unauthorized -> return exact
                else -> Unit
            }
        }
        val author = query.creator?.let { "&author=${ProviderHttp.enc(it)}" } ?: ""
        return searchUrl(http, "title=${ProviderHttp.enc(query.title)}$author&limit=6")
    }

    private fun searchUrl(http: MediaHttp, params: String): MediaProviderOutcome {
        return ProviderHttp.searchJson(http, info,
            "https://openlibrary.org/search.json?$params&fields=key,title,author_name,author_key,first_publish_year,cover_i,edition_count") { json ->
            val docs = json.get("docs") as? Json.Arr ?: return@searchJson MediaProviderOutcome.BadSchema(tr("providers.open_library_provider.missing_docs",
                "Missing docs"))
            val candidates = docs.items.mapNotNull { d ->
                val key = d["key"]?.string?.takeIf { it.matches(Regex("/works/OL\\d+W")) } ?: return@mapNotNull null
                val title = d["title"]?.string?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val cover = d["cover_i"]?.long?.takeIf { it > 0 }
                val olid = key.removePrefix("/works/")
                MediaCandidate(
                    ref = MediaMetadataCacheKey(ID, "work", olid), kind = MediaKind.BOOK, title = title,
                    year = d["first_publish_year"]?.int?.takeIf { it in 1000..2100 }?.takeIf { it >= 1870 },
                    creators = d["author_name"]?.array?.mapNotNull { it.string }?.take(4) ?: emptyList(),
                    creatorRefs = authorRefs(d),
                    artwork = listOfNotNull(cover?.let { ArtworkCandidate(ID, "https://covers.openlibrary.org/b/id/$it-L.jpg?default=false", ArtworkRole.POSTER) }),
                    attribution = MediaAttribution(tr("providers.open_library_provider.open_library", "Open Library"), info.license, "https://openlibrary.org$key"),
                    // Edition count is only a tiebreaker between equally matching works.
                    providerScore = d["edition_count"]?.long?.let { minOf(1.0, it / 200.0) })
            }
            if (candidates.isEmpty()) MediaProviderOutcome.NotFound else MediaProviderOutcome.Found(candidates)
        }
    }

    override val refinesWithoutSeason: Boolean get() = true

    /**
     * The work record (`/works/:olid.json`): its description as the summary and up to three plain subjects
     * as genres. Catalogue housekeeping subjects (formats, accessibility, lists) are skipped; failures add nothing.
     */
    override fun refine(candidate: MediaCandidate, query: MediaLookupQuery, http: MediaHttp): MediaCandidate {
        if (candidate.ref.provider != ID || candidate.ref.entityType != "work") return candidate
        val olid = candidate.ref.externalId.takeIf { it.matches(Regex("OL\\d{1,12}W")) } ?: return candidate
        val json = ProviderHttp.readJson(http, info, "https://openlibrary.org/works/$olid.json") ?: return candidate
        val description = (json["description"]?.string ?: json["description"]?.get("value")?.string)
            // Open Library descriptions often end with a source note or link list after a rule.
            ?.substringBefore("\n----")?.replace(Regex("\\[([^\\]]{1,200})]\\([^)]{0,500}\\)"), "$1")
            ?.let(ProviderHttp::plain)
        val subjects = json["subjects"]?.array.orEmpty().asSequence().mapNotNull { it.string?.trim() }
            .filter { s -> s.length in 3..40 && ':' !in s && NOISE.none { s.contains(it, ignoreCase = true) } }
            .map { s -> s.replaceFirstChar { it.uppercase() } }.distinctBy { it.lowercase() }.take(3).toList()
        if (description == null && subjects.isEmpty()) return candidate
        return candidate.copy(overview = candidate.overview ?: description,
            genres = (candidate.genres + subjects).distinctBy { it.lowercase() }.take(5))
    }

    override val offersMoreArtwork get() = true

    /** Covers of this work's editions (one request), so a different edition's cover can be chosen. */
    override fun moreArtwork(candidate: MediaCandidate, http: MediaHttp): List<ArtworkCandidate> {
        if (candidate.ref.provider != ID || candidate.ref.entityType != "work") return emptyList()
        val olid = candidate.ref.externalId.takeIf { it.matches(Regex("OL\\d{1,12}W")) } ?: return emptyList()
        val json = ProviderHttp.readJson(http, info, "https://openlibrary.org/works/$olid/editions.json?limit=50") ?: return emptyList()
        return (json["entries"] as? Json.Arr)?.items.orEmpty().asSequence()
            .flatMap { it["covers"]?.array.orEmpty().asSequence() }
            .mapNotNull { it.long?.takeIf { id -> id in 1..9_999_999_999L } }
            .distinct().take(12)
            .map { ArtworkCandidate(ID, "https://covers.openlibrary.org/b/id/$it-L.jpg?default=false", ArtworkRole.POSTER, gallery = true) }
            .toList()
    }

    companion object {
        const val ID = "openlibrary"
        private val NOISE = listOf("accessible book", "protected daisy", "in library", "large type", "lending library",
            "open library", "staff picks", "reading level", "translations into", "juvenile literature", "textbooks", "fiction, general")
        private val AUTHOR_KEY = Regex("OL\\d{1,12}A")

        /** Keys and names are parallel arrays; anything misaligned contributes no identity at all. */
        internal fun authorRefs(d: Json): List<MediaCreatorRef> {
            val keys = d["author_key"]?.array ?: return emptyList()
            val names = d["author_name"]?.array ?: return emptyList()
            if (keys.size != names.size) return emptyList()
            return keys.indices.asSequence().mapNotNull { index ->
                val id = keys[index].string?.takeIf(AUTHOR_KEY::matches) ?: return@mapNotNull null
                MediaCreatorRef.of("$ID:author:$id", names[index].string)
            }.take(4).toList()
        }
    }
}
