package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.defaultNetworkCapabilities
import android.content.Context
import android.net.NetworkCapabilities
import android.os.PowerManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.gamesbyian.chunks.media.artwork.ArtworkDiskCache
import io.github.gamesbyian.chunks.media.artwork.ArtworkRepository
import io.github.gamesbyian.chunks.media.providers.AniListProvider
import io.github.gamesbyian.chunks.media.providers.MusicBrainzProvider
import io.github.gamesbyian.chunks.media.providers.OpenLibraryProvider
import io.github.gamesbyian.chunks.media.providers.TmdbProvider
import io.github.gamesbyian.chunks.media.providers.TvMazeProvider
import io.github.gamesbyian.chunks.media.providers.WikidataProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Process-wide media graph. Construction is cheap (no disk I/O); stores open lazily on the lookup
 * dispatcher. Everything lives in app-private storage: filesDir/media and cacheDir/media-art.
 */
class ChunksMedia private constructor(context: Context) {
    private val app = context.applicationContext
    val settingsStore = MediaSettingsStore(app)
    private val loadedSettings = MutableStateFlow<MediaPrivacySettings?>(null)
    internal val observedSettings = loadedSettings.asStateFlow()
    private val unsaved = MutableStateFlow(false)
    /** True while storage has not confirmed the last settings or key change, so a restart would undo it. */
    internal val settingsUnsaved = unsaved.asStateFlow()
    private val settingsLock = Any()
    private val settingsDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val settingsEdits = CoroutineScope(SupervisorJob() + settingsDispatcher)

    private val http = UrlConnectionMediaHttp()
    private val queryCache by lazy { FileMediaQueryCache(File(app.filesDir, "media/queries.json")) }
    private val artworkDisk by lazy { ArtworkDiskCache(File(app.cacheDir, "media-art")) }
    // Android may purge cacheDir at any time; user-imported images must survive it.
    // Older selections remain readable from cacheDir and are migrated on first use.
    private val importedArtworkDisk by lazy { ArtworkDiskCache(File(app.filesDir, "media/imported-art")) }
    val providers: List<MediaMetadataProvider> = listOf(TvMazeProvider(), TmdbProvider { settingsStore.tmdbCredential() },
        WikidataProvider(), MusicBrainzProvider(), OpenLibraryProvider(), AniListProvider())
    private val service by lazy { MediaEnrichmentService(providers, http, lazyCache()) }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val controllerLazy = lazy {
        val byId = providers.associateBy { it.info.id }
        TransferMediaController(
            service = service,
            artwork = ArtworkRepository(UrlConnectionMediaHttp(artwork = true), lazyDisk(), hostPolicyFor = { id: String ->
                // Provider disable is a network revocation, including stored matches. Cached
                // derivatives still load offline because ArtworkRepository checks disk first.
                // Removing a user's API key revokes an uncached provider image
                // download as surely as disabling that provider. An already cached
                // derivative remains readable offline without a new HTTP request.
                byId[id]?.takeIf { currentSettings().providerOn(it.info) && it.isConfigured() }
                    ?.info?.artworkHostPolicy
            }, importedDisk = importedArtworkDisk),
            storeFactory = { FileTransferMediaAssignmentStore(File(app.filesDir, "media/assignments.json")) },
            settings = { currentSettings() },
            network = { networkState() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            lookupDispatcher = Dispatchers.IO.limitedParallelism(1),
            artworkDispatcher = Dispatchers.IO.limitedParallelism(2),
            backgroundDispatcher = Dispatchers.IO.limitedParallelism(1),
            ruleStoreFactory = { FileMediaRuleStore(File(app.filesDir, "media/rules.json")) },
            automationStoreFactory = { FileMediaAutomationPreferences(File(app.filesDir, "media/automation.json")) },
            fileEvidence = LocalEngineMediaFileEvidence,
            pickerDispatcher = Dispatchers.IO.limitedParallelism(8))
    }
    val controller: TransferMediaController by controllerLazy

    // Retain only explicitly opened, revocable full-inventory sessions. Never
    // infer remote/profile authority from a name, a selected scope or past data.
    private val inventorySessions =
        java.util.concurrent.CopyOnWriteArraySet<MediaInventoryEnrichmentSession>()

    /**
     * Host-level inventory owner: start at the canonical Transfers/activity source, not
     * from LazyColumn rows or Details. Call replace() for fresh authorized inventory,
     * and close() when the host/privacy scope ends. The supplied witness MUST check
     * current exact environment/profile freshness and privacy permission dynamically.
     */
    fun openInventorySession(ownerScope: CoroutineScope,
                             forController: TransferMediaController = controller): MediaInventoryEnrichmentSession {
        val session = MediaInventoryEnrichmentSession(
            ownerScope,
            enrich = { entries, authorized -> forController.enrichInventory(entries, authorized) },
            onClosed = { inventorySessions.remove(it) })
        inventorySessions.add(session)
        return session
    }

    /**
     * The activity-lifetime inventory owner (#1453). Open it once per activity, feed it from the
     * canonical Transfers source, and close it when the activity's composition ends; leaving the
     * Transfers screen no longer cancels offscreen lookups.
     */
    fun openInventoryHost(ownerScope: CoroutineScope,
                          forController: TransferMediaController = controller): MediaInventoryHost =
        MediaInventoryHost(openInventorySession(ownerScope, forController))

    /** Recheck offscreen inventory following settings/credentials changes without UI composition. */
    private fun refreshInventorySessions() {
        inventorySessions.forEach { it.refreshRevoking() }
    }

    /** Delegates resolve the lazily-created stores only when first used off the main thread. */
    private fun lazyCache(): MediaQueryCache = object : MediaQueryCache {
        override fun get(key: io.github.gamesbyian.chunks.model.MediaMetadataCacheKey) = queryCache.get(key)
        override fun putAll(batch: List<CachedLookup>) = queryCache.putAll(batch)
        override fun clear() = queryCache.clear()
        override val size get() = queryCache.size
    }
    private fun lazyDisk() = artworkDisk

    // Saving holds the lock; a loaded snapshot already has whatever that save turns off.
    private fun currentSettings(): MediaPrivacySettings = loadedSettings.value ?: synchronized(settingsLock) {
        loadedSettings.value ?: settingsStore.load().also { loadedSettings.value = it; unsaved.value = settingsStore.unconfirmed() }
    }

    /** Call off the main thread. */
    fun loadSettings(): MediaPrivacySettings = currentSettings()

    /** Explicit Options edits are accepted in order and belong to the media graph after navigation. */
    internal fun submitOptionsSettings(edit: (MediaPrivacySettings) -> MediaPrivacySettings) = settingsEdits.launch {
        changeSettings(edit)
    }

    /** False when it stays off because the choice could not be saved. */
    internal suspend fun enableOnlineLookup(): Boolean =
        withContext(settingsDispatcher) { changeSettings { it.copy(onlineLookupConsent = true) } }

    /** Tries again to save the last settings or key change exactly as it was asked for. */
    internal suspend fun retryUnsavedSettings(): Boolean = withContext(settingsDispatcher) {
        var saved = false
        applyChange { settingsStore.retry().also { saved = it } }
        if (saved) providerKeyChanged(TmdbProvider.ID)
        saved
    }

    internal suspend fun updateReviewedSettings(expected: MediaPrivacySettings, target: MediaPrivacySettings): Boolean =
        withContext(settingsDispatcher) { changeSettings { prior -> target.takeIf { prior == expected } } }

    fun updateSettings(s: MediaPrivacySettings) {
        changeSettings { s }
    }

    /** Blocking. True when the edit was accepted and durably saved. */
    private fun changeSettings(edit: (MediaPrivacySettings) -> MediaPrivacySettings?): Boolean = applyChange { prior ->
        val next = edit(prior) ?: return@applyChange false
        // Withdrawals hold from here, however long storage takes; permissions wait for it.
        loadedSettings.value = MediaSettingsStore.whileUnconfirmed(prior, next)
        settingsStore.save(next)
    }

    private fun applyChange(save: (MediaPrivacySettings) -> Boolean): Boolean {
        // Initial lazy disk loading and revocable-consent writes are atomic with
        // respect to each other. A racing first reader must never restore an
        // older, already-revoked online provider consent snapshot in memory.
        val saved: Boolean
        val (old, s) = synchronized(settingsLock) {
            val prior = loadedSettings.value ?: settingsStore.load()
            saved = save(prior)
            val now = settingsStore.load()
            loadedSettings.value = now
            unsaved.value = settingsStore.unconfirmed()
            prior to now
        }
        if (saved || s != old) announce(old, s)
        return saved
    }

    private fun announce(old: MediaPrivacySettings, s: MediaPrivacySettings) {
        // A display-only change must not trigger artwork downloads or automatic provider lookups.
        if (s != old && old.copy(showSimilarTransfers = s.showSimilarTransfers,
                similarSameEnvironmentOnly = s.similarSameEnvironmentOnly,
                similarPreviewCount = s.similarPreviewCount) == s) {
            if (controllerLazy.isInitialized()) controller.onSimilarDisplayChanged()
            return
        }
        val withdrawn = old.onlineLookupConsent && !s.onlineLookupConsent
        val newlyAvailableArtwork = (!old.downloadArtwork && s.downloadArtwork) ||
            (!old.showArtwork && s.showArtwork)
        val providerSetChanged = old.disabledProviders != s.disabledProviders ||
            old.enabledProviders != s.enabledProviders
        // Never acquire a provider/service lock while holding settingsLock:
        // active provider requests can recheck this same settings snapshot.
        if (withdrawn) providers.forEach { service.resetProviderPause(it.info.id) }
        if (controllerLazy.isInitialized()) {
            if (providerSetChanged || newlyAvailableArtwork)
                controller.onProviderConfigurationChanged()
            else controller.onSettingsChanged()
        }
        refreshInventorySessions()
    }

    /** Blocking. True when a new key was durably saved; see [settingsUnsaved] for a removal storage did not confirm. */
    fun setProviderKey(provider: String, value: String?): Boolean {
        if (provider != TmdbProvider.ID) return false
        val saved = synchronized(settingsLock) {
            settingsStore.setTmdbCredential(value).also { unsaved.value = settingsStore.unconfirmed() }
        }
        providerKeyChanged(provider)
        return saved
    }

    private fun providerKeyChanged(provider: String) {
        service.resetProviderPause(provider)
        // A newly configured provider can fill artwork on already-confirmed assignments.
        if (controllerLazy.isInitialized()) controller.onProviderConfigurationChanged()
        refreshInventorySessions()
    }

    // The service serializes cache deletion with cache commits, independently of provider I/O.
    fun clearAllMediaData() = controller.clearAllMediaData({ service.clearLookupHistory() },
        { artworkDisk.clear(); importedArtworkDisk.clear() })

    /** Off main thread: a short, title-free summary for settings. */
    fun cacheSummary(): String {
        val mb = artworkDisk.sizeBytes() / (1024.0 * 1024.0)
        val names = providers.associate { it.info.id to it.info.displayName }
        val diag = controller.diagnostics()
        return "Cached: %.1f MB artwork · %d lookups\n".format(mb, queryCache.size) + diag.summary { names[it] ?: it }
    }

    /**
     * Pure platform reachability/power snapshot for lifecycle-owned media refresh.
     * No provider calls, torrent/network mutation or preference writes.
     */
    fun currentNetworkState(): MediaNetworkState = networkState()

    private fun networkState(): MediaNetworkState {
        val caps = app.defaultNetworkCapabilities()
        val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
        val saver = app.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        return MediaNetworkState(online, metered, saver)
    }

    companion object {
        @Volatile private var instance: ChunksMedia? = null
        fun get(context: Context): ChunksMedia = instance ?: synchronized(this) {
            instance ?: ChunksMedia(context).also { instance = it }
        }
    }
}

/**
 * Integration point for host screens: provide a controller (normally `ChunksMedia.get(ctx).controller`)
 * high in the tree. When absent, components fall back to name-only category art without any I/O.
 */
val LocalTransferMediaController = staticCompositionLocalOf<TransferMediaController?> { null }

/** The activity-lifetime inventory owner; null when a screen is composed without one (tests). */
// Dynamic, not static: the value changes once (null -> host) after the first composition, and
// only the screens that read it may recompose; the rest of the activity content must not.
val LocalMediaInventoryHost = androidx.compose.runtime.compositionLocalOf<MediaInventoryHost?> { null }

/**
 * Owns one [MediaInventoryHost] for the lifetime of the enclosing composition (the activity
 * content), provides it to descendants, and runs the sparse connectivity/retry heartbeat and
 * the privacy-generation revocation that previously lived only inside the Transfers screen.
 * Composition itself does no I/O: the host is created in an effect, the network snapshot is
 * read off the main thread, and no provider call happens here.
 */
@androidx.compose.runtime.Composable
fun ProvideMediaInventoryHost(
    /** Read inside an effect only: a lifecycle or policy change must not recompose the activity content. */
    privacyEpoch: () -> String,
    content: @androidx.compose.runtime.Composable () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val controller = LocalTransferMediaController.current
    val graph = androidx.compose.runtime.remember(context) { ChunksMedia.get(context) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var host by androidx.compose.runtime.remember(graph, controller) {
        androidx.compose.runtime.mutableStateOf<MediaInventoryHost?>(null)
    }
    androidx.compose.runtime.DisposableEffect(graph, controller, scope) {
        val owned = controller?.let { graph.openInventoryHost(scope, it) }
        host = owned
        onDispose {
            owned?.close()
            if (host === owned) host = null
        }
    }
    val currentEpoch = androidx.compose.runtime.rememberUpdatedState(privacyEpoch)
    androidx.compose.runtime.LaunchedEffect(host) {
        val active = host ?: return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow { currentEpoch.value() }.collect { active.privacyEpoch(it) }
    }
    // One sparse foreground heartbeat for the whole activity, not per screen. Connectivity,
    // metering and power changes retry immediately; a 30-minute heartbeat notices expired
    // provider negative-cache and image-failure TTLs when nothing else changed.
    androidx.compose.runtime.LaunchedEffect(host, lifecycle) {
        val active = host ?: return@LaunchedEffect
        val changes = MediaNetworkChangeTracker()
        val heartbeat = MediaInventoryRetryHeartbeat()
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val net = withContext(Dispatchers.IO) { graph.currentNetworkState() }
                val networkChanged = changes.changedAfterFirstObservation(net)
                val retryDue = heartbeat.shouldRefresh(android.os.SystemClock.elapsedRealtime())
                if (networkChanged || retryDue) active.refresh()
                delay(10_000)
            }
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalMediaInventoryHost provides host, content = content)
}

/**
 * Observe one transfer's media state. Pure local reads; never starts a network lookup unless the
 * user enabled automatic identification. Safe for LazyColumn rows (bounded state cache).
 */
@Composable
fun rememberTransferMedia(key: MediaTransferKey, name: String, files: List<MediaFileHint> = emptyList(),
                          controller: TransferMediaController? = LocalTransferMediaController.current): State<TransferMediaUiState> {
    if (controller == null) {
        return remember(key, name, files) { mutableStateOf(TransferMediaUiState(key, MediaRecognizer.recognize(name, files))) }
    }
    val authorized = remember(controller, key) { java.util.concurrent.atomic.AtomicBoolean(false) }
    val isAuthorized = remember(authorized) { { authorized.get() } }
    val flow = remember(controller, key, name, files) { controller.observe(key, name, files, isAuthorized) }
    androidx.compose.runtime.DisposableEffect(controller, key) {
        authorized.set(true)
        controller.refreshAutomatic(key)
        onDispose { authorized.set(false); controller.stopObserving(key, isAuthorized) }
    }
    return flow.collectAsState()
}

/** Confirmed, non-adult assignments by exact transfer, refreshed off the main thread on change. */
@Composable
fun rememberConfirmedMediaAssignments(): State<Map<MediaTransferKey, TransferMediaAssignment>> =
    rememberMediaProjection(LocalTransferMediaController.current?.confirmedAssignmentView)

/** Chosen or confirmed categories by exact transfer, refreshed off the main thread on change. */
@Composable
fun rememberChosenMediaKinds(): State<Map<MediaTransferKey, MediaKind>> =
    rememberMediaProjection(LocalTransferMediaController.current?.chosenKindView)

/** Kinds recognized from transfers' own file lists (with the name each was made for), refreshed as evidence arrives. */
@Composable
fun rememberFileInformedKinds(): State<Map<MediaTransferKey, Pair<String, MediaKind>>> =
    rememberMediaProjection(LocalTransferMediaController.current?.fileKindView)

/**
 * Confirmed match titles for list search, refreshed off the main thread whenever an assignment
 * changes. Empty without a controller (tests, previews) — search then matches names only.
 */
@Composable
fun rememberMediaSearchTitles(): State<Map<MediaTransferKey, String>> =
    rememberMediaProjection(LocalTransferMediaController.current?.searchTitleView)

@Composable
private fun <T> rememberMediaProjection(view: StateFlow<Map<MediaTransferKey, T>>?): State<Map<MediaTransferKey, T>> =
    if (view == null) remember { mutableStateOf(emptyMap()) }
    else key(view) { view.collectAsState() }
