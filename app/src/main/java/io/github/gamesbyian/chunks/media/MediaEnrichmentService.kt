package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.MediaEnrichmentCachePolicy
import io.github.gamesbyian.chunks.model.MediaLookupOrigin
import io.github.gamesbyian.chunks.model.MediaMetadataCacheDecision
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import io.github.gamesbyian.chunks.model.MediaMetadataCacheReceipt
import io.github.gamesbyian.chunks.model.MediaMetadataReceiptState
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

/** User-configurable media enrichment preferences. Online lookup is enabled by default and can be disabled. */
data class MediaPrivacySettings(
    val onlineLookupConsent: Boolean = true,
    /** Look up transfers as they become visible, without a tap. Needs [onlineLookupConsent]. */
    val automaticLookup: Boolean = true,
    val disabledProviders: Set<String> = emptySet(),
    /** Providers that are off by default (e.g. AniList) and that the user explicitly turned on. */
    val enabledProviders: Set<String> = emptySet(),
    val showArtwork: Boolean = true,
    val downloadArtwork: Boolean = true,
    val artworkOnMeteredNetwork: Boolean = false,
    /** Presentation only: 64dp list artwork instead of the compact 40dp default. */
    val largeListArtwork: Boolean = false,
    /** Presentation only: show "Similar transfers" in expanded details (SHARED-MEDIA-IDENTITY default on). */
    val showSimilarTransfers: Boolean = true,
    /** Similar transfers from the viewed transfer's own environment only (default: all configured). */
    val similarSameEnvironmentOnly: Boolean = false,
    val similarPreviewCount: Int = 5,
    /** Media families ([MediaAssignmentRule.familyOf]) never identified automatically; manual lookup still works. */
    val automaticOffFamilies: Set<String> = emptySet()
) {
    fun automaticFor(kind: MediaKind): Boolean = MediaAssignmentRule.familyOf(kind) !in automaticOffFamilies

    companion object {
        /** Families offered as per-category switches, with labels. */
        val AUTOMATIC_FAMILIES by localized { listOf("movie" to tr("common.movies", "Movies"), "tv" to "TV", "music" to tr("common.music", "Music"), "book" to tr("common.books", "Books"),
            "comic" to tr("common.comics", "Comics"), "magazine" to tr("common.magazines", "Magazines"), "game" to tr("common.games", "Games")) }
    }
}

fun MediaPrivacySettings.providerOn(info: MediaProviderInfo): Boolean =
    if (info.enabledByDefault) info.id !in disabledProviders else info.id in enabledProviders

data class MediaNetworkState(val online: Boolean, val metered: Boolean, val powerSaver: Boolean = false)

enum class MediaLookupStatus {
    MATCHED, NEEDS_REVIEW, NOT_FOUND, BLOCKED_CONSENT, REFUSED, NO_PROVIDER, PROVIDER_COOLDOWN, OFFLINE, ERROR_RETRYABLE
}

/** One line of the "Why?" lookup explanation; never contains the query text or secrets. */
data class ProviderAttempt(val provider: String, val outcome: String, val fromCache: Boolean = false)

data class MediaLookupResult(
    val status: MediaLookupStatus,
    val match: MediaCandidate? = null,
    val alternates: List<MediaCandidate> = emptyList(),
    val attempts: List<ProviderAttempt> = emptyList(),
    val message: String,
    val retryNotBeforeMs: Long? = null,
    /** With NEEDS_REVIEW: the likeliest of [alternates], for provisional artwork only. Never an identification. */
    val probable: MediaCandidate? = null
)

/**
 * Provider-independent orchestrator: sanitized query → per-provider cache policy → rate/cooldown
 * gate → typed adapter → deterministic matching → optional refine → artwork completion from a later
 * provider. Blocking; run on a background dispatcher. Never touches transfer or engine state.
 */
class MediaEnrichmentService(
    private val providers: List<MediaMetadataProvider>,
    private val http: MediaHttp,
    private val cache: MediaQueryCache,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    /** Longest polite wait for a provider's own minimum interval before deferring instead. */
    private val maxWaitMs: Long = 2_500
) {
    companion object {
        const val SCHEMA_VERSION = 1
        const val FOUND_TTL_MS = 30L * 24 * 3600_000
        const val NOT_FOUND_TTL_MS = 3L * 24 * 3600_000
        const val MANUAL_NOT_FOUND_TTL_MS = 3600_000L
        const val FAILURE_TTL_MS = 10L * 60_000
    }

    // Identification and the independently running artwork picker share each provider's admission state.
    private val admission = providers.associate { it.info.id to ProviderAdmission(it.info.minIntervalMs) }
    private val revision = java.util.concurrent.atomic.AtomicLong(0L)
    private val commitLock = Any()
    private var cacheEpoch = 0L

    private class ProviderAdmission(private val intervalMs: Long) {
        class Turn(val generation: Long, val waitMs: Long)
        private var nextCall = intervalMs
        private var retryAt = 0L
        private var keyRefused = false
        private var generation = 0L

        @Synchronized fun reset() {
            generation++
            retryAt = 0L
            keyRefused = false
        }

        @Synchronized fun keyWasRefused(): Boolean = keyRefused
        @Synchronized fun coolingDown(now: Long): Long? = retryAt.takeIf { now < it }
        @Synchronized fun available(now: Long): Boolean = !keyRefused && now >= retryAt
        @Synchronized fun nextAllowed(): Long = nextCall
        @Synchronized fun current(turn: Turn): Boolean = generation == turn.generation
        @Synchronized fun maySend(turn: Turn, now: Long): Boolean = current(turn) && available(now)

        @Synchronized fun reserve(now: Long, maxWaitMs: Long): Turn? {
            if (!available(now)) return null
            val at = maxOf(now, nextCall)
            if (at - now > maxWaitMs) return null
            nextCall = at + intervalMs
            return Turn(generation, at - now)
        }

        @Synchronized fun coolDown(turn: Turn, retry: Long) {
            if (current(turn)) retryAt = maxOf(retryAt, retry)
        }

        @Synchronized fun refuseKey(turn: Turn) {
            if (current(turn)) keyRefused = true
        }
    }

    fun providerInfos(): List<MediaProviderInfo> = providers.map { it.info }

    /** Returns configuration only; this does not trigger an outbound provider request. */
    fun hasConfiguredArtworkProvider(kind: MediaKind, preferences: MediaPrivacySettings): Boolean =
        providers.any { it.info.providesArtwork && (it.info.artworkKinds ?: it.info.kinds).any(kind::compatibleWith) &&
            preferences.providerOn(it.info) && it.isConfigured() }

    /** Exact artwork source eligibility for saved matches. No HTTP, title or credential disclosure. */
    fun isConfiguredArtworkSource(id: String, preferences: MediaPrivacySettings): Boolean =
        providers.any { it.info.id == id && it.info.providesArtwork &&
            preferences.providerOn(it.info) && it.isConfigured() }

    fun resetProviderPause(provider: String) { admission[provider]?.reset() }

    /** Serializes a privacy purge with in-flight lookups and their response-cache commits. */
    fun clearLookupHistory() {
        synchronized(commitLock) {
            cacheEpoch++
            cache.clear()
        }
    }

    private class CacheWrite(val entry: CachedLookup, val previous: CachedLookup?)

    private inner class CacheBatch(private val epoch: Long) {
        private val pending = LinkedHashMap<MediaMetadataCacheKey, CacheWrite>()

        fun read(key: MediaMetadataCacheKey): CachedLookup? = pending[key]?.entry ?: cache.get(key)

        fun put(entry: CachedLookup, previous: CachedLookup?) {
            val key = entry.receipt.key
            val original = pending[key]
            pending[key] = CacheWrite(entry, if (original == null) previous else original.previous)
        }

        fun commit(requestAllowed: () -> Boolean) {
            if (pending.isEmpty()) return
            synchronized(commitLock) {
                if (cacheEpoch != epoch || !requestAllowed()) return
                // An artwork lookup can commit while identification is still waiting for another provider.
                cache.putAll(pending.values.mapNotNull { write ->
                    write.entry.takeIf { cache.get(it.receipt.key) == write.previous }
                })
            }
        }
    }

    private fun <T> withCacheBatch(requestAllowed: () -> Boolean, work: (CacheBatch) -> T): T {
        val batch = CacheBatch(synchronized(commitLock) { cacheEpoch })
        try {
            return work(batch)
        } finally {
            batch.commit(requestAllowed)
        }
    }

    @Synchronized
    fun lookup(recognition: MediaRecognition, settings: MediaPrivacySettings, network: MediaNetworkState,
               origin: MediaLookupOrigin = MediaLookupOrigin.USER_REQUEST,
               requestAllowed: () -> Boolean = { true }): MediaLookupResult = withCacheBatch(requestAllowed) { batch ->
        val query = when (val d = MediaQuerySanitizer.fromRecognition(recognition)) {
            is MediaQueryDecision.Refused -> return@withCacheBatch MediaLookupResult(MediaLookupStatus.REFUSED, message = d.reason)
            is MediaQueryDecision.Allowed -> d.query
        }
        val alternative = MediaQuerySanitizer.movieAlternative(query)
            ?: return@withCacheBatch lookupSingle(query, settings, network, origin, recognition.episodeTitle, requestAllowed, batch)
        val candidates = mutableListOf<MediaCandidate>()
        val original = lookupSingle(query, settings, network, origin, recognition.episodeTitle, requestAllowed, batch,
            observe = { candidates.addAll(it) })
        if (original.status !in setOf(MediaLookupStatus.NOT_FOUND, MediaLookupStatus.NEEDS_REVIEW)) return@withCacheBatch original

        val alternate = lookupSingle(alternative, settings, network, origin, null, requestAllowed, batch,
            exactAlternative = true, observe = { candidates.addAll(it) })
        if (alternate.status == MediaLookupStatus.BLOCKED_CONSENT || !requestAllowed())
            return@withCacheBatch MediaLookupResult(MediaLookupStatus.BLOCKED_CONSENT, message = tr("media.media_enrichment_service.lookup_is_no_longer_authorized",
                "Lookup is no longer authorized"))

        // Keep contenders from both searches, including results the original wording did not score highly.
        var exactAlternative = false
        val combined = buildList {
            for (candidate in candidates) {
                val second = MediaCandidateMatcher.score(alternative, candidate)
                if (second.eligible && second.titleSimilarity == 1.0) {
                    exactAlternative = true
                    add(candidate)
                } else {
                    val first = MediaCandidateMatcher.score(query, candidate)
                    if (first.eligible && first.titleSimilarity >= MediaCandidateMatcher.CONFIDENT_TITLE_SIMILARITY)
                        add(candidate)
                }
            }
        }
        if (!exactAlternative) return@withCacheBatch (if (original.status == MediaLookupStatus.NOT_FOUND) alternate else original)
            .copy(attempts = original.attempts + alternate.attempts)
        val plausible = MediaCandidateMatcher.distinctWorks(combined.asSequence())
        val attempts = original.attempts + alternate.attempts
        if (plausible.size > 1) return@withCacheBatch MediaLookupResult(MediaLookupStatus.NEEDS_REVIEW,
            alternates = plausible.take(12), attempts = attempts, message = tr("media.media_enrichment_service.several_works_fit_this_release_name",
                "Several works fit this release name"))
        val match = plausible.singleOrNull()?.let { candidate ->
            alternate.match?.takeIf { MediaCandidateMatcher.sameRecord(it, candidate) } ?: candidate
        }
        if (match != null) return@withCacheBatch MediaLookupResult(MediaLookupStatus.MATCHED, match,
            attempts = attempts, message = tr("media.media_enrichment_service.matched_with",
                "Matched with {providerName}",
                providerName(match.ref.provider)))
        return@withCacheBatch (if (original.status == MediaLookupStatus.NOT_FOUND) alternate else original).copy(attempts = attempts)
    }

    @Synchronized
    fun lookup(query: MediaLookupQuery, settings: MediaPrivacySettings, network: MediaNetworkState,
               origin: MediaLookupOrigin = MediaLookupOrigin.USER_REQUEST, episodeTitle: String? = null,
               requestAllowed: () -> Boolean = { true }): MediaLookupResult =
        withCacheBatch(requestAllowed) { batch ->
            lookupSingle(query, settings, network, origin, episodeTitle, requestAllowed, batch)
        }

    private fun lookupSingle(query: MediaLookupQuery, settings: MediaPrivacySettings, network: MediaNetworkState,
                             origin: MediaLookupOrigin, episodeTitle: String?, requestAllowed: () -> Boolean, batch: CacheBatch,
                             exactAlternative: Boolean = false, observe: (List<MediaCandidate>) -> Unit = {}): MediaLookupResult {
        val requestHttp = guarded(requestAllowed)
        if (!settings.onlineLookupConsent) return MediaLookupResult(MediaLookupStatus.BLOCKED_CONSENT,
            message = tr("media.media_enrichment_service.online_lookup_is_off_turn_it_on",
                "Online lookup is off. Turn it on in media settings to search providers."))
        if (!requestAllowed()) return MediaLookupResult(MediaLookupStatus.BLOCKED_CONSENT, message = tr("media.media_enrichment_service.lookup_is_no_longer_authorized",
            "Lookup is no longer authorized"))
        if (origin == MediaLookupOrigin.CONSENTED_BACKGROUND_ENRICHMENT &&
            (!settings.automaticLookup || !settings.showArtwork || !settings.downloadArtwork ||
                network.metered || network.powerSaver))
            return MediaLookupResult(MediaLookupStatus.BLOCKED_CONSENT, message = when {
                !settings.automaticLookup -> tr("media.media_enrichment_service.automatic_identification_is_switched_off",
                    "Automatic identification is switched off")
                !settings.showArtwork || !settings.downloadArtwork -> tr("media.media_enrichment_service.automatic_artwork_collection_is_switched_off",
                    "Automatic artwork collection is switched off")
                network.powerSaver -> tr("media.media_enrichment_service.automatic_identification_is_paused_in_power_saver",
                    "Automatic identification is paused in power saver mode")
                else -> tr("media.media_enrichment_service.automatic_identification_is_waiting_for_an_unmetered",
                    "Automatic identification is waiting for an unmetered connection")
            })
        val eligible = providers.filter { settings.providerOn(it.info) && it.supports(query) && it.isConfigured() }
        if (eligible.isEmpty()) return MediaLookupResult(MediaLookupStatus.NO_PROVIDER,
            message = tr("media.media_enrichment_service.no_enabled_provider_covers_lookups_add_your",
                "No enabled provider covers {kindLabel} lookups{any, select, yes { (add your own key in media settings)} other {}}",
                query.kind.label.lowercase(), providers.any { it.supports(query) && !it.isConfigured() }))

        val attempts = mutableListOf<ProviderAttempt>()
        val review = mutableListOf<ScoredCandidate>()
        var probable: MediaCandidate? = null
        var confident: MediaCandidate? = null
        var cooldown: Long? = null
        var offline = false
        var retryable = false
        var keyRefused = false
        for (provider in eligible) {
            if (!requestAllowed()) return MediaLookupResult(MediaLookupStatus.BLOCKED_CONSENT, message = tr("media.media_enrichment_service.lookup_is_no_longer_authorized",
                "Lookup is no longer authorized"))
            val id = provider.info.id
            val key = MediaQueryKeys.of(id, query, alternate = exactAlternative)
            val cached = batch.read(key)
            val now = clock()
            val decision = cacheDecision(key, cached, network, now)
            val candidates: List<MediaCandidate> = when (decision) {
                MediaMetadataCacheDecision.FRESH_VERIFIED -> { attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.found_cached",
                    "Found (cached)"), true)); cached!!.candidates }
                MediaMetadataCacheDecision.STALE_DISPLAY_ONLY -> { attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.found_cached_offline",
                    "Found (cached, offline)"), true)); cached!!.candidates }
                MediaMetadataCacheDecision.NEGATIVE_CACHE -> { attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.no_match_checked_recently",
                    "No match (checked recently)"), true)); continue }
                MediaMetadataCacheDecision.WAIT_FOR_RETRY -> {
                    attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.waiting_to_retry", "Waiting to retry"), true))
                    cooldown = minOf(cooldown ?: Long.MAX_VALUE, cached?.receipt?.retryNotBeforeMs ?: cached!!.receipt.expiresAtMs)
                    continue
                }
                MediaMetadataCacheDecision.OFFLINE_MISS -> { attempts.add(ProviderAttempt(id, tr("common.offline", "Offline"))); offline = true; continue }
                MediaMetadataCacheDecision.FETCH_ELIGIBLE -> {
                    val outcome = fetch(provider, query, key, attempts, requestHttp, requestAllowed, batch, cached)
                    when (outcome) {
                        is FetchResult.Cooldown -> cooldown = minOf(cooldown ?: Long.MAX_VALUE, outcome.until)
                        FetchResult.Offline -> offline = true
                        FetchResult.Retryable -> retryable = true
                        FetchResult.KeyRefused -> keyRefused = true
                        else -> {}
                    }
                    if (outcome !is FetchResult.Candidates) continue
                    outcome.list
                }
                MediaMetadataCacheDecision.SCHEMA_QUARANTINE -> { attempts.add(ProviderAttempt(id, tr("common.skipped", "Skipped"))); continue }
            }
            if (!requestAllowed()) return MediaLookupResult(MediaLookupStatus.BLOCKED_CONSENT, message = tr("media.media_enrichment_service.lookup_is_no_longer_authorized",
                "Lookup is no longer authorized"))
            observe(candidates)
            when (val m = MediaCandidateMatcher.match(query, candidates, episodeTitle, exactTitleOnly = exactAlternative)) {
                is MediaMatchDecision.Confident -> {
                    val refined = refine(provider, m.best.candidate, query, requestHttp)
                    if (confident == null) {
                        confident = refined
                        if (!exactAlternative && (refined.artwork.isNotEmpty() || !settings.downloadArtwork)) break
                    } else if (confident.artwork.isEmpty() && refined.artwork.isNotEmpty() &&
                        safeArtworkCompletion(confident, refined)) {
                        // Metadata and artwork are independent: keep the first record, add later art.
                        confident = confident.copy(artwork = refined.artwork)
                        if (!exactAlternative) break
                    }
                }
                is MediaMatchDecision.Ambiguous -> {
                    val resolved = if (confident == null) disambiguateByEpisode(provider, query, m, episodeTitle, requestHttp) else null
                    if (resolved != null) {
                        attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.matched_by_episode", "Matched by episode")))
                        confident = resolved
                        if (resolved.artwork.isNotEmpty()) break
                    } else {
                        review.addAll(m.ranked.filter { it.eligible })
                        if (probable == null) probable = m.probable?.candidate
                    }
                }
                is MediaMatchDecision.NoMatch -> attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.no_close_title",
                    "No close title")))
            }
        }
        val found = confident
        if (found != null) {
            // A later provider returning only one record cannot erase an earlier
            // provider's *known* same-title ambiguity. If two strong, eligible
            // alternatives remained unresolved, an automatic poster would risk
            // assigning the wrong series/release. Keep the later result as an
            // explicit candidate rather than silently elevating it to verified.
            val competingWorks = MediaCandidateMatcher.distinctWorks(
                review.asSequence().filter {
                    it.eligible && it.titleSimilarity >= MediaCandidateMatcher.CONFIDENT_TITLE_SIMILARITY
                }.map { it.candidate }
            )
            if (competingWorks.size >= 2) {
                return MediaLookupResult(MediaLookupStatus.NEEDS_REVIEW, null,
                    (listOf(found) + competingWorks).distinctBy { it.ref }.take(12),
                    attempts = attempts,
                    message = tr("media.media_enrichment_service.several_works_share_this_title_across_providers",
                        "Several works share this title across providers; choose the correct one."),
                    // Another provider naming one of these exact records says which is meant, not that it is certain.
                    probable = competingWorks.singleOrNull { it.ref in found.crossReferences } ?: probable)
            }
            return MediaLookupResult(MediaLookupStatus.MATCHED, found,
                alternates = review.map { it.candidate }.filter { it.ref != found.ref }.take(12),
                attempts = attempts, message = tr("media.media_enrichment_service.matched_with",
                    "Matched with {providerName}",
                    providerName(found.ref.provider)))
        }
        if (review.isNotEmpty()) {
            val ranked = review.sortedByDescending { it.score }.map { it.candidate }.distinctBy { it.ref }
            return MediaLookupResult(MediaLookupStatus.NEEDS_REVIEW, null, ranked.take(12), attempts,
                tr("media.media_enrichment_service.several_possible_matches_choose_the_right_one",
                    "Several possible matches. Choose the right one."), probable = probable)
        }
        return when {
            cooldown != null -> MediaLookupResult(MediaLookupStatus.PROVIDER_COOLDOWN, attempts = attempts,
                message = tr("media.media_enrichment_service.provider_busy_try_again_later", "Provider busy; try again later"), retryNotBeforeMs = cooldown)
            offline -> MediaLookupResult(MediaLookupStatus.OFFLINE, attempts = attempts, message = tr("media.media_enrichment_service.offline_lookup_will_need_a_connection",
                "Offline; lookup will need a connection"))
            retryable -> MediaLookupResult(MediaLookupStatus.ERROR_RETRYABLE, attempts = attempts, message = tr("common.lookup_failed_try_again",
                "Lookup failed; try again"))
            keyRefused -> MediaLookupResult(MediaLookupStatus.NO_PROVIDER, attempts = attempts,
                message = tr("media.media_enrichment_service.an_online_media_provider_rejected_its_key",
                    "An online media provider rejected its key or access; check provider credentials in Options"))
            else -> MediaLookupResult(MediaLookupStatus.NOT_FOUND, attempts = attempts, message = tr("media.media_enrichment_service.no_match_found",
                "No match found"))
        }
    }

    private fun cacheDecision(
        key: MediaMetadataCacheKey, cached: CachedLookup?, network: MediaNetworkState, now: Long
    ): MediaMetadataCacheDecision = MediaEnrichmentCachePolicy.decide(key, cached?.receipt,
        networkAllowed = network.online, currentSchemaVersion = SCHEMA_VERSION, nowMs = now,
        staleDisplayAllowed = true)

    private sealed class FetchResult {
        data class Candidates(val list: List<MediaCandidate>) : FetchResult()
        data class Cooldown(val until: Long) : FetchResult()
        object Offline : FetchResult()
        object Retryable : FetchResult()
        object KeyRefused : FetchResult()
        object Nothing : FetchResult()
    }

    private fun fetch(provider: MediaMetadataProvider, query: MediaLookupQuery,
                      key: MediaMetadataCacheKey, attempts: MutableList<ProviderAttempt>, requestHttp: MediaHttp,
                      requestAllowed: () -> Boolean, batch: CacheBatch, previous: CachedLookup?): FetchResult {
        val id = provider.info.id
        val gate = admission.getValue(id)
        val turn = waitTurn(gate)
        if (turn == null) {
            if (gate.keyWasRefused()) {
                attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.paused_check_provider_key",
                    "Paused: check provider key")))
                return FetchResult.KeyRefused
            }
            val until = gate.coolingDown(clock())
            attempts.add(ProviderAttempt(id, if (until == null) tr("media.media_enrichment_service.rate_limit_deferred",
                "Rate limit; deferred") else tr("media.media_enrichment_service.cooling_down",
                "Cooling down")))
            return FetchResult.Cooldown(until ?: gate.nextAllowed())
        }
        val outcome = provider.search(query, guarded({ gate.maySend(turn, clock()) }, requestHttp))
        if (!gate.current(turn) || !requestAllowed()) return FetchResult.Nothing
        val now = clock()
        fun store(state: MediaMetadataReceiptState, ttl: Long, retry: Long? = null, list: List<MediaCandidate> = emptyList()) =
            batch.put(CachedLookup(MediaMetadataCacheReceipt(key, revision.incrementAndGet(),
                SCHEMA_VERSION, now, now + ttl, state, retry), list), previous)
        return when (outcome) {
            is MediaProviderOutcome.Found -> {
                store(MediaMetadataReceiptState.VERIFIED, FOUND_TTL_MS, list = outcome.candidates)
                attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.found",
                    "Found {candidatesCount}",
                    outcome.candidates.size)))
                FetchResult.Candidates(outcome.candidates)
            }
            MediaProviderOutcome.NotFound -> {
                store(MediaMetadataReceiptState.NOT_FOUND, if (query.manual) MANUAL_NOT_FOUND_TTL_MS else NOT_FOUND_TTL_MS)
                attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.no_match", "No match"))); FetchResult.Nothing
            }
            is MediaProviderOutcome.RateLimited -> {
                val retry = now + outcome.retryAfterMs
                gate.coolDown(turn, retry)
                store(MediaMetadataReceiptState.RATE_LIMITED, outcome.retryAfterMs, retry)
                attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.rate_limited", "Rate limited"))); FetchResult.Cooldown(retry)
            }
            MediaProviderOutcome.Unauthorized -> {
                if (!provider.info.requiresUserKey) {
                    val retry = now + 10 * 60_000L
                    gate.coolDown(turn, retry)
                    attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.access_refused_will_retry_later",
                        "Access refused; will retry later"))); return FetchResult.Cooldown(retry)
                }
                gate.refuseKey(turn)
                attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.rejected_key_or_access", "Rejected key or access"))); FetchResult.KeyRefused
            }
            is MediaProviderOutcome.Failed -> {
                if (outcome.reason == "Offline") { attempts.add(ProviderAttempt(id, tr("common.offline", "Offline"))); return FetchResult.Offline }
                if (outcome.retryable) store(MediaMetadataReceiptState.TEMPORARY_FAILURE, FAILURE_TTL_MS, now + FAILURE_TTL_MS)
                attempts.add(ProviderAttempt(id, outcome.reason))
                if (outcome.retryable) FetchResult.Retryable else FetchResult.Nothing
            }
            is MediaProviderOutcome.BadSchema -> {
                store(MediaMetadataReceiptState.TEMPORARY_FAILURE, 24 * 3600_000L, now + 24 * 3600_000L)
                attempts.add(ProviderAttempt(id, tr("media.media_enrichment_service.unexpected_response", "Unexpected response"))); FetchResult.Nothing
            }
        }
    }

    /**
     * Adds the same provider details a confident automatic match receives (episode/season, cast,
     * writing credits) to a candidate the user chose from suggestions or search results. Only the
     * candidate's own provider is asked, and only under the same consent, network and provider
     * settings as a lookup; any refusal or failure returns [candidate] unchanged.
     */
    @Synchronized
    fun complete(candidate: MediaCandidate, query: MediaLookupQuery, settings: MediaPrivacySettings,
                 network: MediaNetworkState, requestAllowed: () -> Boolean = { true }): MediaCandidate {
        if (!settings.onlineLookupConsent || !network.online || !requestAllowed()) return candidate
        val provider = providers.firstOrNull { it.info.id == candidate.ref.provider && settings.providerOn(it.info) &&
            it.isConfigured() } ?: return candidate
        return refine(provider, candidate, query, guarded(requestAllowed))
    }

    /** A user-requested provider call: [answered] is false when the provider was not asked or did not answer. */
    data class Explicit<T>(val value: T, val answered: Boolean)

    /** Not paused for a refused key and not cooling down after a rate limit or refusal. */
    private fun available(p: MediaMetadataProvider): Boolean = admission.getValue(p.info.id).available(clock())

    /** Whether [refreshDetails] can add details for this record now: its provider is enabled, configured, available and refines it. */
    fun refreshes(candidate: MediaCandidate, settings: MediaPrivacySettings? = null, season: Int? = candidate.season): Boolean =
        providers.any { it.info.id == candidate.ref.provider && (settings == null || settings.providerOn(it.info)) && it.isConfigured() &&
            (season != null || it.refinesWithoutSeason) && available(it) }

    /** Whether the record's own provider can offer more images right now (enabled, configured and available). */
    fun offersMoreArtwork(candidate: MediaCandidate, settings: MediaPrivacySettings): Boolean =
        providers.any { it.info.id == candidate.ref.provider && it.offersMoreArtwork && settings.providerOn(it.info) &&
            it.isConfigured() && available(it) }

    /** One explicit, consented request for more images of this exact record. */
    @Synchronized
    fun moreArtwork(candidate: MediaCandidate, settings: MediaPrivacySettings, network: MediaNetworkState,
                    requestAllowed: () -> Boolean = { true }): Explicit<List<ArtworkCandidate>> {
        val none = Explicit(emptyList<ArtworkCandidate>(), false)
        if (!settings.onlineLookupConsent || !network.online || !requestAllowed() || candidate.kind == MediaKind.ADULT) return none
        val provider = providers.firstOrNull { it.info.id == candidate.ref.provider && it.offersMoreArtwork &&
            settings.providerOn(it.info) && it.isConfigured() }?.takeIf(::available) ?: return none
        return gallery(provider, candidate, guarded(requestAllowed)) ?: none
    }

    /** One provider's images for the artwork picker. [work] names the record when it isn't the identified one. */
    data class OfferedArtwork(val image: ArtworkCandidate, val work: MediaCandidate)
    /** [problem] is null when the provider answered, even with nothing. */
    data class ProviderArtwork(val images: List<OfferedArtwork>, val problem: String? = null)

    /** Enabled, configured providers that cover [kind] and have images. No request. */
    fun artworkSources(kind: MediaKind, settings: MediaPrivacySettings): List<MediaProviderInfo> =
        providers.filter { it.info.providesArtwork && settings.providerOn(it.info) && it.isConfigured() &&
            it.info.kinds.any(kind::compatibleWith) }.map { it.info }

    /**
     * Every image one provider has for [work], or for the closest titles to [query] when nothing is identified.
     * The person asked for this by opening the picker. Uses the same consent, rate limits, cooldowns and answer
     * cache as a lookup, but not its lock. Another provider's record counts only when it is the same work.
     */
    fun artworkFrom(providerId: String, work: MediaCandidate?, query: MediaLookupQuery, settings: MediaPrivacySettings,
                    network: MediaNetworkState, requestAllowed: () -> Boolean): ProviderArtwork {
        val none = emptyList<OfferedArtwork>()
        val provider = providers.firstOrNull { it.info.id == providerId && settings.providerOn(it.info) && it.isConfigured() }
            ?: return ProviderArtwork(none, tr("media.media_enrichment_service.is_off", "is off"))
        if (!settings.onlineLookupConsent || !requestAllowed()) return ProviderArtwork(none, tr("media.media_enrichment_service.needs_online_lookup",
            "needs online lookup"))
        if (work?.kind == MediaKind.ADULT) return ProviderArtwork(none, tr("media.media_enrichment_service.is_off", "is off"))
        val http = guarded(requestAllowed)
        val records: List<MediaCandidate> = if (work?.ref?.provider == providerId) listOf(work) else {
            if (!provider.supports(query)) return ProviderArtwork(none)
            val key = MediaQueryKeys.of(providerId, query)
            val cached = cache.get(key)
            val found = when (cacheDecision(key, cached, network, clock())) {
                MediaMetadataCacheDecision.FRESH_VERIFIED, MediaMetadataCacheDecision.STALE_DISPLAY_ONLY ->
                    requireNotNull(cached).candidates
                MediaMetadataCacheDecision.NEGATIVE_CACHE -> return ProviderArtwork(none)
                MediaMetadataCacheDecision.OFFLINE_MISS ->
                    return if (cached?.receipt?.state == MediaMetadataReceiptState.NOT_FOUND) ProviderArtwork(none)
                    else ProviderArtwork(none, tr("media.media_enrichment_service.is_offline", "is offline"))
                MediaMetadataCacheDecision.WAIT_FOR_RETRY ->
                    return ProviderArtwork(none, if (network.online) tr("media.media_enrichment_service.is_busy", "is busy") else tr("media.media_enrichment_service.is_offline",
                        "is offline"))
                MediaMetadataCacheDecision.SCHEMA_QUARANTINE -> return ProviderArtwork(none, tr("common.didnt_answer", "didn't answer"))
                MediaMetadataCacheDecision.FETCH_ELIGIBLE -> {
                    if (!available(provider)) return ProviderArtwork(none, tr("media.media_enrichment_service.is_busy", "is busy"))
                    val fetched = withCacheBatch(requestAllowed) { batch ->
                        fetch(provider, query, key, mutableListOf(), http, requestAllowed, batch, cached)
                    }
                    when (val answer = fetched) {
                        is FetchResult.Candidates -> answer.list
                        FetchResult.Nothing -> return ProviderArtwork(none)
                        FetchResult.Offline -> return ProviderArtwork(none, tr("media.media_enrichment_service.is_offline", "is offline"))
                        FetchResult.KeyRefused -> return ProviderArtwork(none, tr("media.media_enrichment_service.refused_its_key",
                            "refused its key"))
                        is FetchResult.Cooldown -> return ProviderArtwork(none, tr("media.media_enrichment_service.is_busy", "is busy"))
                        FetchResult.Retryable -> return ProviderArtwork(none, tr("common.didnt_answer", "didn't answer"))
                    }
                }
            }
            val close = MediaCandidateMatcher.match(query, found).ranked.filter { it.eligible &&
                it.titleSimilarity >= MediaCandidateMatcher.CONFIDENT_TITLE_SIMILARITY }.map { it.candidate }
            if (work == null) close.take(4)
            else close.filter { MediaCandidateMatcher.sameRecord(work, it) || safeArtworkCompletion(work, it) }.take(2)
        }
        val images = ArrayList<OfferedArtwork>()
        var problem: String? = null
        records.forEachIndexed { i, record ->
            if (!requestAllowed()) return ProviderArtwork(images, tr("media.media_enrichment_service.was_stopped", "was stopped"))
            val known = if (network.online && record.artwork.isEmpty() && provider.refinesWithoutSeason)
                refine(provider, record, query, http) else record
            images += known.artwork.map { OfferedArtwork(it, known) }
            // The full gallery of one record only: the identified work, or the best title.
            if (i > 0 || !provider.offersMoreArtwork) return@forEachIndexed
            if (!network.online) { problem = tr("media.media_enrichment_service.is_offline", "is offline"); return@forEachIndexed }
            val result = gallery(provider, known, http)
            if (result == null) { problem = tr("media.media_enrichment_service.is_busy", "is busy"); return@forEachIndexed }
            images += result.value.map { OfferedArtwork(it, known) }
            if (!result.answered) problem = tr("common.didnt_answer", "didn't answer")
        }
        return ProviderArtwork(images.distinctBy { it.image.url }, problem)
    }

    /** The user's explicit "Refresh details": [complete] for this record, reporting whether its provider answered. */
    @Synchronized
    fun refreshDetails(candidate: MediaCandidate, query: MediaLookupQuery, settings: MediaPrivacySettings,
                       network: MediaNetworkState, requestAllowed: () -> Boolean = { true }): Explicit<MediaCandidate> {
        val none = Explicit(candidate, false)
        if (!settings.onlineLookupConsent || !network.online || !requestAllowed()) return none
        val provider = providers.firstOrNull { it.info.id == candidate.ref.provider && settings.providerOn(it.info) &&
            it.isConfigured() }?.takeIf(::available) ?: return none
        return refineDetails(provider, candidate, query, guarded(requestAllowed))
    }

    private fun gallery(provider: MediaMetadataProvider, candidate: MediaCandidate, http: MediaHttp): Explicit<List<ArtworkCandidate>>? =
        fetchDetails(provider, http, emptyList()) { tracked ->
            provider.moreArtwork(candidate, tracked).filter { it.provider == provider.info.id && it.url.startsWith("https://") }
        }

    private fun <T> fetchDetails(provider: MediaMetadataProvider, http: MediaHttp, fallback: T,
                                 fetch: (MediaHttp) -> T): Explicit<T>? {
        val gate = admission.getValue(provider.info.id)
        val turn = waitTurn(gate) ?: return null
        val tracked = Tracked(guarded({ gate.maySend(turn, clock()) }, http), clock)
        val value = runCatching { fetch(tracked) }.getOrDefault(fallback)
        if (!gate.current(turn)) return null
        val retry = tracked.retryUntil
        when {
            retry != null -> gate.coolDown(turn, retry)
            tracked.refused && provider.info.requiresUserKey -> gate.refuseKey(turn)
            tracked.refused -> gate.coolDown(turn, clock() + 10 * 60_000L)
        }
        return Explicit(value, tracked.answered)
    }

    private class Tracked(private val inner: MediaHttp, private val clock: () -> Long) : MediaHttp {
        var answered = false
        var refused = false
        var retryUntil: Long? = null
        private fun note(r: MediaHttpResponse) = r.also {
            when (it.status) {
                in 200..299, 404 -> answered = true
                429, 503 -> {
                    val now = clock()
                    val delay = ProviderHttp.retryAfterMs(it.header("Retry-After"), now) ?: 60_000L
                    retryUntil = maxOf(retryUntil ?: 0L, now + delay)
                }
                401, 403 -> refused = true
            }
        }
        private fun request(read: () -> MediaHttpResponse): MediaHttpResponse {
            if (retryUntil != null || refused) throw MediaHttpException(MediaHttpFailure.BLOCKED_HOST, tr("media.media_enrichment_service.provider_paused",
                "Provider paused"))
            return note(read())
        }
        override fun get(url: String, hosts: MediaHostPolicy, headers: Map<String, String>, maxBytes: Int) =
            request { inner.get(url, hosts, headers, maxBytes) }
        override fun postJson(url: String, hosts: MediaHostPolicy, body: String, headers: Map<String, String>, maxBytes: Int) =
            request { inner.postJson(url, hosts, body, headers, maxBytes) }
    }

    private fun guarded(requestAllowed: () -> Boolean, transport: MediaHttp = http) = object : MediaHttp {
        private fun checkPermission() {
            if (!requestAllowed()) throw MediaHttpException(MediaHttpFailure.BLOCKED_HOST, tr("media.media_enrichment_service.lookup_is_no_longer_authorized",
                "Lookup is no longer authorized"))
        }
        override fun get(url: String, hosts: MediaHostPolicy, headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
            checkPermission()
            return transport.get(url, hosts.whileAllowed(requestAllowed), headers, maxBytes)
        }
        override fun postJson(url: String, hosts: MediaHostPolicy, body: String, headers: Map<String, String>, maxBytes: Int): MediaHttpResponse {
            checkPermission()
            return transport.postJson(url, hosts.whileAllowed(requestAllowed), body, headers, maxBytes)
        }
    }

    private fun waitTurn(gate: ProviderAdmission): ProviderAdmission.Turn? {
        val turn = gate.reserve(clock(), maxWaitMs) ?: return null
        if (turn.waitMs > 0) sleeper(turn.waitMs)
        return turn.takeIf { gate.maySend(it, clock()) }
    }

    private fun refine(provider: MediaMetadataProvider, c: MediaCandidate, q: MediaLookupQuery, http: MediaHttp): MediaCandidate =
        refineDetails(provider, c, q, http).value

    private fun refineDetails(provider: MediaMetadataProvider, c: MediaCandidate, q: MediaLookupQuery,
                              http: MediaHttp): Explicit<MediaCandidate> {
        if (q.season == null && !provider.refinesWithoutSeason) return Explicit(c, false)
        return fetchDetails(provider, http, c) { provider.refine(c, q, it) } ?: Explicit(c, false)
    }

    /** Ask the provider which of the tied shows actually has this exact episode (bounded to 3). */
    private fun disambiguateByEpisode(provider: MediaMetadataProvider, q: MediaLookupQuery, m: MediaMatchDecision.Ambiguous,
                                      episodeTitle: String?, requestHttp: MediaHttp): MediaCandidate? {
        if (q.season == null || q.episode == null) return null
        val top = m.ranked.filter { it.eligible && it.titleSimilarity >= MediaCandidateMatcher.CONFIDENT_TITLE_SIMILARITY }.take(3)
        if (top.size < 2) return null
        val withEpisode = top.mapNotNull { s -> refine(provider, s.candidate, q, requestHttp).takeIf { it.episodeTitle != null } }
        if (withEpisode.size == 1) return withEpisode.single()
        if (episodeTitle != null && withEpisode.size > 1) {
            val byTitle = withEpisode.filter { MediaText.similarity(episodeTitle, it.episodeTitle!!) >= 0.85 }
            if (byTitle.size == 1) return byTitle.single()
        }
        return null
    }

    /** Identity match is stronger than a title match when borrowing another provider's cover.
     * In particular, remakes with identical names must never exchange posters. */
    private fun safeArtworkCompletion(verified: MediaCandidate, source: MediaCandidate): Boolean {
        if (!verified.kind.compatibleWith(source.kind) ||
            MediaText.similarity(verified.title, source.title) < MediaCandidateMatcher.CONFIDENT_TITLE_SIMILARITY)
            return false
        // A same-title TV series can be a reboot, remake or unrelated work.
        // Across *different* provider identities, require two known matching
        // premiere years before borrowing a poster, just as for movies.
        // The same exact provider record may legitimately acquire its own art
        // before its premiere date becomes known (see #1586).
        val differentRecord = verified.ref != source.ref
        if (verified.kind == MediaKind.MOVIE || source.kind == MediaKind.MOVIE ||
            (differentRecord && verified.kind.isTv && source.kind.isTv))
            if (verified.year == null || source.year == null) return false
        if (verified.year != null && source.year != null && verified.year != source.year) return false
        if (verified.season != null && source.season != null && verified.season != source.season) return false
        if (verified.episode != null && source.episode != null && verified.episode != source.episode) return false
        return true
    }

    private fun providerName(id: String) = providers.firstOrNull { it.info.id == id }?.info?.displayName ?: id
}
