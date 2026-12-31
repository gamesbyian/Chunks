package io.github.gamesbyian.chunks.media

import android.graphics.Bitmap
import io.github.gamesbyian.chunks.media.artwork.ArtworkLoadResult
import io.github.gamesbyian.chunks.media.artwork.ArtworkRepository
import io.github.gamesbyian.chunks.model.MediaLookupOrigin
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.media.inspection.mediaObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Everything a transfer row/detail needs to present media identity. Immutable snapshot. */
data class TransferMediaUiState(
    val key: MediaTransferKey,
    val recognition: MediaRecognition,
    val assignment: TransferMediaAssignment? = null,
    val artwork: Bitmap? = null,
    val artworkSource: ArtworkCandidate? = null,
    /** Aspect-preserving poster/cover for detail headers; loaded only on request. */
    val poster: Bitmap? = null,
    /** Wide banner the user chose for the detail header; loaded only on request, never automatic. */
    val banner: Bitmap? = null,
    /** Tags read from this transfer's own completed local audio file, if inspected. */
    val embeddedTags: io.github.gamesbyian.chunks.media.inspection.EmbeddedMediaTags? = null,
    val busy: Boolean = false,
    val searchResults: List<MediaCandidate>? = null,
    val message: String? = null,
    val automaticLookupEnabled: Boolean = true,
    /** Transient, privacy-safe background status, separate from persisted provider identity. */
    val automaticMessage: String? = null,
    val loadedPosterUrl: String? = null
) {
    val state: MediaAssignmentState get() = assignment?.state ?: MediaAssignmentState.NOT_LOOKED_UP
    val match: MediaCandidate? get() = assignment?.displayMatch
    /** The likeliest suggestion. Its art may show, labelled as probable; it is never the identification. */
    val provisional: MediaCandidate? get() = assignment?.provisionalMatch
    val artMatch: MediaCandidate? get() = assignment?.artMatch
    val userArtwork: ArtworkCandidate? get() = assignment?.userArtwork
    /** Real (non-category) art may be shown: a match, a probable match or the user's own image; never adult. */
    val mayShowRealArt: Boolean get() = (artMatch != null || userArtwork != null) && displayKind != MediaKind.ADULT
    /** Category used for bundled art; adult always stays the neutral adult tile. */
    val displayKind: MediaKind get() = when {
        recognition.kind == MediaKind.ADULT -> MediaKind.ADULT
        assignment?.categoryOverride != null -> assignment.categoryOverride
        match != null -> match!!.kind
        else -> recognition.kind
    }
}

/**
 * Coordinates recognition, explicit/consented lookups, user corrections and artwork loading.
 * Background requests require current observer/inventory authority, provider consent and the
 * exact transfer's automation preference. Explicit corrections retain their own scoped request path.
 */
class TransferMediaController(
    private val service: MediaEnrichmentService,
    private val artwork: ArtworkRepository,
    storeFactory: () -> TransferMediaAssignmentStore,
    private val settings: () -> MediaPrivacySettings,
    private val network: () -> MediaNetworkState,
    private val scope: CoroutineScope,
    private val lookupDispatcher: CoroutineDispatcher,
    private val artworkDispatcher: CoroutineDispatcher,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Separate lane so automatic lookups never queue ahead of explicit user actions. */
    private val backgroundDispatcher: CoroutineDispatcher = lookupDispatcher,
    ruleStoreFactory: () -> MediaRuleStore = { InMemoryMediaRuleStore() },
    automationStoreFactory: () -> MediaAutomationPreferences = { InMemoryMediaAutomationPreferences() },
    /** Exact-key local file lists used only as classification evidence; never transmitted. */
    private val fileEvidence: MediaFileEvidenceSource = MediaFileEvidenceSource.NONE,
    /** Its own lane, wide enough that a slow provider never holds up another one's images. */
    private val pickerDispatcher: CoroutineDispatcher = artworkDispatcher
) {
    private val automationStore by lazy(automationStoreFactory)
    private val observationAuthorization = java.util.concurrent.ConcurrentHashMap<MediaTransferKey,
        java.util.concurrent.CopyOnWriteArraySet<() -> Boolean>>()
    private val assignmentLock = Any()
    private val pendingAutomatic = HashSet<MediaTransferKey>()
    /** Bounded exact-account hints; long-lived remote inventory churn must not leak memory. */
    private val artlessFailureRetryAt = BoundedRetryTimestamps<MediaTransferKey>()
    private val providerConfigurationRevision = java.util.concurrent.atomic.AtomicLong(0L)
    private val mediaDataGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    /** Ephemeral provider-configuration attempts are hints, not identity or authorization.
     * Bound historical exact-hash churn without evicting any durable assignment or opt-out. */
    private val lastProviderAttemptRevision = BoundedRetryTimestamps<MediaTransferKey>()
    /** Sanitized query behind each key's last automatic negative/ambiguous result (in memory only). */
    private val lastAutomaticQuery = object : LinkedHashMap<MediaTransferKey, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MediaTransferKey, String>) = size > 10_000
    }
    private val ruleStoreLazy = lazy(ruleStoreFactory)
    private val ruleStore by ruleStoreLazy
    companion object {
        const val MAX_STATES = 96
        private const val MAX_UNDO = 256
        const val MAX_PENDING_AUTOMATIC = 6
        private const val ARTLESS_POSTER_RETRY_MS = 30L * 60_000
        /** Bounds one Similar Transfers index build (visible inventory, all environments). */
        const val MAX_SIMILAR_INVENTORY = 5_000
    }
    // Suspend instead of dropping the seventh and later eligible transfer. Background
    // lookup runs on its own dispatcher; explicit Identify stays on the foreground lane.
    private val automaticSlots = kotlinx.coroutines.sync.Semaphore(MAX_PENDING_AUTOMATIC)

    private val activityLog = MediaActivityLog()
    /** Artwork lookups and downloads of this wave, per transfer; for display only. */
    val activity: StateFlow<Map<MediaTransferKey, MediaActivityStep>> get() = activityLog.steps
    private val assignmentRevisionFlow = MutableStateFlow(0L)
    /** Increments after every stored assignment change; hosts use it to refresh derived views (search). */
    val assignmentRevision: StateFlow<Long> get() = assignmentRevisionFlow
    private val assignmentStorageMessageFlow = MutableStateFlow<String?>(null)
    val assignmentStorageMessage: StateFlow<String?> get() = assignmentStorageMessageFlow

    private val store by lazy {
        val inner = storeFactory()
        if (!inner.available) assignmentStorageMessageFlow.value = ASSIGNMENTS_UNAVAILABLE
        object : TransferMediaAssignmentStore by inner {
            override fun get(key: MediaTransferKey) = synchronized(assignmentLock) { inner.get(key) }
            override fun all() = synchronized(assignmentLock) { inner.all() }
            override fun put(a: TransferMediaAssignment) = synchronized(assignmentLock) {
                inner.put(a); assignmentRevisionFlow.update { it + 1 }
            }
            override fun putAll(list: Collection<TransferMediaAssignment>) = synchronized(assignmentLock) {
                inner.putAll(list); assignmentRevisionFlow.update { it + 1 }
            }
            override fun remove(key: MediaTransferKey) = synchronized(assignmentLock) {
                inner.remove(key); assignmentRevisionFlow.update { it + 1 }
            }
            override fun clear() = synchronized(assignmentLock) {
                inner.clear(); assignmentRevisionFlow.update { it + 1 }
            }
        }
    }

    private fun persistAssignment(
        state: MutableStateFlow<TransferMediaUiState>?,
        write: () -> Unit
    ): Boolean = try {
        write()
        assignmentStorageMessageFlow.value = null
        true
    } catch (failure: MediaAssignmentStorageException) {
        assignmentStorageMessageFlow.value = failure.message
        state?.update { it.copy(busy = false, message = failure.message) }
        false
    }

    /** One transfer's confirmed (non-adult) identity, or null. Call off the main thread. */
    fun confirmedMatch(key: MediaTransferKey): MediaCandidate? =
        store.get(key)?.displayMatch?.takeIf { it.kind != MediaKind.ADULT }

    /** Editor-only fallback. No file read, provider request or new assignment. */
    internal fun collectionHint(key: MediaTransferKey, originalName: String): MediaRecognition? {
        if (originalName.length !in 1..2048 || originalName.any { it.isISOControl() } ||
            automationStore.isExcluded(key)) return null
        val previous = store.get(key)
        if (previous?.displayMatch != null || previous?.categoryOverride != null ||
            previous?.state == MediaAssignmentState.CATEGORY_ART_BY_USER) return null
        return (fileEvidenceCache.get(key, originalName) ?: MediaRecognizer.recognize(originalName))
            .takeUnless { it.isSensitive }
    }

    /** Screen projections are shared while observed and released with the last reader. */
    internal val confirmedAssignmentView by lazy { observeProjection(assignmentRevision, read = ::confirmedAssignments) }
    internal val chosenKindView by lazy { observeProjection(assignmentRevision, read = ::chosenKinds) }
    internal val searchTitleView by lazy { observeProjection(assignmentRevision, read = ::searchableTitles) }
    internal val fileKindView by lazy { observeProjection(fileEvidenceRevision, Dispatchers.Default, ::fileInformedKinds) }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> observeProjection(
        revisions: StateFlow<Long>,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        read: () -> Map<MediaTransferKey, T>
    ): StateFlow<Map<MediaTransferKey, T>> = revisions.mapLatest {
        try {
            withContext(dispatcher) { read() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            emptyMap()
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), emptyMap())

    /** Exact-transfer confirmed, non-adult identities for naming consumers. Call off the main thread. */
    fun confirmedAssignments(): Map<MediaTransferKey, TransferMediaAssignment> = store.all()
        .filter { a -> a.displayMatch?.let { it.kind != MediaKind.ADULT } == true }.associateBy { it.key }

    /**
     * The category each transfer is shown as, where the person chose one or a match confirmed it
     * (category choice first, as in [TransferMediaUiState.displayKind]). Call off the main thread.
     */
    fun chosenKinds(): Map<MediaTransferKey, MediaKind> = store.all().mapNotNull { a ->
        (a.categoryOverride ?: a.displayMatch?.kind)?.let { a.key to it }
    }.toMap()

    /**
     * Confirmed (automatic or user-chosen) match titles, alternative titles, series, creators and credited people for list search, keyed by exact transfer.
     * Local only; suggestions, category choices and adult content never become searchable text.
     * Call off the main thread.
     */
    fun searchableTitles(): Map<MediaTransferKey, String> = store.all().mapNotNull { a ->
        val m = a.displayMatch ?: return@mapNotNull null
        if (m.kind == MediaKind.ADULT) return@mapNotNull null
        // Alternative and original titles and named creators of the confirmed identity find it too
        // ("Shingeki no Kyojin", "Stephen King"); bounded so search text stays small.
        // Provider-identified people (cast, writers, authors, artists) and the film/game series find it as well.
        // Search confirmed coordinates even when the on-disk name is opaque. Never infer episode 1
        // from a season or copy coordinates from the recognizer into a provider match.
        val coordinates = buildList {
            m.year?.takeIf { it in 1000..9999 }?.let { add(it.toString()) }
            if (m.kind == MediaKind.TV_SEASON || m.kind == MediaKind.TV_EPISODE) {
                val season = m.season?.takeIf { it in 0..9999 } ?: return@buildList
                val s = "S" + season.toString().padStart(2, '0')
                add(s)
                if (m.kind != MediaKind.TV_EPISODE) return@buildList
                val episode = m.episode?.takeIf { it in 0..99999 } ?: return@buildList
                val e = episode.toString().padStart(2, '0')
                add("${s}E$e")
                add("E$e")
                add("${season}x$e")
            }
        }
        a.key to (listOfNotNull(m.title, m.episodeTitle, m.originalTitle, m.franchise?.name) + coordinates + m.aliases.take(4) +
            m.creators.take(3).takeUnless { m.kind.isTv }.orEmpty() + // a TV "creator" is the network
            m.creatorRefs.take(MAX_CREATOR_REFS).map { it.name } +
            m.genres.take(5)) // provider-stated genres classify: "documentary", "jazz", "horror"
            .map { it.trim().take(120) }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.joinToString(" ")
    }.toMap()
    private val states = object : LinkedHashMap<MediaTransferKey, MutableStateFlow<TransferMediaUiState>>(64, 0.75f, true) {
        // Each state may reference a ~0.6 MB bitmap: keep only recently observed rows (visible + margin).
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MediaTransferKey, MutableStateFlow<TransferMediaUiState>>): Boolean {
            val evict = size > MAX_STATES
            if (evict) { inputs.remove(eldest.key); observationAuthorization.remove(eldest.key) }
            return evict
        }
    }
    private val inputs = HashMap<MediaTransferKey, MediaRecognitionInput>()
    private val embedded = HashMap<MediaTransferKey, io.github.gamesbyian.chunks.media.inspection.EmbeddedMediaTags>()

    /** File-informed recognitions by exact key + original name, shared by rows, Details and inventory. */
    private val fileEvidenceCache = object {
        val inner = MediaFileEvidenceCache()
        fun get(key: MediaTransferKey, name: String) = inner.get(key, name)
        fun put(key: MediaTransferKey, name: String, recognition: MediaRecognition) {
            if (inner.put(key, name, recognition)) fileEvidenceRevisionFlow.update { it + 1 }
        }
        fun clear() { inner.clear(); fileEvidenceRevisionFlow.update { it + 1 } }
    }
    private val fileEvidenceRevisionFlow = MutableStateFlow(0L)
    /** Increments when a transfer's file-informed recognition changes; type browsing re-reads [fileInformedKinds]. */
    val fileEvidenceRevision: StateFlow<Long> get() = fileEvidenceRevisionFlow

    /** Kinds recognized with a transfer's own file list, keyed with the original name they were made for. */
    fun fileInformedKinds(): Map<MediaTransferKey, Pair<String, MediaKind>> = fileEvidenceCache.inner.kinds()

    private fun recognizeWithEvidence(key: MediaTransferKey, input: MediaRecognitionInput): MediaRecognition {
        // A name-only observer (list row, offscreen inventory) must not discard file
        // composition another authorized observer or the engine already supplied.
        val base = (if (input.files.isEmpty()) fileEvidenceCache.get(key, input.name) else null)
            ?: MediaRecognizer.recognize(input)
        return embedded[key]?.let { MediaRecognizer.withEmbeddedTags(base, it) } ?: base
    }

    /**
     * Background lanes only. Reads the exact key's local file list once per process when the
     * key is currently authorized. Returns true when new file evidence was recorded.
     */
    private fun resolveFileEvidence(key: MediaTransferKey, name: String, authorized: () -> Boolean): Boolean {
        if (fileEvidenceCache.get(key, name) != null || !authorized()) return false
        val files = try { fileEvidence.files(key) } catch (_: Exception) { null } ?: return false
        // Authority may have ended during the read (lock, logout, removal): record nothing.
        if (!authorized()) return false
        fileEvidenceCache.put(key, name, MediaRecognizer.recognize(name, files))
        return true
    }

    /** Upgrade an observed name-only state once file evidence is known; never downgrades. */
    private fun applyFileEvidence(key: MediaTransferKey, f: MutableStateFlow<TransferMediaUiState>) {
        val input = synchronized(this) { inputs[key] } ?: return
        if (input.files.isNotEmpty()) return
        resolveFileEvidence(key, input.name, authorization(key))
        val upgraded = recognizeWithEvidence(key, input)
        f.update { cur -> if (cur.recognition.raw == input.name && cur.recognition != upgraded)
            cur.copy(recognition = upgraded) else cur }
    }

    fun providerInfos() = service.providerInfos()

    /** Pure, synchronous and cheap: safe to call during composition via remember. */
    fun recognize(name: String, files: List<MediaFileHint> = emptyList()) = MediaRecognizer.recognize(name, files)

    @Synchronized
    fun observe(key: MediaTransferKey, name: String, files: List<MediaFileHint> = emptyList(),
                isAuthorized: () -> Boolean = { true }): StateFlow<TransferMediaUiState> {
        observationAuthorization.computeIfAbsent(key) { java.util.concurrent.CopyOnWriteArraySet() }.add(isAuthorized)
        val prior = inputs[key]
        // A list row observes by name only while Details may supply the local file list for
        // the same exact job. The weaker observer must not erase the stronger evidence.
        val input = if (files.isEmpty() && prior != null && prior.name == name && prior.files.isNotEmpty()) prior
            else MediaRecognitionInput(name, files)
        if (files.isNotEmpty()) fileEvidenceCache.put(key, name, MediaRecognizer.recognize(input))
        val existing = states[key]
        if (existing != null && inputs[key] == input) return existing
        inputs[key] = input
        val flow = existing ?: MutableStateFlow(TransferMediaUiState(key, recognizeWithEvidence(key, input), embeddedTags = embedded[key]))
            .also { states[key] = it }
        if (existing != null) flow.update { it.copy(recognition = recognizeWithEvidence(key, input)) }
        scope.launch(lookupDispatcher) {
            refreshPresentationOnly()
            applyFileEvidence(key, flow)
            val enabled = store.available && !automationStore.isExcluded(key)
            val a = store.get(key) ?: if (enabled && localRulesAllowed()) applyRuleIfAny(key, flow.value.recognition) else null
            flow.update { it.copy(assignment = store.get(key), automaticLookupEnabled = enabled,
                automaticMessage = ASSIGNMENTS_UNAVAILABLE.takeUnless { store.available } ?: artworkGapReason(a ?: it.assignment) ?:
                    if ((a ?: it.assignment)?.displayMatch != null) null else automaticPauseReason(enabled, it.recognition.kind)) }
            if (a?.artMatch != null || a?.userArtwork != null) loadArtwork(key)
            if (automaticDue(key, a, flow.value.recognition)) maybeAutomatic(key)
        }
        return flow
    }

    private fun flow(key: MediaTransferKey) = synchronized(this) { states[key] }

    private fun isObserved(key: MediaTransferKey): Boolean =
        observationAuthorization[key]?.any { it() } == true

    private fun authorization(key: MediaTransferKey): () -> Boolean = { isObserved(key) }

    private inner class ProviderRevision {
        val configuration = providerConfigurationRevision.get()
        private val data = mediaDataGeneration.get()

        fun dataCurrent() = mediaDataGeneration.get() == data
        fun current() = dataCurrent() && providerConfigurationRevision.get() == configuration
    }

    private suspend fun providerRequest(
        revision: ProviderRevision = ProviderRevision(), allowed: () -> Boolean
    ): () -> Boolean {
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        return { job?.isActive != false && revision.current() && allowed() }
    }

    private suspend fun metadataRequest(key: MediaTransferKey): () -> Boolean =
        providerRequest { isObserved(key) && settings().onlineLookupConsent }

    fun stopObserving(key: MediaTransferKey, isAuthorized: () -> Boolean) {
        observationAuthorization[key]?.remove(isAuthorized)
    }

    /** Call off main; persistence is separate from assignment/cache cleanup and manual corrections. */
    fun prepareForAdd(key: io.github.gamesbyian.chunks.model.UnifiedTransferKey,
                      allowAutomaticLookup: Boolean): Boolean =
        // The default permits eligibility; it never withdraws an existing
        // explicit exclusion or grants global provider consent. Persist an
        // opt-out before any engine admission can expose the job to discovery.
        allowAutomaticLookup || setAutomaticLookupEnabled(MediaTransferKey.of(key), false)

    /** Called only for a verified public v1 definition after proving the target absent.
     * An opt-out may survive an uncertain Add. Never propagate a positive lookup grant. */
    internal fun prepareLateCopy(hash: String, destination: String): Boolean =
        prepareJobCopy(hash, io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL.value, destination)

    /** Transfer only a negative lookup preference, after a fresh target absence check. */
    internal fun prepareJobCopy(hash: String, origin: String, destination: String): Boolean {
        if (!hash.matches(Regex("[a-f0-9]{40}"))) return false
        return keepLookupExclusion(MediaTransferKey.of(io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(
            io.github.gamesbyian.chunks.model.EnvironmentId(origin), hash)),
            MediaTransferKey.of(io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(
                io.github.gamesbyian.chunks.model.EnvironmentId(destination), hash)))
    }

    /** The same opt-out carry for a v2 or hybrid job, keyed by its complete identity on both clients. */
    internal fun prepareJobCopy(identity: io.github.gamesbyian.chunks.model.TorrentIdentity, origin: String,
                                destination: String): Boolean =
        keepLookupExclusion(MediaTransferKey.of(io.github.gamesbyian.chunks.model.UnifiedTransferKey.verified(
            io.github.gamesbyian.chunks.model.EnvironmentId(origin), identity)),
            MediaTransferKey.of(io.github.gamesbyian.chunks.model.UnifiedTransferKey.verified(
                io.github.gamesbyian.chunks.model.EnvironmentId(destination), identity)))

    private fun keepLookupExclusion(source: MediaTransferKey, target: MediaTransferKey): Boolean {
        if (source == target) return false
        if (!automationStore.isExcluded(source)) return true
        return setAutomaticLookupEnabled(target, false) && automationStore.isExcluded(target)
    }

    internal enum class CarriedArt { IMPORT, CATEGORY, MATCH, MATCH_WITH_IMPORT, ALREADY_SET, NONE, UNCONFIRMED }

    /** Copy offline presentation and a deliberately chosen identity, never a provider URL or lookup consent.
     * Imported images have reference-counted cleanup through releaseIfUnreferenced. */
    internal suspend fun carryJobArt(hash: String, origin: String, destination: String,
                                     current: () -> Boolean): CarriedArt = kotlinx.coroutines.withContext(lookupDispatcher) {
        carryOnLookupThread(hash, origin, destination, current)
    }

    private fun carryOnLookupThread(hash: String, origin: String, destination: String, current: () -> Boolean): CarriedArt {
        // [hash] is a v1 hash, or the complete stored identity of a v2 or hybrid job.
        fun restore(id: String) = runCatching { io.github.gamesbyian.chunks.model.UnifiedTransferKey.restore(
            io.github.gamesbyian.chunks.model.EnvironmentId(id), hash) }.getOrNull()?.takeIf { it.storedIdentity() == hash }
        if (!current() || origin == destination || restore(origin) == null) return CarriedArt.UNCONFIRMED
        fun key(id: String) = MediaTransferKey.of(requireNotNull(restore(id)))
        val source = key(origin)
        val target = key(destination)
        if (!store.available) return CarriedArt.UNCONFIRMED
        val existing = store.get(source) ?: return CarriedArt.NONE
        val imported = existing.userArtwork?.takeIf { it.provider == LOCAL_PROVIDER &&
            existing.state == MediaAssignmentState.CHOSEN_BY_USER }
        val category = existing.categoryOverride?.takeIf { existing.state == MediaAssignmentState.CATEGORY_ART_BY_USER }
        // A manual tile on an automatic result did not approve that identity. Do not
        // inherit links or image URLs that could be fetched later by the destination.
        val chosen = existing.match?.takeIf {
            existing.state == MediaAssignmentState.CHOSEN_BY_USER &&
                existing.stateBeforeImage != MediaAssignmentState.AUTOMATIC && it.kind != MediaKind.ADULT &&
                it.ref.externalId.matches(Regex("[A-Za-z0-9._:-]{1,128}"))
        }?.let {
            MediaCandidate(it.ref, it.kind, it.title, it.year, it.originalTitle, season = it.season,
                episode = it.episode, episodeTitle = it.episodeTitle, attribution = it.attribution.copy(pageUrl = null))
        }
        if (imported == null && category == null && chosen == null) return CarriedArt.NONE
        val cached = imported?.let { artwork.verifiedImport(it) ?: return CarriedArt.UNCONFIRMED }
        val targetFlow = flow(target)
        val copied = synchronized(assignmentLock) {
            if (store.get(target) != null || targetFlow?.value?.assignment != null) return CarriedArt.ALREADY_SET
            if (store.get(source) != existing || store.all().size >= 5000 || !current()) return CarriedArt.UNCONFIRMED
            val safe = TransferMediaAssignment(target, existing.state, userArtwork = imported,
                categoryOverride = category, squareCrop = existing.squareCrop, updatedAtMs = clock(),
                match = chosen, lastMessage = chosen?.let { tr("media.transfer_media_controller.chosen_identification_carried_with_the_job",
                    "Chosen identification carried with the job") })
            if (!persistAssignment(targetFlow) { store.put(safe) }) return CarriedArt.UNCONFIRMED
            if (store.get(target) != safe || !current()) return CarriedArt.UNCONFIRMED
            safe
        }
        if (targetFlow != null && current()) {
            targetFlow.update { state ->
                if (state.assignment == null && current() && store.get(target) == copied)
                    state.copy(assignment = copied, artwork = null, artworkSource = null, poster = null, banner = null)
                else state
            }
            if (cached != null && current()) {
                targetFlow.update {
                    if (current() && it.assignment == copied && settings().showArtwork && it.displayKind != MediaKind.ADULT)
                        it.copy(artwork = cached.bitmap, artworkSource = cached.source)
                    else it
                }
            }
        }
        return when {
            copied.match != null && copied.userArtwork != null -> CarriedArt.MATCH_WITH_IMPORT
            copied.match != null -> CarriedArt.MATCH
            copied.userArtwork != null -> CarriedArt.IMPORT
            else -> CarriedArt.CATEGORY
        }
    }

    /** Call off main; persistence is separate from assignment/cache cleanup and manual corrections. */
    fun setAutomaticLookupEnabled(key: MediaTransferKey, enabled: Boolean): Boolean = try {
        synchronized(assignmentLock) { automationStore.setExcluded(key, !enabled) }
        flow(key)?.update { it.copy(automaticLookupEnabled = enabled) }
        if (enabled) refreshAutomatic(key)
        true
    } catch (_: Exception) {
        flow(key)?.update { it.copy(automaticLookupEnabled = false,
            message = tr("media.transfer_media_controller.could_not_save_the_automatic_lookup_preference",
                "Could not save the automatic lookup preference. Background lookup is paused.")) }
        false
    }

    /**
     * A host that has ALREADY read an exact job's file list under its current authority (e.g. a
     * remote Details file listing) may share it as local classification evidence. Never issue a
     * new engine/RPC read just to call this. Paths stay on the device; the next authorized
     * inventory pass or observer refresh uses the improved recognition. Call off the main thread.
     */
    fun offerFileEvidence(key: MediaTransferKey, originalName: String, files: List<MediaFileHint>) {
        if (files.isEmpty()) return
        val recognized = MediaRecognizer.recognize(originalName, files)
        // Details re-reads a job's files on each list refresh: unchanged evidence changes nothing.
        if (fileEvidenceCache.get(key, originalName) == recognized) return
        fileEvidenceCache.put(key, originalName, recognized)
        val f = flow(key) ?: return
        val input = synchronized(this) { inputs[key] }
        if (input != null && input.name == originalName && input.files.isEmpty()) {
            val upgraded = recognizeWithEvidence(key, input)
            f.update { cur -> if (cur.recognition.raw == originalName && cur.recognition != upgraded)
                cur.copy(recognition = upgraded) else cur }
            refreshAutomatic(key)
        }
    }

    /** A committed visible observer can re-check eligibility without rescanning cached hidden rows. */
    fun refreshAutomatic(key: MediaTransferKey) {
        scope.launch(lookupDispatcher) {
            val f = flow(key) ?: return@launch
            applyFileEvidence(key, f)
            val enabled = store.available && !automationStore.isExcluded(key)
            val a = store.get(key) ?: if (enabled && localRulesAllowed()) applyRuleIfAny(key, f.value.recognition) else null
            f.update { it.copy(assignment = store.get(key), automaticLookupEnabled = enabled,
                automaticMessage = ASSIGNMENTS_UNAVAILABLE.takeUnless { store.available } ?: artworkGapReason(a ?: it.assignment) ?:
                    if ((a ?: it.assignment)?.displayMatch != null) null else automaticPauseReason(enabled, it.recognition.kind)) }
            if (a?.artMatch != null || a?.userArtwork != null) loadArtwork(key)
            if (automaticDue(key, a, f.value.recognition)) maybeAutomatic(key)
        }
    }

    /** Stable fingerprint of what an automatic lookup would send; null when nothing may be sent. */
    private fun queryFingerprint(r: MediaRecognition): String? =
        (MediaQuerySanitizer.fromRecognition(r) as? MediaQueryDecision.Allowed)?.query?.let { q ->
            listOf(q.kind.name, q.title, q.year, q.season, q.episode, q.creator, q.issue, q.animeHint, MediaQuerySanitizer.movieAlternative(q)?.title).joinToString("\u0000")
        }

    /**
     * Local evidence that arrives after a lookup (magnet metadata, a Details file list, embedded
     * tags) can change what would be asked. One automatic retry of an unresolved result is then
     * due; an unchanged query keeps the normal TTL/provider-revision schedule.
     */
    private fun evidenceChangedQuery(key: MediaTransferKey, recognition: MediaRecognition?): Boolean {
        val previous = synchronized(lastAutomaticQuery) { lastAutomaticQuery[key] } ?: return false
        val current = recognition?.let(::queryFingerprint) ?: return false
        return current != previous
    }

    private fun automaticDue(key: MediaTransferKey, assignment: TransferMediaAssignment?,
                             recognition: MediaRecognition? = null): Boolean {
        if (!store.available) return false
        if (assignment == null) return true
        val now = clock()
        val stale = now >= assignment.updatedAtMs &&
            now - assignment.updatedAtMs >= MediaEnrichmentService.NOT_FOUND_TTL_MS
        val previousRevision = lastProviderAttemptRevision[key]
        // This is the first inventory pass for this key in this process. A configured
        // provider may have been added while Chunks was closed; the old saved
        // assignment cannot encode that in-memory configuration revision.
        // Per-provider query-cache receipts still prevent premature HTTP retries.
        val firstPassAfterRestart = previousRevision == null
        val providerChanged = providerConfigurationRevision.get() > (previousRevision ?: 0L)
        if (assignment.state == MediaAssignmentState.COULDNT_IDENTIFY &&
            assignment.lastStatus == MediaLookupStatus.NOT_FOUND)
            return stale || firstPassAfterRestart || providerChanged || evidenceChangedQuery(key, recognition)
        // An ambiguous filename cannot be verified by its existing suggestions, but
        // a newly enabled provider can break a tie. Retry once per provider revision
        // and once on cold startup, with service query-cache TTLs guarding HTTP.
        // Ordinary inventory notifications must not repeatedly search the same ambiguity.
        // Images the person picked while it is only suggested are theirs: no recheck may replace them.
        if (assignment.state == MediaAssignmentState.SUGGESTED)
            return assignment.userArtwork == null && assignment.userBannerUrl == null && assignment.userPosterUrl == null &&
                (firstPassAfterRestart || providerChanged || evidenceChangedQuery(key, recognition))
        val match = assignment.match ?: return false
        if (assignment.state != MediaAssignmentState.AUTOMATIC ||
            assignment.userArtwork != null || match.artwork.isNotEmpty()) return false
        // The 72-hour negative-title TTL must not delay a confirmed work whose
        // alternate poster provider failed temporarily. Foreground inventory
        // heartbeat checks every 30 minutes; successful and negative provider
        // receipts still have their own independent HTTP cache TTLs.
        val anchor = maxOf(assignment.updatedAtMs, artlessFailureRetryAt[key] ?: assignment.updatedAtMs)
        val posterRetryDue = now >= anchor && now - anchor >= ARTLESS_POSTER_RETRY_MS
        return (posterRetryDue || firstPassAfterRestart || providerChanged) &&
            service.hasConfiguredArtworkProvider(match.kind, settings())
    }

    /** Verified identity can coexist with missing artwork: disclose the gap without inventing a poster. */
    private fun artworkGapReason(a: TransferMediaAssignment?): String? {
        val match = a?.displayMatch ?: return null
        if (a.userArtwork != null || match.artwork.isNotEmpty()) return null
        val s = settings()
        return when {
            !s.onlineLookupConsent -> tr("media.transfer_media_controller.identified_fetching_artwork_requires_online_lookup_conse",
                "Identified; fetching artwork requires online lookup consent")
            !s.automaticLookup -> tr("media.transfer_media_controller.identified_automatic_artwork_lookup_is_switched_off",
                "Identified; automatic artwork lookup is switched off")
            !s.showArtwork -> tr("media.transfer_media_controller.identified_artwork_display_is_off_in_options",
                "Identified; artwork display is off in Options")
            !s.downloadArtwork -> tr("media.transfer_media_controller.identified_artwork_download_is_off_in_options",
                "Identified; artwork download is off in Options")
            !network().online -> tr("media.transfer_media_controller.identified_artwork_retrieval_is_paused_while_offline",
                "Identified; artwork retrieval is paused while offline")
            network().powerSaver -> tr("media.transfer_media_controller.identified_artwork_retrieval_is_paused_in_power",
                "Identified; artwork retrieval is paused in power saver mode")
            network().metered && !s.artworkOnMeteredNetwork -> tr("media.transfer_media_controller.identified_artwork_retrieval_is_paused_on_a",
                "Identified; artwork retrieval is paused on a metered network")
            // Mobile-data image permission never authorizes a new automatic metadata search.
            // An artless verified work must still wait for unmetered provider discovery.
            network().metered && service.hasConfiguredArtworkProvider(match.kind, s) ->
                tr("media.transfer_media_controller.identified_searching_providers_for_a_poster_waits",
                    "Identified; searching providers for a poster waits for an unmetered connection")
            !service.hasConfiguredArtworkProvider(match.kind, s) ->
                tr("media.transfer_media_controller.identified_no_artwork_provider_is_configured_for",
                    "Identified; no artwork provider is configured for this media")
            else -> tr("media.transfer_media_controller.identified_no_verified_poster_or_cover_was",
                "Identified; no verified poster or cover was returned")
        }
    }

    /** Safe status for an unresolved title. Never stores or displays a raw query or path. */
    private fun automaticPauseReason(enabledForTransfer: Boolean, kind: MediaKind? = null): String? {
        val s = settings()
        val net = network()
        return when {
            !enabledForTransfer -> tr("media.transfer_media_controller.automatic_identification_excluded_for_this_transfer",
                "Automatic identification excluded for this transfer")
            !s.automaticLookup -> tr("media.transfer_media_controller.automatic_identification_switched_off_in_options",
                "Automatic identification switched off in Options")
            kind != null && !s.automaticFor(kind) -> tr("media.transfer_media_controller.automatic_identification_switched_off_for_this_category",
                "Automatic identification switched off for this category in Options")
            !s.showArtwork || !s.downloadArtwork -> tr("media.transfer_media_controller.automatic_artwork_collection_switched_off_in_options",
                "Automatic artwork collection switched off in Options")
            !s.onlineLookupConsent -> tr("media.transfer_media_controller.online_identification_needs_your_consent_in_options",
                "Online identification needs your consent in Options")
            !net.online -> tr("media.transfer_media_controller.offline_artwork_lookup_will_resume_with_a",
                "Offline; artwork lookup will resume with a connection")
            net.powerSaver -> tr("media.transfer_media_controller.artwork_lookup_paused_while_power_saver_is",
                "Artwork lookup paused while power saver is on")
            net.metered -> tr("media.transfer_media_controller.artwork_lookup_paused_on_a_metered_network",
                "Artwork lookup paused on a metered network")
            else -> null
        }
    }

    private fun automaticAllowed(key: MediaTransferKey, kind: MediaKind, authorized: () -> Boolean): Boolean {
        if (!authorized()) return false
        val policy = settings()
        return policy.onlineLookupConsent && policy.automaticLookup && policy.showArtwork && policy.downloadArtwork &&
            policy.automaticFor(kind) && !automationStore.isExcluded(key)
    }

    /** Local saved rules need global automation/collection enabled, but never provider consent. */
    private fun localRulesAllowed(): Boolean =
        settings().let { it.automaticLookup && it.showArtwork && it.downloadArtwork }

    /** Retry missing poster sources after credential change; user overrides remain protected. */
    fun onProviderConfigurationChanged() {
        providerConfigurationRevision.incrementAndGet()
        onSettingsChanged()
        synchronized(this) { states.keys.toList() }.forEach(::refreshAutomatic)
    }

    private fun maybeAutomatic(key: MediaTransferKey) {
        val authorized = authorization(key)
        // Preference reads stay on the background lane, before queue admission/provider dispatch.
        scope.launch(backgroundDispatcher) {
            val recognition = flow(key)?.value?.recognition ?: return@launch
            try { enrichAutomatic(key, recognition, authorized) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { /* A later authorized refresh uses the provider retry policy. */ }
        }
    }

    private suspend fun enrichAutomatic(key: MediaTransferKey, recognition: MediaRecognition, authorized: () -> Boolean) {
        val revision = ProviderRevision()
        val providerRevision = revision.configuration
        val permitted = providerRequest(revision) {
            automaticAllowed(key, recognition.kind, authorized)
        }
        if (!permitted()) return
        if (!synchronized(this) { pendingAutomatic.add(key) }) return
        // Listed only when a lookup is due, so an ordinary list check reports nothing.
        val piece = if (automaticDue(key, store.get(key), recognition)) activityLog.begin(key, MediaActivityStep.QUEUED) else null
        try {
            automaticSlots.acquire()
            try {
                if (!permitted()) return
                val previous = store.get(key)
                if (!automaticDue(key, previous, recognition)) {
                    // Offscreen, already verified transfers may be missing the processed
                    // derivative after cache eviction or a previous failed image request.
                    // Re-fetch only absent images; no metadata query or user-choice mutation.
                    val matched = previous?.takeIf {
                        (it.state == MediaAssignmentState.AUTOMATIC || it.state == MediaAssignmentState.SUGGESTED) &&
                            it.userArtwork == null
                    }?.artMatch
                    if (matched != null && matched.artwork.isNotEmpty() &&
                        recognition.kind != MediaKind.ADULT) {
                        val s = settings()
                        val net = network()
                        if (s.showArtwork && s.downloadArtwork && !net.powerSaver &&
                            net.online && (!net.metered || s.artworkOnMeteredNetwork)) {
                            kotlinx.coroutines.withContext(artworkDispatcher) {
                                if (permitted() && !artwork.hasCachedSquare(matched.artwork, matched.kind.preferredArtworkRole)) {
                                    fetchReported(key, matched.artwork, matched.kind.preferredArtworkRole,
                                        service.providerInfos().map { it.id }) { permitted() && artworkNetworkAllowed(key) { true } }
                                }
                            }
                        }
                    }
                    return
                }
                flow(key)?.update { cur ->
                    if (cur.assignment == previous && cur.match == null)
                        cur.copy(automaticMessage = tr("media.transfer_media_controller.looking_up_artwork_and_metadata",
                            "Looking up artwork and metadata")) else cur
                }
                // Offscreen inventory and composed rows use the same saved-rule precedence.
                val inherited = applyRuleIfAny(key, recognition, previous, permitted)
                if (inherited != null) {
                    flow(key)?.update { cur -> if (store.get(key) == inherited) cur.copy(assignment = inherited) else cur }
                    piece?.outcome = MediaActivityStep.FOUND
                    if (flow(key) != null) loadArtwork(key)
                    return
                }
                val preferences = settings()
                piece?.step(MediaActivityStep.IDENTIFYING)
                val outcome = service.lookup(recognition, preferences, network(),
                    MediaLookupOrigin.CONSENTED_BACKGROUND_ENRICHMENT, requestAllowed = permitted)
                piece?.outcome = activityOutcome(outcome)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (outcome.status == MediaLookupStatus.NOT_FOUND || outcome.status == MediaLookupStatus.NEEDS_REVIEW)
                    queryFingerprint(recognition)?.let { synchronized(lastAutomaticQuery) { lastAutomaticQuery[key] = it } }
                // A user edit, exclusion, withdrawn consent or closed privacy scope wins over HTTP.
                if (!permitted() || store.get(key) != previous) return
                // A failed poster-completion lookup must not loop on every
                // unchanged inventory refresh once its original assignment is old.
                // OFFLINE / blocked requests deliberately do not consume this
                // retry window, allowing immediate recovery when gates reopen.
                if (previous?.state == MediaAssignmentState.AUTOMATIC &&
                    previous.userArtwork == null && previous.match?.artwork?.isEmpty() == true &&
                    outcome.status in setOf(MediaLookupStatus.ERROR_RETRYABLE, MediaLookupStatus.PROVIDER_COOLDOWN)) {
                    artlessFailureRetryAt[key] = clock()
                    lastProviderAttemptRevision[key] = providerRevision
                }
                // A previously verified work without cover art is a poster-completion request.
                // Never replace its verified provider identity with a superficially similar work.
                val missingArt = previous?.takeIf {
                    it.state == MediaAssignmentState.AUTOMATIC && it.userArtwork == null &&
                        it.match != null && it.match.artwork.isEmpty()
                }
                if (missingArt != null) {
                    if (outcome.status !in setOf(MediaLookupStatus.MATCHED, MediaLookupStatus.NEEDS_REVIEW,
                            MediaLookupStatus.NOT_FOUND)) return
                    val original = missingArt.match!!
                    val proposed = outcome.match
                    // The same stable provider record may originally have no release
                    // year (e.g. an undated TV series) and gain its own poster later.
                    // Cross-provider artwork still requires BOTH known matching years;
                    // even an exact provider ID cannot override contradictory years.
                    val exactProviderRecord = proposed?.ref == original.ref &&
                        (original.year == null || proposed.year == null || original.year == proposed.year)
                    val sameKnownYear = original.year != null && original.year == proposed?.year
                    val sameWork = proposed != null && original.kind.compatibleWith(proposed.kind) &&
                        (exactProviderRecord || sameKnownYear) &&
                        MediaText.similarity(original.title, proposed.title) >= MediaCandidateMatcher.CONFIDENT_TITLE_SIMILARITY
                    val verifiedArt = proposed?.artwork?.takeIf { sameWork && it.isNotEmpty() }
                    val updated = missingArt.copy(
                        match = if (verifiedArt != null) original.copy(artwork = verifiedArt) else original,
                        lastStatus = outcome.status, attempts = outcome.attempts,
                        lastMessage = if (verifiedArt != null) tr("media.transfer_media_controller.artwork_found_for_the_verified_identity",
                            "Artwork found for the verified identity")
                            else tr("media.transfer_media_controller.identified_but_no_verified_matching_artwork_available",
                                "Identified, but no verified matching artwork available"),
                        updatedAtMs = clock())
                    if (!replaceIfUnchanged(key, previous, updated, permitted)) return
                    lastProviderAttemptRevision[key] = providerConfigurationRevision.get()
                    flow(key)?.update { cur -> if (store.get(key) == updated)
                        cur.copy(assignment = updated,
                            automaticMessage = if (verifiedArt == null) updated.lastMessage else null) else cur }
                    if (verifiedArt != null) {
                        // A retained StateFlow is not a live row/Details lease.
                        // Use the inventory witness below after that row leaves.
                        if (flow(key) != null && isObserved(key)) loadArtwork(key)
                        else if (permitted() && preferences.showArtwork && preferences.downloadArtwork) {
                            val net = network()
                            if (net.online && (!net.metered || preferences.artworkOnMeteredNetwork)) {
                                kotlinx.coroutines.withContext(artworkDispatcher) {
                                    if (permitted()) fetchReported(key, verifiedArt, original.kind.preferredArtworkRole,
                                        service.providerInfos().map { it.id }) { permitted() && artworkNetworkAllowed(key) { true } }
                                }
                            }
                        }
                    }
                    return
                }
                val state = when (outcome.status) {
                    MediaLookupStatus.MATCHED -> MediaAssignmentState.AUTOMATIC
                    MediaLookupStatus.NEEDS_REVIEW -> MediaAssignmentState.SUGGESTED
                    MediaLookupStatus.NOT_FOUND -> MediaAssignmentState.COULDNT_IDENTIFY
                    else -> {
                        // A missing/disabled provider needs no repeated per-inventory
                        // retry until configuration changes; offline remains retryable.
                        if (outcome.status == MediaLookupStatus.NO_PROVIDER && previous != null)
                            lastProviderAttemptRevision[key] = providerConfigurationRevision.get()
                        flow(key)?.update { cur ->
                            if (cur.assignment == previous && cur.match == null)
                                cur.copy(automaticMessage = outcome.message) else cur
                        }
                        return
                    }
                }
                // An entirely cached negative recheck is not a new finding.
                // Leave the persisted assignment and original retry anchor
                // untouched; updating it, even only for status, can postpone
                // a legitimate automatic retry after the provider TTL.
                if (previous?.state == MediaAssignmentState.COULDNT_IDENTIFY &&
                    outcome.status == MediaLookupStatus.NOT_FOUND &&
                    outcome.attempts.all { it.fromCache }) {
                    lastProviderAttemptRevision[key] = providerConfigurationRevision.get()
                    return
                }
                val found = TransferMediaAssignment(key, state,
                    // A probable record stays a suggestion; it only lends its artwork.
                    match = outcome.match ?: outcome.probable,
                    suggestions = outcome.alternates, lastStatus = outcome.status,
                    lastMessage = outcome.message, attempts = outcome.attempts,
                    // Cached negative evidence is not a fresh provider search; retain
                    // the original expiry anchor instead of postponing retries.
                    updatedAtMs = if (previous?.state == MediaAssignmentState.COULDNT_IDENTIFY &&
                        outcome.status == MediaLookupStatus.NOT_FOUND &&
                        // No provider attempts also means no new network evidence.
                        // Keep the original negative-cache expiry anchor.
                        outcome.attempts.all { it.fromCache })
                        previous.updatedAtMs else clock())
                val assignment = found.displayMatch?.let { MediaGroupImageRule.best(ruleStore.groupImages(), it) }
                    ?.let { withUserImage(key, found, it.image, tr("common.your_image_for", "Your image for {groupLabel}", it.group.label)) } ?: found
                if (!replaceIfUnchanged(key, previous, assignment, permitted)) return
                lastProviderAttemptRevision[key] = providerConfigurationRevision.get()
                flow(key)?.update { cur ->
                    if (store.get(key) == assignment) cur.copy(assignment = assignment, busy = false,
                        automaticMessage = artworkGapReason(assignment) ?: if (assignment.displayMatch != null) null else outcome.message) else cur
                }
                val match = assignment.artMatch ?: return
                // A retained StateFlow is not a live row/Details lease. After
                // that observer leaves, use the inventory's own witness below.
                if (flow(key) != null && isObserved(key)) loadArtwork(key)
                else if (permitted() && preferences.showArtwork && preferences.downloadArtwork && recognition.kind != MediaKind.ADULT) {
                    val net = network()
                    if (net.online && (!net.metered || preferences.artworkOnMeteredNetwork)) {
                        kotlinx.coroutines.withContext(artworkDispatcher) {
                            if (permitted()) fetchReported(key, match.artwork, match.kind.preferredArtworkRole,
                                service.providerInfos().map { it.id }) { permitted() && artworkNetworkAllowed(key) { true } }
                        }
                    }
                }
            } finally { automaticSlots.release() }
        } finally {
            synchronized(this) { pendingAutomatic.remove(key) }
            piece?.end()
        }
    }

    private fun activityOutcome(result: MediaLookupResult): MediaActivityStep = when (result.status) {
        MediaLookupStatus.MATCHED, MediaLookupStatus.NEEDS_REVIEW ->
            if ((result.match ?: result.probable)?.artwork?.isNotEmpty() == true) MediaActivityStep.FOUND else MediaActivityStep.UNAVAILABLE
        MediaLookupStatus.NOT_FOUND, MediaLookupStatus.REFUSED -> MediaActivityStep.UNAVAILABLE
        MediaLookupStatus.ERROR_RETRYABLE -> MediaActivityStep.FAILED
        else -> MediaActivityStep.DEFERRED
    }

    /** Loads the best image, and reports it as activity only from the moment the network is really needed. */
    private fun fetchReported(key: MediaTransferKey, candidates: List<ArtworkCandidate>, role: ArtworkRole, order: List<String>,
                              allowed: () -> Boolean): ArtworkLoadResult {
        val fetch = ReportedFetch(key, allowed)
        try { return artwork.load(candidates, role, true, order, fetch::permitted).also(fetch::settle) }
        finally { fetch.end() }
    }

    private inner class ReportedFetch(private val key: MediaTransferKey, private val allowed: () -> Boolean) {
        private var piece: MediaActivityLog.Piece? = null
        fun permitted(): Boolean = allowed().also { if (it && piece == null) piece = activityLog.begin(key, MediaActivityStep.RETRIEVING) }
        fun settle(result: ArtworkLoadResult?) {
            piece?.outcome = if (result is ArtworkLoadResult.Loaded) MediaActivityStep.FOUND
                else if (allowed()) MediaActivityStep.FAILED else MediaActivityStep.DEFERRED
        }
        fun end() { piece?.end() }
    }

    /** Compare and commit under the same lock as every deliberate edit and exclusion change. */
    private fun replaceIfUnchanged(key: MediaTransferKey, expected: TransferMediaAssignment?,
                                   next: TransferMediaAssignment, allowed: () -> Boolean): Boolean =
        flow(key).let { state ->
            synchronized(assignmentLock) {
                allowed() && store.get(key) == expected && persistAssignment(state) { store.put(next) }
            }
        }

    /** Consume the session's unique rows. Cancellation ends authorization, including between HTTP requests. */
    internal suspend fun enrichInventory(entries: Collection<Pair<MediaTransferKey, String>>,
                                isAuthorized: (MediaTransferKey) -> Boolean = { true }) {
        kotlinx.coroutines.withContext(backgroundDispatcher) {
            for ((key, name) in entries) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!store.available) return@withContext
                if (!isAuthorized(key)) continue
                // Offscreen jobs need the same local evidence as rendered rows/Details:
                // a folder-named multi-file torrent is classified by its file composition.
                resolveFileEvidence(key, name) { isAuthorized(key) }
                val observed = synchronized(this@TransferMediaController) { inputs[key] }?.takeIf { it.name == name }
                val recognition = recognizeWithEvidence(key, observed ?: MediaRecognitionInput(name))
                if (observed != null && observed.files.isEmpty()) flow(key)?.update { cur ->
                    if (cur.recognition.raw == name && cur.recognition != recognition) cur.copy(recognition = recognition) else cur
                }
                // A rule the user explicitly saved is local identity data, not an online
                // lookup. Apply it to a newly arrived offscreen job even before provider
                // consent, just as observe() does for a rendered row.
                if (localRulesAllowed() && store.get(key) == null && !automationStore.isExcluded(key))
                    applyRuleIfAny(key, recognition, authorized = { isAuthorized(key) })
                try { enrichAutomatic(key, recognition) { isAuthorized(key) } }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { /* Retry through the provider cache/backoff on a later inventory. */ }
            }
        }
    }

    /** Explicit user request: "Look up online". */
    fun lookup(key: MediaTransferKey) {
        flow(key)?.update { it.copy(busy = true, message = null) }
        scope.launch(lookupDispatcher) { runLookup(key, MediaLookupOrigin.USER_REQUEST) }
    }

    private suspend fun runLookup(key: MediaTransferKey, origin: MediaLookupOrigin) {
        val f = flow(key) ?: return
        if (!store.available) {
            f.update { it.copy(busy = false, message = ASSIGNMENTS_UNAVAILABLE) }
            return
        }
        val recognition = f.value.recognition
        val existing = store.get(key)
        // A user choice always wins over automatic results; never overwrite it from a lookup.
        if (existing?.state == MediaAssignmentState.CHOSEN_BY_USER || existing?.state == MediaAssignmentState.CATEGORY_ART_BY_USER) {
            f.update { it.copy(busy = false, assignment = existing,
                message = if (origin == MediaLookupOrigin.USER_REQUEST) tr("media.transfer_media_controller.your_choice_is_kept_use_reset_to",
                    "Your choice is kept. Use Reset to automatic to look up again, or search below.") else it.message) }
            return
        }
        val allowed = metadataRequest(key)
        val piece = activityLog.begin(key, MediaActivityStep.IDENTIFYING)
        val result = try {
            val lookedUp = try {
                service.lookup(recognition, settings(), network(), origin, requestAllowed = allowed)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                MediaLookupResult(MediaLookupStatus.ERROR_RETRYABLE, message = tr("common.lookup_failed_try_again",
                    "Lookup failed; try again"))
            }
            lookedUp.also { piece.outcome = activityOutcome(it) }
        } finally { piece.end() }
        val persist = when (result.status) {
            MediaLookupStatus.MATCHED, MediaLookupStatus.NEEDS_REVIEW, MediaLookupStatus.NOT_FOUND -> true
            else -> false
        }
        val assignment = TransferMediaAssignment(key,
            state = when (result.status) {
                MediaLookupStatus.MATCHED -> MediaAssignmentState.AUTOMATIC
                MediaLookupStatus.NEEDS_REVIEW -> MediaAssignmentState.SUGGESTED
                MediaLookupStatus.NOT_FOUND, MediaLookupStatus.REFUSED -> MediaAssignmentState.COULDNT_IDENTIFY
                else -> existing?.state ?: MediaAssignmentState.NOT_LOOKED_UP
            },
            match = result.match ?: result.probable ?: existing?.match?.takeIf { !persist },
            suggestions = result.alternates, lastStatus = result.status, lastMessage = result.message,
            attempts = result.attempts, updatedAtMs = clock()).keepingImagesOf(existing)
        if (persist && !replaceIfUnchanged(key, existing, assignment, allowed)) {
            f.update { it.copy(busy = false, assignment = store.get(key) ?: it.assignment) }
            return
        }
        // Background attempts that were simply not allowed leave no trace in the UI.
        val quiet = origin == MediaLookupOrigin.CONSENTED_BACKGROUND_ENRICHMENT && !persist
        f.update { it.copy(busy = false, assignment = if (persist) store.get(key) else it.assignment ?: if (quiet) null else assignment,
            message = if (quiet) it.message else result.message) }
        if (assignment.artMatch != null) loadArtwork(key, explicitRequest = origin == MediaLookupOrigin.USER_REQUEST)
    }

    /** A new lookup may change the identification, never the images a person picked before it. */
    private fun TransferMediaAssignment.keepingImagesOf(before: TransferMediaAssignment?): TransferMediaAssignment {
        if (before == null || (before.userArtwork == null && before.userPosterUrl == null && before.userBannerUrl == null)) return this
        val now = match ?: return before.copy(lastStatus = lastStatus, lastMessage = lastMessage, attempts = attempts, updatedAtMs = updatedAtMs)
        // Picked provider images are found through the match, so they move to the new one.
        val picked = before.match?.artwork.orEmpty().filter { (it.url == before.userPosterUrl || it.url == before.userBannerUrl) &&
            now.artwork.none { a -> a.url == it.url && a.role == it.role } }
        return copy(match = now.copy(artwork = now.artwork + picked), userArtwork = before.userArtwork, stateBeforeImage = before.stateBeforeImage,
            userPosterUrl = before.userPosterUrl, userBannerUrl = before.userBannerUrl, posterFocus = before.posterFocus,
            bannerFocus = before.bannerFocus, squareCrop = before.squareCrop)
    }

    /** Manual search with user-typed text (still sanitized). Results are offered, never auto-applied. */
    fun search(key: MediaTransferKey, kind: MediaKind, text: String, year: Int? = null, season: Int? = null,
               episode: Int? = null, creator: String? = null) {
        val f = flow(key) ?: return
        f.update { it.copy(busy = true, message = null) }
        scope.launch(lookupDispatcher) {
            val q = when (val d = MediaQuerySanitizer.manual(kind, text, year, season, episode, creator)) {
                is MediaQueryDecision.Refused -> { f.update { it.copy(busy = false, message = d.reason, searchResults = emptyList()) }; return@launch }
                is MediaQueryDecision.Allowed -> d.query
            }
            val permitted = metadataRequest(key)
            val r = try { service.lookup(q, settings(), network(), MediaLookupOrigin.USER_REQUEST, requestAllowed = permitted) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { MediaLookupResult(MediaLookupStatus.ERROR_RETRYABLE, message = tr("media.transfer_media_controller.search_failed_try_again",
                    "Search failed; try again")) }
            if (!permitted()) {
                f.update { it.copy(busy = false, searchResults = null) }
                return@launch
            }
            val results = listOfNotNull(r.match) + r.alternates
            f.update { it.copy(busy = false, searchResults = results, message = if (results.isEmpty()) r.message else null) }
        }
    }

    /** User confirms a candidate (suggestion, alternate or search result). */
    fun choose(key: MediaTransferKey, candidate: MediaCandidate) {
        val f = flow(key) ?: return
        scope.launch(lookupDispatcher) {
            val prev = store.get(key)
            val sameMatch = prev?.match?.ref == candidate.ref
            val a = TransferMediaAssignment(key, MediaAssignmentState.CHOSEN_BY_USER, candidate,
                suggestions = (listOfNotNull(prev?.match) + (prev?.suggestions ?: emptyList())).filter { it.ref != candidate.ref },
                userArtwork = prev?.userArtwork, userPosterUrl = prev?.userPosterUrl?.takeIf { sameMatch },
                userBannerUrl = prev?.userBannerUrl?.takeIf { sameMatch },
                posterFocus = prev?.posterFocus?.takeIf { sameMatch },
                bannerFocus = prev?.bannerFocus?.takeIf { sameMatch },
                lastStatus = prev?.lastStatus, lastMessage = tr("common.chosen_by_you", "Chosen by you"), attempts = prev?.attempts ?: emptyList(), updatedAtMs = clock())
            if (!persistAssignment(f) { store.put(a) }) return@launch
            beginUndo(key, prev)
            prev?.takeIf { !sameMatch }?.let { releaseChosenArt(it); releaseDetailImages(it) }
            commitUndo(key, a)
            f.update { it.copy(assignment = a, searchResults = null, artwork = null, artworkSource = null, poster = null, banner = null, message = null) }
            completeChoice(key, a)
            loadArtwork(key, pin = true)
        }
    }

    /**
     * A chosen search result or alternate gets the details an automatic match would have had (this
     * transfer's season/episode, cast and writing credits) from its own provider. Only typed numbers
     * and the provider's id leave the device. Lands only if nothing changed meanwhile.
     */
    private suspend fun completeChoice(key: MediaTransferKey, chosen: TransferMediaAssignment) {
        val c = chosen.match ?: return
        if (c.creatorRefs.isNotEmpty() || c.season != null || c.episodeTitle != null || c.kind == MediaKind.ADULT) return
        val rec = flow(key)?.value?.recognition
        val q = MediaLookupQuery.create(c.kind, c.title, c.year, rec?.season, rec?.episode, null, null, manual = true)
        val allowed = metadataRequest(key)
        val refined = try { service.complete(c, q, settings(), network(), allowed) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { c }
        if (refined == c) return
        val next = chosen.copy(match = refined)
        if (!replaceIfUnchanged(key, chosen, next, allowed)) return
        synchronized(undoLock) { undoEntries[key]?.takeIf { it.after == chosen }?.after = next }
        flow(key)?.update { if (it.assignment == chosen) it.copy(assignment = next) else it }
    }

    /**
     * The user asked to refresh the current match's details (credits, series, IDs, episode facts) from its
     * own provider. Identity, images already chosen and the match's state are kept; only provider facts are
     * added or updated. Returns true when anything changed, false when the provider answered with nothing new,
     * and null when it was not asked or did not answer (offline, paused, refused), so the action stays available.
     */
    suspend fun refreshDetails(key: MediaTransferKey): Boolean? = kotlinx.coroutines.withContext(lookupDispatcher) {
        val before = store.get(key) ?: return@withContext null
        val c = before.displayMatch?.takeIf { it.kind != MediaKind.ADULT } ?: return@withContext null
        val rec = flow(key)?.value?.recognition
        val q = MediaLookupQuery.create(c.kind, c.title, c.year, c.season ?: rec?.season, c.episode ?: rec?.episode, null, null, manual = true)
        val allowed = metadataRequest(key)
        val result = try { service.refreshDetails(c, q, settings(), network(), allowed) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        if (result == null || !result.answered) return@withContext null
        val refined = result.value
        // Same record only; images keep their order and flags, without duplicates.
        val merged = refined.takeIf { it.ref == c.ref }?.copy(artwork = (c.artwork + refined.artwork).distinctBy { it.url },
            title = c.title, year = c.year) ?: return@withContext false
        if (merged == c) return@withContext false
        val next = before.copy(match = merged)
        if (!replaceIfUnchanged(key, before, next, allowed)) return@withContext null
        synchronized(undoLock) { undoEntries[key]?.takeIf { it.after == before }?.after = next }
        flow(key)?.update { if (it.assignment == before) it.copy(assignment = next) else it }
        true
    }

    /** Whether "Refresh details" can be offered: a non-adult match whose provider adds details on refresh. */
    fun canRefreshDetails(key: MediaTransferKey): Boolean {
        val cur = flow(key)?.value ?: return false
        val m = cur.assignment?.displayMatch ?: return false
        return settings().onlineLookupConsent && cur.displayKind != MediaKind.ADULT && service.refreshes(m, settings(), m.season ?: cur.recognition.season)
    }

    /** Whether "Find more images" can be offered for this transfer's current match. */
    fun canFindMoreImages(key: MediaTransferKey): Boolean {
        val cur = flow(key)?.value ?: return false
        val match = cur.assignment?.displayMatch ?: return false
        val s = settings()
        return s.onlineLookupConsent && s.showArtwork && cur.displayKind != MediaKind.ADULT &&
            match.artwork.none { it.gallery } && service.offersMoreArtwork(match, s)
    }

    /**
     * The user asked for more images of the current match: one request to its own provider. New images
     * join the match as gallery images, which the poster, banner and tile galleries offer but automatic
     * selection never prefers, so nothing on screen changes until the user picks one. Returns how many
     * images were added (zero when the provider answered with none new), or null when it was not asked or
     * did not answer, or the match changed meanwhile.
     */
    suspend fun findMoreImages(key: MediaTransferKey): Int? = kotlinx.coroutines.withContext(lookupDispatcher) {
        val before = store.get(key) ?: return@withContext null
        val match = before.displayMatch ?: return@withContext null
        if (!canFindMoreImages(key)) return@withContext null
        val allowed = metadataRequest(key)
        val known = match.artwork.map { it.url }.toSet()
        val result = service.moreArtwork(match, settings(), network(), allowed)
        if (!result.answered) return@withContext null
        val found = result.value.filter { it.url !in known }
        if (found.isEmpty()) return@withContext 0
        val next = before.copy(match = match.copy(artwork = match.artwork + found))
        if (!replaceIfUnchanged(key, before, next, allowed)) return@withContext null
        synchronized(undoLock) { undoEntries[key]?.takeIf { it.after == before }?.after = next }
        flow(key)?.update { if (it.assignment == before) it.copy(assignment = next) else it }
        found.size
    }

    /** A transfer that could share the user's choice, shown in a preview before anything is applied. */
    data class RelatedCandidate(val key: MediaTransferKey, val originalName: String, val season: Int?, val episode: Int?)

    /**
     * Preview for "Apply to related transfers": currently observed transfers whose *recognized* title
     * (comparison form) and media family equal this one's, excluding ones the user already decided.
     * A preview only; nothing changes until [applyChoiceTo] is called with the user's selection.
     */
    @Synchronized
    fun relatedForChoice(key: MediaTransferKey): List<RelatedCandidate> = sameNamed(key).filterNot(::userDecided)
        .map { RelatedCandidate(it.key, it.recognition.raw, it.recognition.season, it.recognition.episode) }
        .sortedWith(compareBy({ it.season ?: -1 }, { it.episode ?: -1 }, { it.originalName }))

    /** Same-named transfers the user already decided themselves: shown as a count, never changed by Apply to related. */
    @Synchronized
    fun relatedKeptCount(key: MediaTransferKey): Int = sameNamed(key).count(::userDecided)

    private fun userDecided(s: TransferMediaUiState) =
        s.state == MediaAssignmentState.CHOSEN_BY_USER || s.state == MediaAssignmentState.CATEGORY_ART_BY_USER ||
            s.assignment?.let { it.squareCrop != null || it.userPosterUrl != null || it.userBannerUrl != null || it.userArtwork != null } == true

    /**
     * Another client/account's transfer is related only while it is currently shown to the user, so a
     * locked or hidden profile's names are never previewed or changed from here.
     */
    private fun sameAccount(a: MediaTransferKey, b: MediaTransferKey) =
        a.value.substringBefore('|', "").let { it.isNotEmpty() && it == b.value.substringBefore('|', "") } || isObserved(a)

    private fun sameNamed(key: MediaTransferKey): List<TransferMediaUiState> {
        val source = states[key]?.value ?: return emptyList()
        val title = source.recognition.title?.let { MediaText.withoutArticle(MediaText.normalize(it)) } ?: return emptyList()
        if (source.recognition.kind == MediaKind.ADULT) return emptyList()
        return states.values.map { it.value }.filter { s ->
            s.key != key && sameAccount(s.key, key) && s.recognition.kind != MediaKind.ADULT &&
                s.recognition.kind.compatibleWith(source.recognition.kind) && s.recognition.kind != MediaKind.UNKNOWN &&
                s.recognition.title?.let { MediaText.withoutArticle(MediaText.normalize(it)) } == title &&
                (source.recognition.year == null || s.recognition.year == null || s.recognition.year == source.recognition.year)
        }
    }

    /**
     * Apply the source transfer's chosen match to the user-confirmed [targets]. TV episodes get the
     * series identity plus their own recognized season/episode (no per-episode network calls); the
     * artwork is the shared series/album/work art. Presentation only, reversible per transfer.
     */
    fun applyChoiceTo(source: MediaTransferKey, targets: Collection<MediaTransferKey>, includeImages: Boolean = false,
                      reviewed: List<RelatedCandidate> = relatedForChoice(source),
                      choice: TransferMediaAssignment? = flow(source)?.value?.assignment,
                      current: () -> Boolean = { true }) {
        if (choice == null || !current()) return
        val selected = reviewed.filter { it.key in targets }.associateBy { it.key }
        if (selected.isEmpty()) return
        scope.launch(lookupDispatcher) {
            if (!current()) return@launch
            // Only a match the user actually chose spreads; an automatic match under a user image does not.
            val sourceFlow = flow(source)
            val sourceAssignment = store.get(source)?.takeIf { it == choice && it.state == MediaAssignmentState.CHOSEN_BY_USER &&
                it.stateBeforeImage != MediaAssignmentState.AUTOMATIC } ?: return@launch
            val chosen = sourceAssignment.match ?: return@launch
            // Chosen poster/banner roles and the tile crop travel only by explicit choice, and an image
            // only where that exact image is valid for the target.
            val posterUrl = sourceAssignment.userPosterUrl?.takeIf { includeImages }
            val bannerUrl = sourceAssignment.userBannerUrl?.takeIf { includeImages }
            val squareCrop = sourceAssignment.squareCrop?.takeIf { includeImages }
            // An episode's wide images may be that episode's own still, so they never spread.
            val series = chosen.copy(episodeTitle = null, overview = if (chosen.kind == MediaKind.TV_EPISODE) null else chosen.overview,
                artwork = chosen.artwork.filter { it.role != ArtworkRole.BANNER || chosen.kind != MediaKind.TV_EPISODE },
                creatorRefs = showLevelCreators(chosen))
            val batch = mutableListOf<Pair<MutableStateFlow<TransferMediaUiState>, TransferMediaAssignment>>()
            val prior = mutableMapOf<MediaTransferKey, TransferMediaAssignment?>()
            val fresh = relatedForChoice(source).associateBy { it.key }
            for ((t, shown) in selected) {
                if (fresh[t] != shown || !current()) continue
                val f = flow(t) ?: continue
                val prev = store.get(t)
                if (userDecided(f.value.copy(assignment = prev))) continue
                val r = f.value.recognition
                val c = if (chosen.kind.isTv) series.copy(kind = if (r.episode != null) MediaKind.TV_EPISODE else if (r.season != null) MediaKind.TV_SEASON else MediaKind.TV_SERIES,
                    season = r.season, episode = r.episode,
                    // Season-specific posters only ever go to transfers of that same season.
                    artwork = series.artwork.filter { a -> a.season == null || a.season == r.season }) else series
                val poster = posterUrl?.takeIf { c.kind != MediaKind.ADULT }?.let { u -> posterCandidates(c).firstOrNull { it.url == u } }
                poster?.let { artwork.pin(it, ArtworkRole.POSTER) }
                val banner = bannerUrl?.takeIf { c.kind != MediaKind.ADULT }?.let { u -> bannerCandidates(c).firstOrNull { it.url == u } }
                banner?.let { artwork.pin(it, ArtworkRole.BANNER) }
                val a = TransferMediaAssignment(t, MediaAssignmentState.CHOSEN_BY_USER, c, lastMessage = tr("media.transfer_media_controller.applied_from_a_related_transfer",
                    "Applied from a related transfer"),
                    userPosterUrl = poster?.url, userBannerUrl = banner?.url, squareCrop = squareCrop, updatedAtMs = clock(),
                    posterFocus = sourceAssignment.posterFocus?.takeIf { poster != null },
                    bannerFocus = sourceAssignment.bannerFocus?.takeIf { banner != null })
                prior[t] = prev
                batch.add(f to a)
            }
            val eligible = relatedForChoice(source).associateBy { it.key }
            synchronized(assignmentLock) {
                if (batch.isEmpty() || store.get(source) != sourceAssignment || !current() ||
                    batch.any { (f, a) ->
                        eligible[a.key] != selected[a.key] || !sameAccount(a.key, source) ||
                            f.value.recognition.raw != selected[a.key]?.originalName ||
                            store.get(a.key) != prior[a.key]
                    }) return@launch
                if (!current()) return@launch
                if (!persistAssignment(sourceFlow) { store.putAll(batch.map { it.second }) }) return@launch
                for ((_, a) in batch) {
                    beginUndo(a.key, prior[a.key])
                    commitUndo(a.key, a)
                }
                synchronized(undoLock) { appliedBatches.remove(source); appliedBatches[source] = batch.map { it.second } }
            }
            for ((f, a) in batch) f.update {
                if (store.get(a.key) != a) it else it.copy(assignment = a, artwork = null, artworkSource = null, poster = null, banner = null)
            }
            // The store emitted before the UI and Undo bindings were ready.
            assignmentRevisionFlow.update { it + 1 }
            for ((_, a) in batch) if (current() && sameAccount(a.key, source)) loadArtwork(a.key, pin = true)
        }
    }

    /** Artists, authors and film series this transfer's confirmed match belongs to, once the user has set an image for it. */
    fun imageGroups(key: MediaTransferKey): List<MediaImageGroup> = flow(key)?.value?.assignment
        ?.takeIf { it.userArtwork != null }?.displayMatch?.let(MediaImageGroup::of).orEmpty()

    /** Shown transfers whose own confirmed match names [group]. Ones with an image choice of their own are only counted. */
    data class GroupPreview(val open: List<RelatedCandidate>, val kept: Int)

    @Synchronized
    fun groupPreview(key: MediaTransferKey, group: MediaImageGroup): GroupPreview {
        val image = states[key]?.value?.assignment?.userArtwork ?: return GroupPreview(emptyList(), 0)
        val members = states.values.map { it.value }.filter { s -> s.key != key && sameAccount(s.key, key) &&
            s.recognition.kind != MediaKind.ADULT && s.assignment?.userArtwork != image &&
            s.assignment?.displayMatch?.let(MediaImageGroup::of)?.any { it.ref.id == group.ref.id } == true }
        val (kept, open) = members.partition { s ->
            s.assignment?.let { it.userArtwork != null || it.userPosterUrl != null || it.userBannerUrl != null || it.squareCrop != null } == true
        }
        return GroupPreview(open.map { RelatedCandidate(it.key, it.recognition.raw, null, null) }.sortedBy { it.originalName }, kept.size)
    }

    /** Shows this transfer's own image on the confirmed [targets] of one [group]. Each keeps its own identity and can be undone. */
    fun applyImageToGroup(source: MediaTransferKey, group: MediaImageGroup, targets: Collection<MediaTransferKey>,
                          reviewed: GroupPreview = groupPreview(source, group),
                          choice: TransferMediaAssignment? = flow(source)?.value?.assignment, current: () -> Boolean = { true }) {
        val image = choice?.userArtwork ?: return
        val selected = reviewed.open.filter { it.key in targets }.associateBy { it.key }
        if (selected.isEmpty() || !current()) return
        scope.launch(lookupDispatcher) {
            val sourceFlow = flow(source)
            val fresh = groupPreview(source, group).open.associateBy { it.key }
            val batch = synchronized(assignmentLock) {
                if (!current() || store.get(source) != choice) return@launch
                val changed = selected.values.filter { fresh[it.key] == it && sameAccount(it.key, source) }.mapNotNull { row ->
                    val prev = store.get(row.key)?.takeIf { p -> p.userArtwork == null && p.userPosterUrl == null && p.userBannerUrl == null &&
                        p.squareCrop == null && p.displayMatch?.let(MediaImageGroup::of)?.any { it.ref.id == group.ref.id } == true }
                        ?: return@mapNotNull null
                    prev to withUserImage(row.key, prev, image, tr("media.transfer_media_controller.image_from_a_related_transfer",
                        "Image from a related transfer"))
                }
                if (changed.isEmpty()) return@launch
                if (!persistAssignment(sourceFlow) { store.putAll(changed.map { it.second }) }) return@launch
                for ((prev, next) in changed) { beginUndo(next.key, prev); commitUndo(next.key, next) }
                changed.map { it.second }.also { synchronized(undoLock) { appliedBatches.remove(source); appliedBatches[source] = it } }
            }
            if (image.provider != LOCAL_PROVIDER) artwork.pin(image, ArtworkRole.SQUARE)
            for (a in batch) flow(a.key)?.update {
                if (store.get(a.key) != a) it else it.copy(assignment = a, artwork = null, artworkSource = null, poster = null, banner = null)
            }
            assignmentRevisionFlow.update { it + 1 }
            for (a in batch) if (current() && sameAccount(a.key, source)) loadArtwork(a.key)
        }
    }

    /** Keeps this transfer's own image for transfers identified later as part of [group]. */
    fun saveGroupImage(source: MediaTransferKey, group: MediaImageGroup) {
        scope.launch(lookupDispatcher) {
            val a = store.get(source) ?: return@launch
            val image = a.userArtwork ?: return@launch
            if (a.displayMatch?.let(MediaImageGroup::of)?.any { it.ref.id == group.ref.id } != true) return@launch
            val before = ruleStore.groupImages()
            ruleStore.putGroupImage(MediaGroupImageRule(group, image, clock()))
            before.firstOrNull { it.group.ref.id == group.ref.id && it.image != image }?.let { releaseIfUnreferenced(it.image, except = null) }
            assignmentRevisionFlow.update { it + 1 }
        }
    }

    fun groupImages(): List<MediaGroupImageRule> = ruleStore.groupImages()
    /** Synchronous; call off the main thread. Images already shown on transfers stay. */
    fun removeGroupImageNow(groupId: String) {
        val rule = ruleStore.groupImages().firstOrNull { it.group.ref.id == groupId } ?: return
        ruleStore.removeGroupImage(groupId)
        releaseIfUnreferenced(rule.image, except = null)
        assignmentRevisionFlow.update { it + 1 }
    }

    /** Transfers of the latest Apply-to-related from [source] that still show exactly what it applied (memory only). */
    fun appliedUndoCount(source: MediaTransferKey): Int =
        (synchronized(undoLock) { appliedBatches[source] } ?: emptyList()).count { sameAccount(it.key, source) && stillApplied(it) }

    private fun stillApplied(a: TransferMediaAssignment) = flow(a.key)?.value?.assignment == a && canUndo(a.key)

    /** Undo the latest Apply-to-related from [source] on every target nothing has changed since. */
    fun undoApplied(source: MediaTransferKey, current: () -> Boolean = { true }) {
        val applied = synchronized(undoLock) { appliedBatches[source] } ?: return
        for (item in applied) {
            if (!current() || !sameAccount(item.key, source) || !stillApplied(item)) continue
            undoCurrent(item.key, item) {
                current() && sameAccount(item.key, source) && synchronized(undoLock) { appliedBatches[source] === applied }
            }
        }
    }

    /** A saved rule fills only transfers without any assignment; no network, reversible per transfer. */
    private fun applyRuleIfAny(key: MediaTransferKey, r: MediaRecognition,
                               expected: TransferMediaAssignment? = null,
                               authorized: () -> Boolean = authorization(key)): TransferMediaAssignment? {
        // Future-arrival rules never replace an already persisted provider assignment,
        // including a verified artless match being retried for a missing poster.
        if (expected != null) return null
        val rule = MediaAssignmentRule.best(ruleStore.all(), r) ?: return null
        val base = rule.candidate
        val c = if (base.kind.isTv) base.copy(kind = if (r.episode != null) MediaKind.TV_EPISODE else if (r.season != null) MediaKind.TV_SEASON else MediaKind.TV_SERIES,
            season = r.season, episode = r.episode, episodeTitle = null,
            artwork = base.artwork.filter { a -> a.season == null || a.season == r.season }) else base
        val poster = rule.posterUrl?.takeIf { c.kind != MediaKind.ADULT }?.let { u -> posterCandidates(c).firstOrNull { it.url == u } }
        poster?.let { artwork.pin(it, ArtworkRole.POSTER) }
        val banner = rule.bannerUrl?.takeIf { c.kind != MediaKind.ADULT }?.let { u -> bannerCandidates(c).firstOrNull { it.url == u } }
        banner?.let { artwork.pin(it, ArtworkRole.BANNER) }
        val a = TransferMediaAssignment(key, MediaAssignmentState.CHOSEN_BY_USER, c, lastMessage = tr("media.transfer_media_controller.applied_by_your_rule",
            "Applied by your rule"),
            userPosterUrl = poster?.url, userBannerUrl = banner?.url, squareCrop = rule.squareCrop, updatedAtMs = clock(),
            posterFocus = rule.posterFocus?.takeIf { poster != null },
            bannerFocus = rule.bannerFocus?.takeIf { banner != null })
        val allowed = { authorized() && !automationStore.isExcluded(key) }
        return if (replaceIfUnchanged(key, expected, a, allowed)) a else store.get(key)
    }

    /** Save "use this for future transfers with the same name" from a genuine user choice. */
    fun saveRuleFrom(source: MediaTransferKey, seasonOnly: Boolean = false) {
        val f = flow(source) ?: return
        scope.launch(lookupDispatcher) {
            val a = store.get(source)?.takeIf { it.state == MediaAssignmentState.CHOSEN_BY_USER && it.stateBeforeImage != MediaAssignmentState.AUTOMATIC } ?: return@launch
            val m = a.match ?: return@launch
            val r = f.value.recognition
            val title = r.title?.let { MediaText.withoutArticle(MediaText.normalize(it)) }?.takeIf { it.isNotEmpty() } ?: return@launch
            if (r.kind == MediaKind.ADULT || r.kind == MediaKind.UNKNOWN) return@launch
            val family = MediaAssignmentRule.familyOf(r.kind)
            // The selected provider's year identifies a specific movie. An
            // absent year or contradictory source year cannot seed a global
            // rule for unrelated remakes, though exact-job choice remains.
            if (family == "movie" &&
                (m.year == null || (r.year != null && r.year != m.year))) return@launch
            val ruleYear = if (family == "movie") m.year else r.year
            val season = r.season?.takeIf { seasonOnly && family == "tv" }
            if (seasonOnly && season == null) return@launch
            // An episode's wide images may be that episode's own still, so they never become a rule.
            val series = m.copy(episodeTitle = null, episode = null, creatorRefs = showLevelCreators(m),
                artwork = m.artwork.filter { (it.role != ArtworkRole.BANNER || m.kind != MediaKind.TV_EPISODE) &&
                    (it.season == null || (season != null && it.season == season)) })
            val poster = a.userPosterUrl?.takeIf { u -> series.artwork.any { it.role == ArtworkRole.POSTER && it.url == u } }
            val banner = a.userBannerUrl?.takeIf { u -> series.artwork.any { it.role == ArtworkRole.BANNER && it.url == u } }
            val id = "$family|$title|${ruleYear ?: ""}" + (season?.let { "|s$it" } ?: "")
            ruleStore.put(MediaAssignmentRule(id, title, family, ruleYear, series, clock(), season, poster, banner, a.squareCrop,
                a.posterFocus?.takeIf { poster != null }, a.bannerFocus?.takeIf { banner != null }))
        }
    }

    /** Episode-specific credits never travel to other episodes, seasons or future arrivals. */
    private fun showLevelCreators(m: MediaCandidate) =
        if (m.kind.isTv) m.creatorRefs.filterNot { it.id.startsWith("tvmaze:person:") || it.id.startsWith("tmdb:writer:") ||
            it.id.startsWith("tvmaze:director:") || it.id.startsWith("tmdb:director:") || it.id.startsWith("tmdb:composer:") }
        else m.creatorRefs

    fun rules(): List<MediaAssignmentRule> = ruleStore.all()
    fun removeRule(id: String) { scope.launch(lookupDispatcher) { ruleStore.remove(id) } }
    /** Synchronous removal for the settings list; call off the main thread. Existing transfer choices stay. */
    fun removeRuleNow(id: String) = ruleStore.remove(id)
    /** Composition-safe: answers only once the rule file was opened on the background dispatcher. */
    fun ruleFor(key: MediaTransferKey): MediaAssignmentRule? {
        if (!ruleStoreLazy.isInitialized()) return null
        return flow(key)?.value?.recognition?.let { r -> MediaAssignmentRule.best(ruleStore.all(), r) }
    }

    /** Title-free counts from the live store; call off the main thread. */
    fun diagnostics(): MediaDiagnostics = MediaDiagnostics.of(store.all())

    /** User prefers the bundled category tile (optionally a corrected category). */
    fun useCategoryArt(key: MediaTransferKey, kind: MediaKind? = null) {
        scope.launch(lookupDispatcher) { useCategoryArtNow(key, kind) }
    }

    private fun useCategoryArtNow(key: MediaTransferKey, kind: MediaKind?): Boolean {
        val f = flow(key) ?: return false
        val prev = store.get(key)
        val a = TransferMediaAssignment(key, MediaAssignmentState.CATEGORY_ART_BY_USER, prev?.match,
            prev?.suggestions ?: emptyList(), categoryOverride = kind ?: f.value.recognition.kind,
            stateBeforeImage = prev?.takeIf { it.match != null }?.let { it.stateBeforeImage ?: it.state }, updatedAtMs = clock())
        if (!persistAssignment(f) { store.put(a) }) return false
        beginUndo(key, prev)
        prev?.userArtwork?.let { releaseIfUnreferenced(it, except = key) }
        prev?.let { releaseChosenArt(it); releaseDetailImages(it) }
        commitUndo(key, a)
        f.update { it.copy(assignment = a, artwork = null, artworkSource = null, poster = null, banner = null, searchResults = null) }
        return true
    }

    /** Reset to automatic: forget this transfer's choice; cached provider data may be reused. */
    fun reset(key: MediaTransferKey) {
        val f = flow(key) ?: return
        scope.launch(lookupDispatcher) {
            val prev = store.get(key)
            if (!persistAssignment(f) { store.remove(key) }) return@launch
            beginUndo(key, prev)
            prev?.userArtwork?.let { releaseIfUnreferenced(it, except = key) }
            prev?.let { releaseChosenArt(it); releaseDetailImages(it) }
            commitUndo(key, null)
            f.update { it.copy(assignment = null, artwork = null, artworkSource = null, poster = null, banner = null, searchResults = null, message = null) }
        }
    }

    /**
     * Use an image the user picked on the device (bytes read by the host with a size bound). Works
     * with online lookup off. The processed copy lives in app storage; the source is never modified.
     */
    fun importUserImage(key: MediaTransferKey, bytes: ByteArray) {
        val f = flow(key) ?: return
        f.update { it.copy(busy = true, message = null) }
        scope.launch(lookupDispatcher) {
            if (!store.available) {
                f.update { it.copy(busy = false, message = ASSIGNMENTS_UNAVAILABLE) }
                return@launch
            }
            val (candidate, error) = runCatching { artwork.importLocal(bytes) }.getOrElse { null to tr("media.transfer_media_controller.image_could_not_be_used",
                "Image could not be used") }
            if (candidate == null) { f.update { it.copy(busy = false, message = error) }; return@launch }
            if (!applyImported(key, candidate)) releaseIfUnreferenced(candidate, except = null)
        }
    }

    private fun withUserImage(key: MediaTransferKey, previous: TransferMediaAssignment?, image: ArtworkCandidate, message: String,
                              keepSuggestion: Boolean = false): TransferMediaAssignment {
        // Built-in art only covered the identification; picking an image brings it back.
        val prev = previous?.takeIf { it.state == MediaAssignmentState.CATEGORY_ART_BY_USER && it.match != null }
            ?.let { it.copy(state = it.stateBeforeImage ?: MediaAssignmentState.SUGGESTED, stateBeforeImage = null, categoryOverride = null) } ?: previous
        // Picking a cover does not confirm which of several works this is.
        if (keepSuggestion && prev?.provisionalMatch != null)
            return prev.copy(userArtwork = image, updatedAtMs = clock())
        val keptMatch = prev?.state == MediaAssignmentState.AUTOMATIC || prev?.state == MediaAssignmentState.CHOSEN_BY_USER
        return (prev ?: TransferMediaAssignment(key, MediaAssignmentState.CHOSEN_BY_USER)).copy(
            state = MediaAssignmentState.CHOSEN_BY_USER, userArtwork = image, categoryOverride = null,
            stateBeforeImage = if (prev?.userArtwork != null) prev.stateBeforeImage else prev?.state?.takeIf { keptMatch },
            // Keep a still-confident match visible as metadata alongside the user's image.
            match = prev?.match?.takeIf { keptMatch }, lastMessage = message, updatedAtMs = clock())
    }

    private fun applyImported(key: MediaTransferKey, candidate: ArtworkCandidate, keepSuggestion: Boolean = false): Boolean {
        val f = flow(key) ?: return false
        val prev = store.get(key)
        val a = withUserImage(key, prev, candidate, tr("common.your_image", "Your image"), keepSuggestion)
        if (!persistAssignment(f) { store.put(a) }) return false
        beginUndo(key, prev)
        prev?.userArtwork?.takeIf { it != candidate }?.let { releaseIfUnreferenced(it, except = key) }
        if (candidate.provider != LOCAL_PROVIDER) artwork.pin(candidate, ArtworkRole.SQUARE)
        commitUndo(key, a)
        f.update { it.copy(assignment = a, busy = false, artwork = null, artworkSource = null, poster = null, banner = null) }
        loadArtwork(key)
        return true
    }

    /** Read artwork and tags from one completed local file on the inspection dispatcher. */
    fun inspectLocalEmbeddedMedia(
        key: MediaTransferKey,
        files: List<MediaFileHint>,
        open: (MediaFileHint) -> MediaByteSource?
    ) {
        val f = flow(key) ?: return
        scope.launch(lookupDispatcher) {
            val (file, format) = pickEmbeddedMediaFile(files) ?: return@launch
            ensureActive()
            val tags = mediaObservation { open(file)?.let(format::read) } ?: return@launch
            ensureActive()
            synchronized(this@TransferMediaController) { embedded[key] = tags }
            val input = synchronized(this@TransferMediaController) { inputs[key] } ?: return@launch
            f.update { it.copy(recognition = recognizeWithEvidence(key, input), embeddedTags = tags) }
        }
    }

    fun removeUserImage(key: MediaTransferKey) {
        val f = flow(key) ?: return
        scope.launch(lookupDispatcher) {
            val prev = store.get(key) ?: return@launch
            val image = prev.userArtwork ?: return@launch
            val restored = prev.stateBeforeImage ?: if (prev.match == null) MediaAssignmentState.NOT_LOOKED_UP else prev.state
            val a = prev.copy(userArtwork = null, stateBeforeImage = null, state = restored,
                match = prev.match.takeIf { restored == MediaAssignmentState.AUTOMATIC || restored == MediaAssignmentState.CHOSEN_BY_USER ||
                    restored == MediaAssignmentState.SUGGESTED },
                updatedAtMs = clock())
            val saved = a.takeIf { it.match != null || it.categoryOverride != null }
            if (!persistAssignment(f) { if (saved == null) store.remove(key) else store.put(saved) }) return@launch
            beginUndo(key, prev)
            releaseIfUnreferenced(image, except = key)
            commitUndo(key, a.takeIf { it.match != null || it.categoryOverride != null })
            f.update { it.copy(assignment = a.takeIf { it.match != null || it.categoryOverride != null }, artwork = null, artworkSource = null, poster = null, banner = null) }
            if (a.artMatch != null) loadArtwork(key)
        }
    }

    /** Unpin a user-chosen provider image unless another user choice still uses it. */
    private fun releaseChosenArt(prev: TransferMediaAssignment) {
        if (prev.state != MediaAssignmentState.CHOSEN_BY_USER || prev.stateBeforeImage == MediaAssignmentState.AUTOMATIC) return
        val m = prev.match ?: return
        if (m.artwork.isEmpty()) return
        // A title-only job copy is not a reference to any image. Cache keys use the
        // image URL, which may also belong to a different record for the same work.
        val retained = store.all().asSequence().filter { it.key != prev.key }.flatMap { other ->
            val chosen = other.match?.artwork.orEmpty().takeIf { other.state == MediaAssignmentState.CHOSEN_BY_USER &&
                other.stateBeforeImage != MediaAssignmentState.AUTOMATIC }.orEmpty()
            chosen.map { it.url } + listOfNotNull(other.userArtwork?.url, other.userPosterUrl, other.userBannerUrl)
        }.toSet() + ruleStore.groupImages().map { it.image.url }
        m.artwork.filterNot { it.url in retained }.forEach {
            artwork.unpin(it, ArtworkRole.SQUARE)
            if (m.kind.preferredArtworkRole != ArtworkRole.SQUARE) artwork.unpin(it, m.kind.preferredArtworkRole)
        }
    }

    private fun releaseDetailImages(prev: TransferMediaAssignment) { releasePoster(prev); releaseBanner(prev) }

    /** Unpin a chosen detail banner unless another transfer's choice still uses the same image. */
    private fun releaseBanner(prev: TransferMediaAssignment) {
        val url = prev.userBannerUrl ?: return
        val c = prev.match?.artwork?.firstOrNull { it.role == ArtworkRole.BANNER && it.url == url } ?: return
        if (store.all().none { it.key != prev.key && it.userBannerUrl == url }) artwork.unpin(c, ArtworkRole.BANNER)
    }

    /** Unpin a chosen detail poster unless another transfer's choice still uses the same image. */
    private fun releasePoster(prev: TransferMediaAssignment) {
        val url = prev.userPosterUrl ?: return
        val c = prev.match?.artwork?.firstOrNull { it.role == ArtworkRole.POSTER && it.url == url } ?: return
        if (store.all().none { it.key != prev.key && it.userPosterUrl == url }) artwork.unpin(c, ArtworkRole.POSTER)
    }

    /** Never delete an imported image another transfer still uses. */
    private fun releaseIfUnreferenced(image: ArtworkCandidate, except: MediaTransferKey?) {
        if (!store.available) return
        if (store.all().none { it.key != except && it.userArtwork == image } && ruleStore.groupImages().none { it.image == image }) {
            if (image.provider != LOCAL_PROVIDER) artwork.unpin(image, ArtworkRole.SQUARE)
            // An imported image an Undo could restore is kept until that Undo is no longer possible.
            else if (undoReferences(image)) synchronized(undoLock) { deferredImports.add(image) }
            else artwork.removeLocal(image)
        }
    }

    /** One-step Undo of the latest explicit artwork/identification change per transfer (in memory). */
    private class UndoEntry(val before: TransferMediaAssignment?) {
        var committed = false
        var after: TransferMediaAssignment? = null
    }
    private val undoLock = Any()
    private val undoEntries = object : LinkedHashMap<MediaTransferKey, UndoEntry>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MediaTransferKey, UndoEntry>) = size > MAX_UNDO
    }
    private val deferredImports = LinkedHashSet<ArtworkCandidate>()
    private val appliedBatches = object : LinkedHashMap<MediaTransferKey, List<TransferMediaAssignment>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MediaTransferKey, List<TransferMediaAssignment>>) = size > 8
    }

    private fun beginUndo(key: MediaTransferKey, before: TransferMediaAssignment?) {
        synchronized(undoLock) { undoEntries.remove(key); undoEntries[key] = UndoEntry(before) }
        purgeDeferredImports()
    }

    private fun commitUndo(key: MediaTransferKey, after: TransferMediaAssignment?) = synchronized(undoLock) {
        undoEntries[key]?.let { it.after = after; it.committed = true }
    }

    private fun undoReferences(image: ArtworkCandidate) = synchronized(undoLock) {
        undoEntries.values.any { it.before?.userArtwork == image || it.after?.userArtwork == image }
    }

    private fun purgeDeferredImports() {
        val candidates = synchronized(undoLock) { deferredImports.toList() }
        if (candidates.isEmpty() || !store.available) return
        val used = store.all().mapNotNullTo(HashSet()) { it.userArtwork } + ruleStore.groupImages().map { it.image }
        for (image in candidates) if (image !in used && !undoReferences(image)) {
            synchronized(undoLock) { deferredImports.remove(image) }
            artwork.removeLocal(image)
        }
    }

    /** Composition-safe (memory only): the shown assignment is exactly the result of the last explicit change. */
    fun canUndo(key: MediaTransferKey): Boolean {
        val shown = flow(key)?.value?.assignment
        return synchronized(undoLock) { undoEntries[key] }?.let { it.committed && it.after == shown } == true
    }

    /**
     * Restore this transfer's presentation to just before the last explicit change, if nothing has
     * changed it since. Images only the undone change used are released; restored choices are re-pinned.
     */
    fun undo(key: MediaTransferKey) = undoCurrent(key, null) { true }

    private fun undoCurrent(key: MediaTransferKey, expected: TransferMediaAssignment?, current: () -> Boolean) {
        val f = flow(key) ?: return
        scope.launch(lookupDispatcher) {
            val entry = synchronized(assignmentLock) {
                val reviewed = synchronized(undoLock) { undoEntries[key] }?.takeIf { it.committed } ?: return@launch
                if (expected != null && reviewed.after != expected) return@launch
                if (store.get(key) != reviewed.after || !current()) return@launch
                synchronized(undoLock) {
                    if (undoEntries[key] !== reviewed) return@launch
                }
                if (!persistAssignment(f) {
                    if (reviewed.before != null) store.put(reviewed.before) else store.remove(key)
                }) return@launch
                synchronized(undoLock) { if (undoEntries[key] === reviewed) undoEntries.remove(key) }
                reviewed
            }
            val before = entry.before
            val after = entry.after
            if (after != null) {
                after.userArtwork?.takeIf { it != before?.userArtwork }?.let { releaseIfUnreferenced(it, except = key) }
                if (after.userPosterUrl != before?.userPosterUrl) releasePoster(after)
                if (after.userBannerUrl != before?.userBannerUrl) releaseBanner(after)
                if (after.match?.ref != before?.match?.ref || before?.state != MediaAssignmentState.CHOSEN_BY_USER) releaseChosenArt(after)
            }
            if (before != null) {
                before.userArtwork?.takeIf { it.provider != LOCAL_PROVIDER }?.let { artwork.pin(it, ArtworkRole.SQUARE) }
                before.userPosterUrl?.let { u -> before.match?.artwork?.firstOrNull { it.role == ArtworkRole.POSTER && it.url == u } }
                    ?.let { artwork.pin(it, ArtworkRole.POSTER) }
                before.userBannerUrl?.let { u -> before.match?.artwork?.firstOrNull { it.role == ArtworkRole.BANNER && it.url == u } }
                    ?.let { artwork.pin(it, ArtworkRole.BANNER) }
            }
            purgeDeferredImports()
            f.update { if (store.get(key) != before) it else it.copy(assignment = before, artwork = null, artworkSource = null, poster = null, banner = null,
                searchResults = null, message = tr("media.transfer_media_controller.undone", "Undone")) }
            if (before != null && current() && store.get(key) == before) loadArtwork(key, pin = before.state == MediaAssignmentState.CHOSEN_BY_USER &&
                before.stateBeforeImage != MediaAssignmentState.AUTOMATIC && before.userArtwork == null)
        }
    }

    // One picker is on screen at a time. Opening another ends the earlier one.
    @Volatile private var openPicker: ArtworkPicker? = null

    /** The open picker for [key], or a new one that starts to fill at once. */
    @Synchronized
    fun openArtworkPicker(key: MediaTransferKey): ArtworkPicker {
        val work = flow(key)?.value?.artMatch
        openPicker?.let { open ->
            if (open.key == key && open.work?.ref == work?.ref && !open.closed) return open
            closeArtworkPicker(open)
        }
        val picker = ArtworkPicker(key, work)
        openPicker = picker
        picker.jobs += scope.launch(pickerDispatcher) {
            try { fillPicker(picker) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { picker.mutable.update { s -> s.copy(sources = s.sources.map {
                if (it.loading) it.copy(loading = false, problem = tr("common.didnt_answer", "didn't answer")) else it }) } }
        }
        return picker
    }

    /** Ends its reads and forgets images added to it that were not used. The transfer's artwork is unchanged. */
    fun closeArtworkPicker(picker: ArtworkPicker) {
        if (picker.closed) return
        picker.closed = true
        picker.jobs.forEach { it.cancel() }
        synchronized(this) { if (openPicker === picker) openPicker = null }
        if (picker.imported.isNotEmpty()) scope.launch(lookupDispatcher) {
            picker.imported.forEach { releaseIfUnreferenced(it, except = null) }
        }
    }

    private suspend fun fillPicker(picker: ArtworkPicker) = kotlinx.coroutines.coroutineScope {
        val shown = flow(picker.key)?.value ?: return@coroutineScope
        val s = settings()
        val current = providerRequest { !picker.closed && isObserved(picker.key) }
        val imagesAllowed = { current() && artworkNetworkAllowed(picker.key, explicitRequest = true) }
        val names = service.providerInfos().associate { it.id to it.displayName }
        val work = picker.work
        val kind = work?.kind ?: shown.recognition.kind
        if (shown.displayKind == MediaKind.ADULT || kind == MediaKind.ADULT) return@coroutineScope
        val query = if (work != null) MediaLookupQuery.create(work.kind, work.title, work.year, work.season, work.episode,
                work.creators.firstOrNull()?.takeUnless { work.kind.isTv }, null, manual = true)
            else (MediaQuerySanitizer.fromRecognition(shown.recognition) as? MediaQueryDecision.Allowed)?.query
        val sources = if (query == null) emptyList() else service.artworkSources(kind, s)
        val net = network()
        val limit = when {
            !s.showArtwork -> tr("media.transfer_media_controller.artwork_is_off_in_options_you_can",
                "Artwork is off in Options. You can still use your own image.")
            !s.onlineLookupConsent -> tr("media.transfer_media_controller.online_lookup_is_off_so_only_saved",
                "Online lookup is off, so only saved images are shown.")
            !s.downloadArtwork -> tr("media.transfer_media_controller.artwork_download_is_off_in_options_so",
                "Artwork download is off in Options, so only saved images are shown.")
            !net.online -> tr("media.transfer_media_controller.youre_offline_so_only_saved_images_are",
                "You're offline, so only saved images are shown.")
            net.metered && !s.artworkOnMeteredNetwork -> tr("media.transfer_media_controller.artwork_download_is_paused_on_mobile_data",
                "Artwork download is paused on mobile data, so only saved images are shown.")
            query == null -> tr("media.transfer_media_controller.this_name_gives_nothing_to_search_for",
                "This name gives nothing to search for. Use Identification to name it first.")
            sources.isEmpty() -> tr("media.transfer_media_controller.no_enabled_provider_has_artwork_for_this",
                "No enabled provider has artwork for this kind of transfer.")
            else -> null
        }
        picker.mutable.update { it.copy(limit = limit,
            sources = if (limit == null) sources.map { p -> ArtworkPickerSource(p.id, p.displayName) } else emptyList()) }
        if (!s.showArtwork) return@coroutineScope

        suspend fun show(c: ArtworkCandidate, record: MediaCandidate, network: Boolean) {
            // A wide image is kept with its record, so an unidentified transfer has nowhere to keep one.
            val wide = c.role == ArtworkRole.BANNER
            if ((wide && work == null) || c.season != null && c.season != (work ?: record).season || !picker.claim(c.url)) return
            // The list keeps posters under their own role, so a saved one shows without another download.
            val r = (if (wide) artwork.loadOne(c, ArtworkRole.BANNER, network, imagesAllowed)
                else artwork.loadOne(c, ArtworkRole.POSTER, false).takeIf { it is ArtworkLoadResult.Loaded }
                    ?: artwork.loadOne(c, ArtworkRole.SQUARE, network, imagesAllowed)) as? ArtworkLoadResult.Loaded ?: return
            if (!current()) return
            picker.add(ArtworkPickerImage(c, io.github.gamesbyian.chunks.media.artwork.ArtworkComposer.fit(r.bitmap, ArtworkPicker.THUMBNAIL_EDGE),
                wide, names[c.provider] ?: c.provider,
                workTitle = if (work == null) record.title + (record.year?.let { " ($it)" } ?: "") else null))
        }
        // What is already saved comes first and needs no connection.
        val known = if (work != null) listOf(work) else shown.assignment?.suggestions.orEmpty().take(6)
        for (record in known) for (candidate in record.artwork) {
            ensureActive()
            val cached = if (candidate.role == ArtworkRole.BANNER) {
                artwork.hasCachedArtwork(candidate, ArtworkRole.BANNER)
            } else {
                artwork.hasCachedArtwork(candidate, ArtworkRole.POSTER) ||
                    artwork.hasCachedArtwork(candidate, ArtworkRole.SQUARE)
            }
            if (cached) show(candidate, record, network = false)
        }
        if (limit != null || query == null) return@coroutineScope
        for (source in sources) launch {
            val found = service.artworkFrom(source.id, work, query, s, net, current)
            kotlinx.coroutines.coroutineScope {
                // Several at a time from each provider, in the order that it offers them.
                val next = java.util.concurrent.atomic.AtomicInteger()
                repeat(3) { launch {
                    while (true) {
                        ensureActive()
                        val offer = found.images.getOrNull(next.getAndIncrement()) ?: break
                        show(offer.image, offer.work, network = true)
                    }
                } }
            }
            picker.source(source.id, found.problem)
        }
    }

    /** Adds an image from the device, a link or the transfer's own files to [picker] and selects it. Not applied yet. */
    fun addToPicker(picker: ArtworkPicker, sourceName: String, read: suspend () -> Pair<ArtworkCandidate?, String?>) {
        if (picker.closed) return
        picker.mutable.update { it.copy(adding = true, message = null) }
        picker.jobs += scope.launch(lookupDispatcher) {
            var candidate: ArtworkCandidate? = null
            val problem = try { read().let { (image, error) -> candidate = image; error ?: tr("media.transfer_media_controller.image_could_not_be_used",
                "Image could not be used").takeIf { image == null } } }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { tr("media.transfer_media_controller.image_could_not_be_used", "Image could not be used") }
            candidate?.let { c ->
                picker.imported += c
                // Closed while it was read: nothing may keep the copy.
                if (picker.closed) releaseIfUnreferenced(c, except = null)
                else (artwork.loadOne(c, ArtworkRole.SQUARE, false) as? ArtworkLoadResult.Loaded)?.let {
                    picker.add(ArtworkPickerImage(c, it.bitmap, wide = false, sourceName = sourceName), choose = true)
                }
            }
            picker.mutable.update { it.copy(adding = false, message = problem) }
        }
    }

    fun addImageToPicker(picker: ArtworkPicker, sourceName: String, read: suspend () -> ByteArray?) = addToPicker(picker, sourceName) {
        val bytes = read()
        if (bytes == null) null to tr("media.transfer_media_controller.image_could_not_be_read", "Image could not be read") else artwork.importLocal(bytes)
    }

    fun addLinkToPicker(picker: ArtworkPicker, url: String) = addToPicker(picker, tr("common.image_link", "Image link")) {
        val context = kotlinx.coroutines.currentCoroutineContext()
        artwork.importFromUrl(url, requestAllowed = { context.isActive && !picker.closed })
    }

    /** Applies the picker's own selection once. False, with the reason in its state, when nothing was changed. */
    suspend fun applyPicker(picker: ArtworkPicker): Boolean {
        val s = picker.state.value
        if (!s.usable || picker.closed) return false
        picker.mutable.update { it.copy(applying = true, message = null) }
        var storageFailure: String? = null
        val applied = kotlinx.coroutines.withContext(lookupDispatcher) {
            if (!store.available) {
                storageFailure = ASSIGNMENTS_UNAVAILABLE
                return@withContext false
            }
            val prev = store.get(picker.key)
            // The images were offered for this record. A different identification needs a fresh look.
            if (picker.closed || !isObserved(picker.key) || prev?.artMatch?.ref != picker.work?.ref) return@withContext false
            val saved = when (val choice = s.choice) {
                is ArtworkPickerChoice.Image -> {
                    val image = s.images.firstOrNull { it.id == choice.id } ?: return@withContext false
                    if (image.wide) applyBanner(picker.key, image.candidate)
                    else applyImported(picker.key, image.candidate, keepSuggestion = true)
                }
                is ArtworkPickerChoice.BuiltIn -> useCategoryArtNow(picker.key, choice.kind)
                ArtworkPickerChoice.Automatic -> useAutomaticArtNow(picker.key)
                null -> false
            }
            if (!saved) storageFailure = assignmentStorageMessageFlow.value
            saved
        }
        picker.mutable.update { it.copy(applying = false, message = if (applied) null
            else storageFailure ?: tr("media.transfer_media_controller.this_transfers_identification_changed_close_this_and",
                "This transfer's identification changed. Close this and open Artwork again. Nothing was changed.")) }
        return applied
    }

    private fun applyBanner(key: MediaTransferKey, candidate: ArtworkCandidate): Boolean {
        val f = flow(key) ?: return false
        val prev = store.get(key) ?: return false
        val match = prev.artMatch ?: return false
        // Kept with the match as a gallery image, so automatic selection never prefers it.
        val art = if (match.artwork.any { it.url == candidate.url }) match.artwork else match.artwork + candidate.copy(gallery = true)
        val a = prev.copy(match = match.copy(artwork = art), userBannerUrl = candidate.url, bannerFocus = null, updatedAtMs = clock())
        if (!persistAssignment(f) { store.put(a) }) return false
        beginUndo(key, prev)
        artwork.pin(candidate, ArtworkRole.BANNER)
        if (prev.userBannerUrl != candidate.url) releaseBanner(prev)
        commitUndo(key, a)
        f.update { it.copy(assignment = a, banner = null) }
        requestBanner(key)
        return true
    }

    /** Drops the person's own images and built-in art choice. The identification itself stays. */
    private fun useAutomaticArtNow(key: MediaTransferKey): Boolean {
        val f = flow(key) ?: return false
        val prev = store.get(key) ?: return true
        val state = when {
            // Art saved before the earlier state was kept has only its match; that is no proof of who chose it.
            prev.state == MediaAssignmentState.CATEGORY_ART_BY_USER -> prev.match?.let {
                prev.stateBeforeImage?.takeIf { s -> s != MediaAssignmentState.CATEGORY_ART_BY_USER } ?: MediaAssignmentState.SUGGESTED }
            prev.userArtwork != null && prev.state == MediaAssignmentState.CHOSEN_BY_USER ->
                prev.stateBeforeImage ?: MediaAssignmentState.CHOSEN_BY_USER.takeIf { prev.match != null }
            else -> prev.state
        }
        val a = state?.let { prev.copy(state = it, userArtwork = null, categoryOverride = null, stateBeforeImage = null, userPosterUrl = null, userBannerUrl = null,
            posterFocus = null, bannerFocus = null, squareCrop = null, updatedAtMs = clock()) }
        if (!persistAssignment(f) { if (a == null) store.remove(key) else store.put(a) }) return false
        beginUndo(key, prev)
        prev.userArtwork?.let { releaseIfUnreferenced(it, except = key) }
        releaseDetailImages(prev)
        commitUndo(key, a)
        f.update { it.copy(assignment = a, artwork = null, artworkSource = null, poster = null, banner = null) }
        if (a?.artMatch != null) loadArtwork(key) else refreshAutomatic(key)
        return true
    }

    /** A suggestion's own cover, small, so that similar titles can be told apart. Null when it has none to show. */
    suspend fun candidateThumbnail(key: MediaTransferKey, candidate: MediaCandidate): Bitmap? =
        kotlinx.coroutines.withContext(pickerDispatcher) {
            if (candidate.kind == MediaKind.ADULT || candidate.artwork.isEmpty() || !settings().showArtwork) return@withContext null
            val generation = mediaDataGeneration.get()
            val covers = candidate.artwork.filter { it.role != ArtworkRole.BANNER }.ifEmpty { candidate.artwork }.take(2)
            val permitted = { isActive && mediaDataGeneration.get() == generation && artworkNetworkAllowed(key, explicitRequest = true) }
            (artwork.load(covers, candidate.kind.preferredArtworkRole, true, requestAllowed = permitted) as? ArtworkLoadResult.Loaded)
                ?.let { io.github.gamesbyian.chunks.media.artwork.ArtworkComposer.fit(it.bitmap, 200) }
        }

    /** One loaded alternative image for the current match (square role), for the user to choose from. */
    data class ArtworkAlternative(val candidate: ArtworkCandidate, val bitmap: Bitmap)

    /**
     * Explicitly requested gallery of the current match's other square-role images. Downloads only
     * with "Download artwork" on and an allowed network; otherwise shows what is already cached.
     * Never for adult content, and never changes the assignment by itself.
     */
    suspend fun alternatives(key: MediaTransferKey, limit: Int = 8): List<ArtworkAlternative> {
        val revision = ProviderRevision()
        return kotlinx.coroutines.withContext(artworkDispatcher) {
            if (!revision.dataCurrent()) return@withContext emptyList()
            val cur = flow(key)?.value ?: return@withContext emptyList()
            val match = cur.match ?: return@withContext emptyList()
            val s = settings()
            if (!s.showArtwork || cur.displayKind == MediaKind.ADULT) return@withContext emptyList()
            val permitted = providerRequest(revision) { artworkNetworkAllowed(key, explicitRequest = true) }
            io.github.gamesbyian.chunks.media.artwork.ArtworkSelector.order(
                match.artwork.filter { it.season == null || it.season == match.season },
                match.kind.preferredArtworkRole).take(limit.coerceIn(1, 24))
                .mapNotNull { c -> (artwork.loadOne(c, ArtworkRole.SQUARE, true, permitted) as? ArtworkLoadResult.Loaded)?.let { ArtworkAlternative(c, it.bitmap) } }
        }
    }

    /** The user picked one provider image: pin it and use it ahead of automatic selection. */
    fun chooseAlternative(key: MediaTransferKey, candidate: ArtworkCandidate) {
        val cur = flow(key)?.value ?: return
        if (cur.match?.artwork?.contains(candidate) != true) return
        scope.launch(lookupDispatcher) {
            artwork.pin(candidate, ArtworkRole.SQUARE)
            applyImported(key, candidate)
        }
    }

    /**
     * Explicitly requested gallery of the current match's poster/cover-role images (original aspect),
     * for choosing the detail header image. Same consent, network and adult rules as [alternatives].
     */
    suspend fun posterAlternatives(key: MediaTransferKey, limit: Int = 8): List<ArtworkAlternative> {
        val revision = ProviderRevision()
        return kotlinx.coroutines.withContext(artworkDispatcher) {
            if (!revision.dataCurrent()) return@withContext emptyList()
            val cur = flow(key)?.value ?: return@withContext emptyList()
            val match = cur.match ?: return@withContext emptyList()
            val s = settings()
            if (!s.showArtwork || cur.displayKind == MediaKind.ADULT || cur.userArtwork != null) return@withContext emptyList()
            val permitted = providerRequest(revision) { artworkNetworkAllowed(key, explicitRequest = true) }
            posterCandidates(match).distinctBy { it.url }.take(limit.coerceIn(1, 24))
                .mapNotNull { c -> (artwork.loadOne(c, ArtworkRole.POSTER, true, permitted) as? ArtworkLoadResult.Loaded)?.let { ArtworkAlternative(c, it.bitmap) } }
        }
    }

    private fun posterCandidates(match: MediaCandidate) =
        match.artwork.filter { it.role == ArtworkRole.POSTER && (it.season == null || it.season == match.season) }

    /**
     * The user picked the detail poster from the current match's own poster images: pin it and
     * remember it for this transfer only. List tiles are unchanged; the match is not changed.
     */
    fun choosePoster(key: MediaTransferKey, candidate: ArtworkCandidate) {
        val f = flow(key) ?: return
        val cur = f.value
        val match = cur.match ?: return
        if (candidate !in posterCandidates(match) || cur.displayKind == MediaKind.ADULT) return
        scope.launch(lookupDispatcher) {
            val prev = store.get(key)?.takeIf { it.displayMatch?.ref == match.ref } ?: return@launch
            if (prev.userPosterUrl == candidate.url) return@launch
            val a = prev.copy(userPosterUrl = candidate.url, posterFocus = null, updatedAtMs = clock())
            if (!persistAssignment(f) { store.put(a) }) return@launch
            beginUndo(key, prev)
            artwork.pin(candidate, ArtworkRole.POSTER)
            releasePoster(prev)
            commitUndo(key, a)
            f.update { it.copy(assignment = a, poster = null) }
            requestPoster(key)
            loadArtwork(key, explicitRequest = true)
        }
    }

    private fun bannerCandidates(match: MediaCandidate) =
        match.artwork.filter { it.role == ArtworkRole.BANNER && (it.season == null || it.season == match.season) &&
            (it.width == null || it.height == null || it.width >= it.height) }.distinctBy { it.url }

    /**
     * Explicitly requested gallery of the current match's wide banner/backdrop images for the detail
     * header. Same consent, network and adult rules as [posterAlternatives]; independent of the
     * list tile and detail poster, so it remains available beside the user's own square image.
     */
    suspend fun bannerAlternatives(key: MediaTransferKey, limit: Int = 8): List<ArtworkAlternative> {
        val revision = ProviderRevision()
        return kotlinx.coroutines.withContext(artworkDispatcher) {
            if (!revision.dataCurrent()) return@withContext emptyList()
            val cur = flow(key)?.value ?: return@withContext emptyList()
            val match = cur.match ?: return@withContext emptyList()
            if (!settings().showArtwork || cur.displayKind == MediaKind.ADULT) return@withContext emptyList()
            val permitted = providerRequest(revision) { artworkNetworkAllowed(key, explicitRequest = true) }
            bannerCandidates(match).take(limit.coerceIn(1, 24))
                .mapNotNull { c -> (artwork.loadOne(c, ArtworkRole.BANNER, true, permitted) as? ArtworkLoadResult.Loaded)?.let { ArtworkAlternative(c, it.bitmap) } }
        }
    }

    /**
     * The user picked a detail banner from the current match's own banner images: pin it and
     * remember it for this transfer only. The list tile, detail poster and match are unchanged.
     */
    fun chooseBanner(key: MediaTransferKey, candidate: ArtworkCandidate) {
        val f = flow(key) ?: return
        val cur = f.value
        val match = cur.match ?: return
        if (candidate !in bannerCandidates(match) || cur.displayKind == MediaKind.ADULT) return
        scope.launch(lookupDispatcher) {
            val prev = store.get(key)?.takeIf { it.displayMatch?.ref == match.ref } ?: return@launch
            if (prev.userBannerUrl == candidate.url) return@launch
            val a = prev.copy(userBannerUrl = candidate.url, bannerFocus = null, updatedAtMs = clock())
            if (!persistAssignment(f) { store.put(a) }) return@launch
            beginUndo(key, prev)
            artwork.pin(candidate, ArtworkRole.BANNER)
            releaseBanner(prev)
            commitUndo(key, a)
            f.update { it.copy(assignment = a, banner = null) }
            requestBanner(key)
        }
    }

    /** Remove only the chosen banner; every other role and the identification stay as they are. */
    fun removeBanner(key: MediaTransferKey) {
        val f = flow(key) ?: return
        scope.launch(lookupDispatcher) {
            val prev = store.get(key)?.takeIf { it.userBannerUrl != null } ?: return@launch
            val a = prev.copy(userBannerUrl = null, bannerFocus = null, updatedAtMs = clock())
            if (!persistAssignment(f) { store.put(a) }) return@launch
            beginUndo(key, prev)
            releaseBanner(prev)
            commitUndo(key, a)
            f.update { it.copy(assignment = a, banner = null) }
        }
    }

    /** Adjust only the reviewed transfer and image. Do not carry a stale preview to its replacement. */
    fun setDetailFocus(expected: TransferMediaAssignment, role: ArtworkRole, position: Int?) {
        if (position != null && !TileFocus.valid(position)) return
        val f = flow(expected.key) ?: return
        val next = when (role) {
            ArtworkRole.POSTER -> if (expected.userPosterUrl != null) expected.copy(posterFocus = position) else return
            ArtworkRole.BANNER -> if (expected.userBannerUrl != null) expected.copy(bannerFocus = position) else return
            else -> return
        }
        if (next == expected || expected.displayMatch == null || expected.displayMatch?.kind == MediaKind.ADULT) return
        scope.launch(lookupDispatcher) {
            if (store.get(expected.key) != expected || f.value.assignment != expected) return@launch
            val saved = next.copy(updatedAtMs = clock())
            if (!persistAssignment(f) { store.put(saved) }) return@launch
            beginUndo(expected.key, expected)
            commitUndo(expected.key, saved)
            f.update { if (it.assignment == expected) it.copy(assignment = saved) else it }
        }
    }

    /** List tile only: fit the whole image (null) or fill the square at a chosen position. No file or network change. */
    fun setSquareCrop(key: MediaTransferKey, crop: Int?) {
        val f = flow(key) ?: return
        if (crop != null && !TileFocus.valid(crop)) return
        scope.launch(lookupDispatcher) {
            val prev = store.get(key)?.takeIf { it.squareCrop != crop } ?: return@launch
            val a = prev.copy(squareCrop = crop, updatedAtMs = clock())
            if (!persistAssignment(f) { store.put(a) }) return@launch
            beginUndo(key, prev)
            commitUndo(key, a)
            f.update { it.copy(assignment = a) }
        }
    }

    /**
     * Detail header: the user's chosen banner (pinned, so offline-capable), otherwise a wide image of the
     * match itself under the same consent, network and exclusion rules as its poster.
     */
    fun requestBanner(key: MediaTransferKey) {
        val f = flow(key) ?: return
        val cur = f.value
        val match = cur.artMatch ?: return
        val url = cur.assignment?.userBannerUrl
        if (cur.banner != null || cur.displayKind == MediaKind.ADULT) return
        // The person's own choice, else the match's own wide image. A poster is never used here.
        val banners = bannerCandidates(match)
        val wanted = if (url != null) banners.filter { it.url == url } else banners.sortedBy { it.gallery }.take(3)
        if (wanted.isEmpty()) return
        val revision = ProviderRevision()
        scope.launch(artworkDispatcher) {
            if (!settings().showArtwork) return@launch
            val permitted = providerRequest(revision) {
                artworkNetworkAllowed(key, explicitRequest = url != null || cur.assignment?.state == MediaAssignmentState.CHOSEN_BY_USER)
            }
            val r = wanted.firstNotNullOfOrNull { artwork.loadOne(it, ArtworkRole.BANNER, true, permitted) as? ArtworkLoadResult.Loaded }
            if (r != null) f.update { now ->
                if (now.artMatch?.ref == match.ref && now.assignment?.userBannerUrl == url) now.copy(banner = r.bitmap) else now }
        }
    }

    /**
     * Similar Transfers over the caller's already-authorized, visible inventory. Exact torrent
     * identity does not need a media assignment; media facets require confirmed matches.
     * Reads local assignments on the lookup dispatcher; never starts a lookup.
     */
    suspend fun similarFor(source: io.github.gamesbyian.chunks.model.UnifiedTransferKey,
                           visible: Collection<io.github.gamesbyian.chunks.model.UnifiedTransferKey>,
                           limit: Int = 20, sameEnvironmentOnly: Boolean = false): List<io.github.gamesbyian.chunks.model.RelatedTransferCandidate> =
        kotlinx.coroutines.withContext(lookupDispatcher) {
            val preferences = settings()
            if (!preferences.showSimilarTransfers || source !in visible) return@withContext emptyList()
            val sameEnvironment = sameEnvironmentOnly || preferences.similarSameEnvironmentOnly
            val authorized = visible.asSequence().filter {
                !sameEnvironment || it.environment == source.environment
            }
            // Exact duplicates outrank media candidates and must not disappear behind the
            // metadata window. Keep the existing total work bound, and scope before reading.
            val keys = (sequenceOf(source) +
                authorized.filter { it.infoHash == source.infoHash }.distinct().sortedBy { it.environment.value } +
                authorized.filter { it.infoHash != source.infoHash })
                .distinct().take(MAX_SIMILAR_INVENTORY).toList()
            val queryContext = kotlinx.coroutines.currentCoroutineContext()
            val records = synchronized(assignmentLock) {
                val sourceRecord = MediaRelationBridge.members(source, store.get(MediaTransferKey.of(source)))
                if (sourceRecord.members.isEmpty()) {
                    // No confirmed source facets: only exact torrent matches are possible.
                    keys.filter { it.infoHash == source.infoHash }
                        .map { io.github.gamesbyian.chunks.model.MediaTransferMembers(it, emptyList()) }
                } else keys.map { key ->
                    queryContext.ensureActive()
                    if (key == source) sourceRecord
                    else MediaRelationBridge.members(key, store.get(MediaTransferKey.of(key)))
                }
            }
            queryContext.ensureActive()
            val index = io.github.gamesbyian.chunks.model.MediaRelationIndex.build(records)
            index.similar(source, keys.toSet(), sameEnvironmentOnly = sameEnvironment, limit = limit.coerceIn(1, 100))
        }

    /**
     * Apply changed presentation settings to rows already on screen: turning artwork off drops
     * loaded images immediately (category art shows instead). Current authorized observers can
     * refresh eligible identification; cached hidden observations never authorize a request.
     */
    private val largeListArtworkFlow = MutableStateFlow(false)
    /** Presentation preference for list rows; refreshed from settings on first observe and on change. */
    val largeListArtwork: StateFlow<Boolean> get() = largeListArtworkFlow
    // Do not briefly show relations before the persisted preference is known.
    private val presentationFlow = MutableStateFlow(MediaPrivacySettings(showSimilarTransfers = false))
    /** The latest loaded media settings, for presentation-only host decisions (e.g. Similar transfers). */
    val presentation: StateFlow<MediaPrivacySettings> get() = presentationFlow
    private val presentationLock = Any()

    /** Read only preferences, independent of any provider/inventory observer. */
    private fun refreshPresentationOnly(): MediaPrivacySettings = synchronized(presentationLock) {
        settings().also {
            largeListArtworkFlow.value = it.largeListArtwork
            presentationFlow.value = it
        }
    }

    init {
        scope.launch(lookupDispatcher) { refreshPresentationOnly() }
    }

    internal fun onSimilarDisplayChanged() {
        scope.launch(lookupDispatcher) { refreshPresentationOnly() }
    }

    fun onSettingsChanged() {
        val snapshot = synchronized(this) { states.entries.map { it.key to it.value } }
        scope.launch(artworkDispatcher) {
            // Provider configuration revisions are issued by ChunksMedia.updateSettings()
            // and setProviderKey(), never by this presentation refresh.
            val s = refreshPresentationOnly()
            snapshot.forEach { (key, f) ->
                val enabled = !automationStore.isExcluded(key)
                f.update { cur -> cur.copy(automaticMessage =
                    artworkGapReason(cur.assignment) ?: if (cur.match != null) null else automaticPauseReason(enabled, cur.recognition.kind)) }
                if (isObserved(key) && s.onlineLookupConsent && s.automaticLookup &&
                    s.showArtwork && s.downloadArtwork && automaticDue(key, f.value.assignment, f.value.recognition)) maybeAutomatic(key)
                if (!s.showArtwork) f.update { it.copy(artwork = null, artworkSource = null, poster = null, banner = null) }
                else if (f.value.artwork == null && f.value.assignment != null) loadArtwork(key)
            }
        }
    }

    /** Purge assignments, lookup history and downloaded artwork. Transfers are untouched. */
    fun clearAllMediaData(clearQueryCache: () -> Unit, clearArtwork: () -> Unit): kotlinx.coroutines.Job {
        // Invalidate in-flight HTTP callbacks *before* the queued deletion runs.
        // Otherwise a late background response can repopulate records after purge.
        mediaDataGeneration.incrementAndGet()
        fileEvidenceCache.clear()
        return scope.launch(lookupDispatcher) {
            if (!persistAssignment(null) { store.clear() }) return@launch
            synchronized(undoLock) { undoEntries.clear(); deferredImports.clear(); appliedBatches.clear() }
            ruleStore.clear(); clearQueryCache(); artwork.clearSafely(clearArtwork)
            synchronized(this@TransferMediaController) { states.values.toList() }.forEach { f ->
                f.update { it.copy(assignment = null, artwork = null, artworkSource = null, poster = null, banner = null,
                    searchResults = null, message = null, automaticMessage = null) }
            }
        }
    }

    /**
     * Detail header: load the poster/cover role (original aspect, ≤720 px) for a shown match. Never for
     * user images (square only), adult or when artwork is off; cached and offline-capable like squares.
     */
    fun requestPoster(key: MediaTransferKey) {
        val f = flow(key) ?: return
        val cur = f.value
        val match = cur.artMatch ?: return
        if (cur.poster != null || cur.userArtwork != null || cur.displayKind == MediaKind.ADULT) return
        if (match.artwork.none { it.role == ArtworkRole.POSTER }) return
        val revision = ProviderRevision()
        // Settings/network reads may touch disk: never on the caller's (main) thread.
        scope.launch(artworkDispatcher) {
            val s = settings()
            if (!s.showArtwork) return@launch
            val permitted = providerRequest(revision) {
                artworkNetworkAllowed(key, explicitRequest = cur.assignment?.state == MediaAssignmentState.CHOSEN_BY_USER)
            }
            val posters = posterCandidates(match)
            // The user's chosen poster first (pinned, so offline-capable); otherwise deterministic order.
            val chosen = cur.assignment?.userPosterUrl?.let { u -> posters.firstOrNull { it.url == u } }
            val r = chosen?.let { artwork.loadOne(it, ArtworkRole.POSTER, true, permitted) }?.takeIf { it is ArtworkLoadResult.Loaded }
                ?: artwork.load(posters, ArtworkRole.POSTER, true, service.providerInfos().map { it.id }, permitted)
            if (r is ArtworkLoadResult.Loaded) f.update { now -> if (now.artMatch?.ref == match.ref && now.userArtwork == null &&
                now.assignment?.userPosterUrl == cur.assignment?.userPosterUrl) now.copy(poster = r.bitmap, loadedPosterUrl = r.source.url) else now }
        }
    }

    private fun artworkNetworkAllowed(key: MediaTransferKey, explicitRequest: Boolean = false,
                                      authorized: (() -> Boolean)? = null): Boolean {
        if (!(authorized?.invoke() ?: isObserved(key)) || (!explicitRequest && automationStore.isExcluded(key))) return false
        val s = settings()
        val net = network()
        return s.onlineLookupConsent && s.showArtwork && s.downloadArtwork && net.online &&
            (!net.metered || s.artworkOnMeteredNetwork) &&
            // Displaying a verified transfer must not silently collect new artwork
            // after the user disables automatic collection or enables power saver.
            // A deliberate manual image choice remains separately consent-gated.
            (explicitRequest || (s.automaticLookup && !net.powerSaver))
    }

    private fun loadArtwork(key: MediaTransferKey, pin: Boolean = false,
                            explicitRequest: Boolean = false) {
        val f = flow(key) ?: return
        val s = settings()
        val a = f.value.assignment ?: return
        val match = a.artMatch
        val candidates = listOfNotNull(a.userArtwork) + (match?.artwork ?: emptyList())
        if (!s.showArtwork || candidates.isEmpty() || f.value.recognition.kind == MediaKind.ADULT) return
        val revision = ProviderRevision()
        scope.launch(artworkDispatcher) {
            // Add's exclusion blocks automation, never a deliberately chosen manual image.
            // Consent, host allowlists, network gates and a live observer remain mandatory.
            val manualChoice = explicitRequest || a.state == MediaAssignmentState.CHOSEN_BY_USER
            val permitted = providerRequest(revision) { artworkNetworkAllowed(key, explicitRequest = manualChoice) }
            val fetch = ReportedFetch(key, permitted)
            try {
            val providerOrder = service.providerInfos().map { it.id }
            // The user's own image always wins (explicit pin > provider art); otherwise deterministic order.
            val role = (match?.kind ?: f.value.displayKind).preferredArtworkRole
            val chosenPoster = a.userPosterUrl?.let { url -> match?.artwork?.firstOrNull { it.url == url } }
            val r = a.userArtwork?.let { artwork.loadOne(it, ArtworkRole.SQUARE, false) }?.takeIf { it is ArtworkLoadResult.Loaded }
                // A provider image picked from its saved poster copy, or whose copy was reclaimed.
                ?: a.userArtwork?.takeIf { it.provider != LOCAL_PROVIDER }?.let { chosen ->
                    listOf(artwork.loadOne(chosen, ArtworkRole.SQUARE, true, fetch::permitted), artwork.loadOne(chosen, ArtworkRole.POSTER, false))
                        .firstOrNull { it is ArtworkLoadResult.Loaded } }
                ?: chosenPoster?.let { artwork.loadOne(it, ArtworkRole.POSTER, true, fetch::permitted) }?.takeIf { it is ArtworkLoadResult.Loaded }
                ?: artwork.load(match?.artwork ?: emptyList(), role, true, providerOrder, fetch::permitted)
            fetch.settle(r)
            when (r) {
                is ArtworkLoadResult.Loaded -> {
                    if (pin && r.source.provider != LOCAL_PROVIDER) artwork.pin(r.source, (match?.kind ?: f.value.displayKind).preferredArtworkRole)
                    f.update { cur ->
                        val still = cur.assignment?.let { now -> now.userArtwork == a.userArtwork && now.userPosterUrl == a.userPosterUrl && now.artMatch?.ref == match?.ref } == true
                        if (still) cur.copy(artwork = r.bitmap, artworkSource = r.source,
                            automaticMessage = null) else cur
                    }
                }
                is ArtworkLoadResult.Unavailable -> {
                    // Distinguish a verified match from its missing image; no filenames, URLs
                    // or credentials are stored in this transient presentation message.
                    val net = network()
                    val s = settings()
                    val sourceConfigured = match?.artwork?.any {
                        service.isConfiguredArtworkSource(it.provider, s)
                    } == true
                    val known = if (a.displayMatch != null) tr("media.transfer_media_controller.identified", "Identified") else tr("common.probable_match", "Probable match")
                    val reason = when {
                        !s.onlineLookupConsent -> tr("media.transfer_media_controller.image_is_not_cached_online_lookup_consent",
                            "Image is not cached; online lookup consent is off")
                        !net.online -> tr("media.transfer_media_controller.image_is_not_cached_network_is_offline",
                            "Image is not cached; network is offline")
                        net.metered && !s.artworkOnMeteredNetwork ->
                            tr("media.transfer_media_controller.image_is_not_cached_artwork_download_is",
                                "Image is not cached; artwork download is paused on mobile data")
                        !s.downloadArtwork -> tr("media.transfer_media_controller.artwork_download_is_switched_off_in_options",
                            "Artwork download is switched off in Options")
                        !manualChoice && !s.automaticLookup ->
                            tr("media.transfer_media_controller.automatic_artwork_retrieval_is_switched_off_in",
                                "{known}; automatic artwork retrieval is switched off in Options",
                                known)
                        !manualChoice && net.powerSaver ->
                            tr("media.transfer_media_controller.artwork_retrieval_is_paused_in_power_saver",
                                "{known}; artwork retrieval is paused in power saver mode",
                                known)
                        a.userArtwork == null && match?.artwork?.isNotEmpty() == true && !sourceConfigured ->
                            tr("media.transfer_media_controller.artwork_source_is_disabled_or_needs_configuration",
                                "{known}; artwork source is disabled or needs configuration in Options",
                                known)
                        else -> tr("media.transfer_media_controller.but_the_image_source_is_temporarily_unavailable",
                            "{known}, but the image source is temporarily unavailable",
                            known)
                    }
                    f.update { cur ->
                        if (cur.assignment == a && cur.artwork == null)
                            cur.copy(automaticMessage = reason) else cur
                    }
                }
            }
            } finally { fetch.end() }
        }
    }
}
