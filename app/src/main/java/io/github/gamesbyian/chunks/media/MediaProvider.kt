package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.l10n.tr

/**
 * Per-provider capabilities and terms (MEDIA-PROVIDER-REGISTRY "Contract for provider adapters").
 * Rates are the provider's documented limits, applied per device; they are never shared or pooled.
 */
data class MediaProviderInfo(
    val id: String,
    val displayName: String,
    val kinds: Set<MediaKind>,
    val license: String,
    val attribution: String,
    val termsUrl: String,
    val minIntervalMs: Long,
    val apiHosts: Set<String>,
    val artworkHosts: Set<String>,
    val requiresUserKey: Boolean = false,
    val providesArtwork: Boolean = true,
    /**
     * Kinds a lookup can be (re)tried for missing art, when narrower than [kinds]. Empty when the provider's
     * images only ever come with its own match (asking again cannot add one); its saved images still load.
     */
    val artworkKinds: Set<MediaKind>? = null,
    /** Default-on once the user has granted online lookup consent. */
    val enabledByDefault: Boolean = true
) {
    init { require(id.matches(Regex("[a-z][a-z0-9-]*"))) }
    val apiHostPolicy: MediaHostPolicy = mediaHostPolicy(apiHosts)
    val artworkHostPolicy: MediaHostPolicy = mediaHostPolicy(artworkHosts)
}

sealed class MediaProviderOutcome {
    data class Found(val candidates: List<MediaCandidate>) : MediaProviderOutcome()
    object NotFound : MediaProviderOutcome()
    data class RateLimited(val retryAfterMs: Long) : MediaProviderOutcome()
    /** 401/403 or missing key: pause provider and ask the user to check configuration. */
    object Unauthorized : MediaProviderOutcome()
    data class Failed(val reason: String, val retryable: Boolean, val offline: Boolean = false) : MediaProviderOutcome()
    data class BadSchema(val reason: String) : MediaProviderOutcome()
}

interface MediaMetadataProvider {
    val info: MediaProviderInfo

    /** Whether this provider is configured (e.g. user key present). */
    fun isConfigured(): Boolean = true

    fun supports(query: MediaLookupQuery): Boolean = query.kind in info.kinds

    /** Search with a sanitized query. Must not throw; network errors map to [MediaProviderOutcome.Failed]. */
    fun search(query: MediaLookupQuery, http: MediaHttp): MediaProviderOutcome

    /**
     * Optional second step for a confidently matched record, e.g. episode or season details.
     * Returns the refined candidate, or the original on any failure (metadata stays independently useful).
     */
    fun refine(candidate: MediaCandidate, query: MediaLookupQuery, http: MediaHttp): MediaCandidate = candidate

    /**
     * More images of this exact record, fetched only on the user's explicit request (one request at most).
     * Returns HTTPS images from the provider's own artwork hosts, or nothing on any failure.
     */
    fun moreArtwork(candidate: MediaCandidate, http: MediaHttp): List<ArtworkCandidate> = emptyList()

    /** True when [moreArtwork] can add images for this provider. */
    val offersMoreArtwork: Boolean get() = false

    /** True when [refine] adds facts (e.g. credits) to a matched work even without a season. */
    val refinesWithoutSeason: Boolean get() = false
}

/** Shared status → outcome mapping and safe JSON fetching for adapters. */
internal object ProviderHttp {
    fun searchJson(
        http: MediaHttp, info: MediaProviderInfo, url: String, headers: Map<String, String> = emptyMap(),
        postBody: String? = null, decode: (Json) -> MediaProviderOutcome
    ): MediaProviderOutcome = exchangeJson(http, info, url, headers, postBody, System::currentTimeMillis, { it }, decode)

    /** Optional provider detail. Only callers with their own retry policy need the failure reason. */
    fun readJson(
        http: MediaHttp, info: MediaProviderInfo, url: String, headers: Map<String, String> = emptyMap(),
        now: () -> Long = System::currentTimeMillis, onFailure: ((MediaProviderOutcome) -> Unit)? = null
    ): Json? = exchangeJson(http, info, url, headers, null, now, { failure ->
        onFailure?.invoke(failure)
        null
    }, { it })

    private inline fun <T> exchangeJson(
        http: MediaHttp, info: MediaProviderInfo, url: String, headers: Map<String, String>,
        postBody: String?, now: () -> Long, failed: (MediaProviderOutcome) -> T, parsed: (Json) -> T
    ): T {
        val resp = try {
            val h = mapOf("Accept" to "application/json") + headers
            if (postBody != null) http.postJson(url, info.apiHostPolicy, postBody, h, maxBytes = 1_500_000)
            else http.get(url, info.apiHostPolicy, h, maxBytes = 1_500_000)
        } catch (e: MediaHttpException) {
            return failed(MediaProviderOutcome.Failed(when (e.failure) {
                MediaHttpFailure.OFFLINE -> tr("common.offline", "Offline")
                MediaHttpFailure.TIMEOUT -> tr("common.timed_out", "Timed out")
                MediaHttpFailure.TOO_LARGE -> tr("common.response_too_large", "Response too large")
                else -> tr("common.network_error", "Network error")
            }, retryable = e.failure != MediaHttpFailure.TOO_LARGE && e.failure != MediaHttpFailure.BLOCKED_HOST,
                offline = e.failure == MediaHttpFailure.OFFLINE))
        }
        when (resp.status) {
            200 -> Unit
            404 -> return failed(MediaProviderOutcome.NotFound)
            401, 403 -> return failed(MediaProviderOutcome.Unauthorized)
            429 -> return failed(MediaProviderOutcome.RateLimited(retryAfterMs(resp.header("Retry-After"), now()) ?: 30_000))
            503 -> return failed(MediaProviderOutcome.RateLimited(retryAfterMs(resp.header("Retry-After"), now()) ?: 60_000))
            in 500..599 -> return failed(MediaProviderOutcome.Failed(tr("media.media_provider.provider_error",
                "Provider error {status}",
                resp.status), retryable = true))
            else -> return failed(MediaProviderOutcome.Failed(tr("media.media_provider.unexpected_status",
                "Unexpected status {status}",
                resp.status), retryable = false))
        }
        val json = try { Json.parse(resp.text) } catch (_: MediaJsonException) {
            return failed(MediaProviderOutcome.BadSchema(tr("media.media_provider.malformed_json", "Malformed JSON")))
        }
        return parsed(json)
    }

    /** Retry-After is delta-seconds or an HTTP-date; clamp to [1s, 1h]. */
    fun retryAfterMs(value: String?, nowMs: Long): Long? {
        val v = value?.trim() ?: return null
        v.toLongOrNull()?.let { return it.coerceIn(1, 3_600) * 1_000 }
        return try {
            val t = java.time.ZonedDateTime.parse(v, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            (t - nowMs).coerceIn(1_000, 3_600_000)
        } catch (e: Exception) { null }
    }

    fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun year(date: String?): Int? = date?.takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull()?.takeIf { it in 1870..2100 }

    private val tags = Regex("<[^>]{0,200}>")
    private val whitespace = Regex("\\s+")

    /** Provider overviews may contain HTML; display only plain text. */
    fun plain(html: String?): String? = html?.replace(tags, "")?.replace("&amp;", "&")
        ?.replace("&quot;", "\"")?.replace("&#39;", "'")?.replace("&lt;", "<")?.replace("&gt;", ">")
        ?.replace(whitespace, " ")?.trim()?.take(1200)?.ifEmpty { null }
}
