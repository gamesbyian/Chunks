package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.AppNoticeChannel
import io.github.gamesbyian.chunks.openNotificationSettings
import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.GlyphLabel
import io.github.gamesbyian.chunks.R
import io.github.gamesbyian.chunks.exactValues
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import io.github.gamesbyian.chunks.SecurePasswordInput
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import io.github.gamesbyian.chunks.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import io.github.gamesbyian.chunks.ChunksSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.ExternalAddSource
import io.github.gamesbyian.chunks.DownloadSignIn
import io.github.gamesbyian.chunks.SelectableInformation
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.rememberInformationClipboard
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Discover (D-DISCOVERY-20261029): the Enable Discovery master switch, user-added
 * RSS/Atom feeds refreshed manually or through an approved schedule, and deduplicated,
 * attributed results. Choosing a result only opens the one existing Add review with
 * that magnet or .torrent link, exactly like an Android share; reading a feed never
 * adds or starts anything.
 */
@Composable
internal fun DiscoverScreen(
    onBack: () -> Unit,
    onReviewAdd: (ExternalAddSource) -> Unit,
    fetcherFactory: (DiscoveryGate) -> DiscoveryFeedFetcher = { DiscoveryFeedFetcher(it) },
    storeFactory: (android.content.Context) -> FeedSubscriptionStore = DiscoveryRuntime::sources,
    filterStoreFactory: (android.content.Context) -> DiscoverySavedFilterStore = DiscoveryRuntime::filters,
    searchStoreFactory: (android.content.Context) -> DiscoverySavedFilterStore = DiscoveryRuntime::searches,
    syncWatch: (android.content.Context) -> Unit = { DiscoveryWatch.sync(it) },
    clock: () -> Long = System::currentTimeMillis,
    prowlarrFactory: (DiscoveryGate) -> ProwlarrClient = { ProwlarrClient(it) },
    qBittorrentProfiles: List<io.github.gamesbyian.chunks.RememberedRemoteProtocolProfiles.Profile> = emptyList()
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var gate by remember { mutableStateOf<DiscoveryGate?>(null) }
    val enabled = gate?.enabled == true
    val changingEnabled = DiscoveryResults.changingEnabled.value
    var selectionTicket by remember { mutableStateOf<DiscoveryGate.Ticket?>(null) }
    val activeSelection = selectionTicket?.takeIf { !changingEnabled && gate?.stillAllowed(it) == true }
    BackHandler { if (activeSelection != null) selectionTicket = null else onBack() }
    var searchIds by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var savingSearchIds by remember { mutableStateOf(false) }
    var searchScopeMessage by remember { mutableStateOf<String?>(null) }
    var showFilterHelp by rememberSaveable { mutableStateOf(false) }
    var store by remember { mutableStateOf<FeedSubscriptionStore?>(null) }
    var seen by remember { mutableStateOf<DiscoverySeenStore?>(null) }
    var subscriptions by remember { mutableStateOf<List<FeedSubscription>?>(null) }
    var signInUpdating by remember { mutableStateOf<Set<String>>(emptySet()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var filterText by rememberSaveable { mutableStateOf("") }
    var showHidden by rememberSaveable { mutableStateOf(false) }
    var matchesOnly by remember { mutableStateOf(false) }
    var hideSeen by rememberSaveable { mutableStateOf(false) }
    var groupFilter by rememberSaveable { mutableStateOf(ListingGroupFilter.ALL) }
    var sourceFilter by rememberSaveable { mutableStateOf(DiscoverySourceFilter.ALL) }
    var sort by rememberSaveable { mutableStateOf(DiscoverSort.NEWEST) }
    var queryText by rememberSaveable { mutableStateOf("") }
    var seenRevision by remember { mutableStateOf(0) }
    var filterStore by remember { mutableStateOf<DiscoverySavedFilterStore?>(null) }
    var savedFilters by remember { mutableStateOf<List<String>>(emptyList()) }
    var searchStore by remember { mutableStateOf<DiscoverySavedFilterStore?>(null) }
    var savedSearches by remember { mutableStateOf<List<String>>(emptyList()) }
    var watch by remember { mutableStateOf<DiscoveryWatchStore.Settings?>(null) }
    var watchSourceChanging by remember { mutableStateOf(false) }
    var searchWatchReview by remember(enabled, queryText, searchIds, subscriptions, savedSearches) { mutableStateOf<Pair<FeedSubscription, String>?>(null) }
    var lastWatchCheck by remember { mutableStateOf<Long?>(null) }
    var watchStates by remember { mutableStateOf<Map<String, DiscoveryWatchPolicy.FeedState>>(emptyMap()) }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            val g = DiscoveryRuntime.gate(context)
            val s = storeFactory(context)
            Triple(g, s, s.list()) to DiscoveryRuntime.seen(context).also { it.size }
        }
        gate = loaded.first.first
        val loadedStore = loaded.first.second
        val savedIds = withContext(Dispatchers.IO) { loadedStore.searchSelection() }
        if (savedIds != null) searchIds = ArrayList(searchIds?.filter { it in savedIds } ?: savedIds)
        store = loadedStore; subscriptions = loaded.first.third
        seen = loaded.second
        val filters = withContext(Dispatchers.IO) { filterStoreFactory(context).let { it to it.list() } }
        filterStore = filters.first; savedFilters = filters.second
        val searches = withContext(Dispatchers.IO) { searchStoreFactory(context).let { it to it.list() } }
        searchStore = searches.first; savedSearches = searches.second
        withContext(Dispatchers.IO) {
            val w = DiscoveryWatchStore(context)
            // Background checks are not kept across a phone restart; opening Discover schedules them again.
            runCatching { syncWatch(context) }
            Triple(w.settings(), w.lastCheckMillis, w.states())
        }.let { watch = it.first; lastWatchCheck = it.second; watchStates = it.third }
    }

    fun saveWatch(next: DiscoveryWatchStore.Settings) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                DiscoveryWatchStore(context).setWatchSchedule(next.enabled, next.intervalMinutes).also { runCatching { syncWatch(context) } }
            }
            watch = withContext(Dispatchers.IO) { DiscoveryWatchStore(context).settings() }
            notice = if (ok) null else tr("common.the_background_check_setting_could_not_be",
                "The background check setting could not be saved.")
        }
    }

    fun setSourceWatched(sub: FeedSubscription, checked: Boolean) {
        val subscriptions = store ?: return
        val source = subscriptions.ticket(sub) ?: return
        if (watchSourceChanging || !source.current || sub.id in signInUpdating) return
        watchSourceChanging = true
        scope.launch {
            try {
                val (saved, observed) = withContext(Dispatchers.IO) {
                    val ids = subscriptions.list().filter { it.kind == FeedSubscription.Kind.FEED }.mapTo(mutableSetOf()) { it.id }
                    val settings = DiscoveryWatchStore(context)
                    val committed = settings.setSourceWatched(sub.id, ids, checked) { source.current }
                    syncWatch(context)
                    committed to settings.settings()
                }
                watch = observed
                notice = if (saved) null else tr("discovery.discover_screen.the_watched_source_change_could_not_be",
                    "The watched-source change could not be confirmed.")
            } finally { watchSourceChanging = false }
        }
    }

    fun setSourceAlertFilter(sub: FeedSubscription, selected: String?) {
        val subscriptions = store ?: return
        val source = subscriptions.ticket(sub) ?: return
        val g = gate ?: return
        val permission = g.begin() ?: return
        val savedOwner = filterStore ?: return
        if (watchSourceChanging || sub.id in signInUpdating || DiscoveryResults.changingEnabled.value) return
        watchSourceChanging = true
        scope.launch {
            try {
                val (saved, observed) = withContext(Dispatchers.IO) {
                    val ids = subscriptions.list().filter { it.kind == FeedSubscription.Kind.FEED }.mapTo(mutableSetOf()) { it.id }
                    val settings = DiscoveryWatchStore(context)
                    val currentFilter = selected == null || selected == DiscoveryWatchPolicy.ANY_NEW_ITEM ||
                        savedOwner.list().any { DiscoveryWatchPolicy.filterIdentity(it) == selected }
                    val committed = currentFilter && settings.setSourceAlertFilter(sub.id, ids, selected) {
                        source.current && g.stillAllowed(permission)
                    }
                    committed to settings.settings()
                }
                watch = observed
                notice = if (saved) null else tr("discovery.discover_screen.the_feeds_alert_filter_could_not_be",
                    "The feed’s alert filter could not be confirmed.")
            } finally { watchSourceChanging = false }
        }
    }

    fun changeSavedSearch(add: Boolean, text: String) {
        val s = searchStore ?: return
        scope.launch {
            val (status, settings) = withContext(Dispatchers.IO) {
                val watchStore = DiscoveryWatchStore(context)
                val message = if (add) when (val saved = s.add(text)) {
                    DiscoverySavedFilterStore.Saved.Persisted -> null
                    DiscoverySavedFilterStore.Saved.MemoryOnly ->
                        tr("discovery.discover_screen.this_search_could_not_be_saved_securely",
                            "This search could not be saved securely, so it is kept only until Chunks closes.")
                    is DiscoverySavedFilterStore.Saved.Refused -> saved.message
                } else {
                    val retired = watchStore.retireSearch(DiscoveryWatchPolicy.filterIdentity(text)) { s.remove(text) }
                    if (retired) null else tr("discovery.discover_screen.the_saved_search_or_its_background_check",
                        "The saved search or its background check could not be removed.")
                }
                if (!add) syncWatch(context)
                message to watchStore.settings()
            }
            savedSearches = withContext(Dispatchers.IO) { s.list() }
            watch = settings
            if (!add) {
                val queryId = DiscoveryWatchPolicy.filterIdentity(text)
                DiscoveryResults.watchedSearches.filterValues { ScheduledIndexerSearch.parse(it.queryId)?.wordsId == queryId }.keys.forEach(DiscoveryResults::clearWatchedSearch)
            }
            notice = status
        }
    }

    fun changeSearchWatch(sub: FeedSubscription, query: String?, category: Int? = null) {
        if (watchSourceChanging) return
        val g = gate ?: return
        val permission = g.begin() ?: return
        val roster = store ?: return
        val source = roster.ticket(sub) ?: return
        val savedOwner = searchStore ?: return
        watchSourceChanging = true
        scope.launch {
            try {
                val (saved, settings) = withContext(Dispatchers.IO) {
                    val watchStore = DiscoveryWatchStore(context)
                    val schedule = query?.let { ScheduledIndexerSearch(DiscoveryWatchPolicy.filterIdentity(it), category) }
                    val saved = watchStore.setSearchWatch(sub.id, schedule?.id) {
                        (query == null || (roster.confirmedIndexer(sub) && schedule?.request(sub, query) != null && query in savedOwner.confirmed())) &&
                            source.current && g.stillAllowed(permission)
                    }
                    syncWatch(context)
                    saved to watchStore.settings()
                }
                watch = settings
                DiscoveryResults.clearWatchedSearch(sub.id)
                searchWatchReview = null
                notice = if (saved) null else tr("discovery.discover_screen.the_saved_search_check_could_not_be",
                    "The saved search check could not be confirmed.")
            } finally { watchSourceChanging = false }
        }
    }

    fun changeSavedFilter(add: Boolean, text: String) {
        val s = filterStore ?: return
        scope.launch {
            val message = withContext(Dispatchers.IO) {
                if (add) when (val saved = s.add(text)) {
                    DiscoverySavedFilterStore.Saved.Persisted -> null
                    DiscoverySavedFilterStore.Saved.MemoryOnly ->
                        tr("discovery.discover_screen.this_filter_could_not_be_saved_securely",
                            "This filter could not be saved securely, so it is kept only until Chunks closes.")
                    is DiscoverySavedFilterStore.Saved.Refused -> saved.message
                } else if (s.remove(text)) null else tr("discovery.discover_screen.the_saved_filter_could_not_be_removed",
                    "The saved filter could not be removed.")
            }
            savedFilters = withContext(Dispatchers.IO) { s.list() }
            notice = message
        }
    }

    fun setEnabled(on: Boolean) {
        val g = gate ?: return
        if (DiscoveryResults.changingEnabled.value) return
        DiscoveryResults.changingEnabled.value = true
        if (!on) DiscoveryResults.clear()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // A user-approved switch change must finish even if Discover closes mid-save.
            withContext(NonCancellable) {
                try {
                    val saved = withContext(Dispatchers.IO) { g.setEnabled(on) }
                    if (!on) DiscoveryResults.clear()
                    withContext(Dispatchers.IO) { runCatching { syncWatch(context) } }
                    notice = when {
                        !saved && on -> tr("discovery.discover_screen.discovery_could_not_be_turned_on_because",
                            "Discovery could not be turned on because the setting could not be saved.")
                        !saved -> tr("discovery.discover_screen.discovery_is_off_now_but_the_setting",
                            "Discovery is off now, but the setting could not be saved; it may be on again after a restart.")
                        else -> null
                    }
                } finally {
                    DiscoveryResults.changingEnabled.value = false
                }
            }
        }
    }

    fun request(
        sub: FeedSubscription,
        url: String,
        requests: DiscoveryRequests,
        previous: FeedRefreshState.Updated? = null,
        query: String? = null, category: Int? = null
    ) {
        val g = gate ?: return
        if (DiscoveryResults.changingEnabled.value) return
        val source = store?.ticket(sub) ?: return
        val filters = filterStore
        val reviewed = seen
        requests.start(scope, g, sub.id, previous, source, restore = { result ->
            if (filters == null || reviewed == null) emptySet() else withContext(Dispatchers.IO) {
                DiscoveryWatchStore(context).foregroundMatches(sub, query, result, filters::list, category, reviewed::isSeen)
            }
        }) { ticket, active ->
            withContext(Dispatchers.IO) { fetcherFactory(g).refresh(url, ticket, source.source, active = active) }
        }
    }

    fun refresh(sub: FeedSubscription) {
        if (sub.id in signInUpdating || DiscoveryResults.feeds.isRunning(sub.id)) return
        val previous = when (val s = DiscoveryResults.states[sub.id].fromCurrentSource(sub)) {
            is FeedRefreshState.Updated -> s
            is FeedRefreshState.Failed -> s.previous
            else -> null
        }
        request(sub, sub.url, DiscoveryResults.feeds, previous)
    }

    val subs = subscriptions.orEmpty()
    val indexers = subs.filter { it.kind == FeedSubscription.Kind.TORZNAB && it.apiKey != null }
    fun selectedNow() = indexers.filter { searchIds?.contains(it.id) != false }
    val selectedIndexers = selectedNow()

    fun search(query: String, page: IndexerPage? = null) {
        if (gate?.enabled != true || DiscoveryResults.changingEnabled.value) return
        if (savingSearchIds || selectedIndexers.isEmpty() || selectedNow() != selectedIndexers) return
        val words = IndexerQuery.read(query)
        if (page != null && (words == null || selectedIndexers.any { !page.supports(it) })) return
        val reviewedQuery = query.trim()
        DiscoveryResults.startSearch(reviewedQuery, page)
        if (words == null) return
        selectedIndexers.forEach { sub ->
            val url = (if (page == null) sub.searchUrl(words) else page.request(sub, words)) ?: return@forEach
            request(sub, url, DiscoveryResults.searches, query = reviewedQuery.takeIf { page == null })
        }
    }

    val activeQuery = DiscoveryResults.searchQuery.value
    val allRows = remember(subs, searchIds, activeQuery, store?.revision, DiscoveryResults.states.toMap(), DiscoveryResults.searchStates.toMap()) {
        if (activeQuery != null) DiscoveryResults.rows(selectedIndexers, DiscoveryResults.searchStates)
        else DiscoveryResults.rows(subs.filter { it.kind == FeedSubscription.Kind.FEED }, DiscoveryResults.states)
    }
    val filter = remember(filterText) { DiscoveryFilter.parse(filterText) }
    // "Now" for age: terms, re-read whenever the results or the filter change.
    val now = remember(allRows, filter) { clock() }
    val seenStore = seen
    val canFilterMatches = activeQuery == null || allRows.any { row -> row.listings.any { it.watchMatch } }
    val watchOnly = matchesOnly && canFilterMatches
    val providers = if (activeQuery == null) subs.filter { it.kind == FeedSubscription.Kind.FEED } else selectedIndexers
    var providerId by remember(activeQuery, providers) { mutableStateOf<String?>(null) }
    var latestOnly by remember(activeQuery) { mutableStateOf(false) }
    val (shownRows, explanations, hiddenListings) = remember(allRows, filter, now, watchOnly, hideSeen, seenRevision, seenStore,
        sort, sourceFilter, providerId, latestOnly, groupFilter) {
        DiscoveryResults.filterRows(allRows, filter, now, sort, providerId, latestOnly, watchOnly, sourceFilter, groupFilter) {
            hideSeen && seenStore?.isSeen(it.reviewKey) == true
        }
    }

    fun saveSource(label: String, url: String, kind: FeedSubscription.Kind, apiKey: String?,
                   signIn: DownloadSignIn?, done: () -> Unit) {
        val s = store ?: return
        scope.launch {
            val saved = withContext(Dispatchers.IO) { s.add(label, url, kind = kind, apiKey = apiKey, signIn = signIn) }
            notice = when (saved) {
                is FeedSubscriptionStore.Saved.Persisted -> null
                is FeedSubscriptionStore.Saved.MemoryOnly ->
                    tr("discovery.discover_screen.this_feed_could_not_be_saved_securely",
                        "This feed could not be saved securely, so it is kept only until Chunks closes.")
                is FeedSubscriptionStore.Saved.Refused -> saved.message
            }
            if (saved !is FeedSubscriptionStore.Saved.Refused) done()
            subscriptions = withContext(Dispatchers.IO) { s.list() }
        }
    }

    val sourcesLoaded = subscriptions != null
    // A lazy result can leave composition while the same reviewed listings
    // remain current. Keep transient comparison state with the screen and
    // bind it to the exact displayed row, including each listing's authority.
    val comparisons = remember(sourcesLoaded, enabled) { mutableStateMapOf<String, ListingComparison>() }
    val displayedRows by rememberUpdatedState(remember(shownRows) { shownRows.associateBy(DiscoverRow::key) })
    LaunchedEffect(shownRows, sourcesLoaded, enabled) {
        comparisons.entries.toList().forEach { (key, comparison) ->
            if (displayedRows[key] != comparison.row) comparisons.remove(key)
        }
    }
    // Loading and privacy changes replace the list's available sections. Start at the heading
    // when that happens so measured positions cannot refer to the previous sections.
    key(sourcesLoaded, enabled) {
    LazyColumn(Modifier.fillMaxSize().testTag("chunks.discover"), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "section:heading") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = {
                    if (activeSelection != null) selectionTicket = null else onBack()
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back", "Back")) }
                Text(tr("common.discover", "Discover"), style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = enabled, enabled = gate != null && !changingEnabled, role = Role.Switch, onValueChange = ::setEnabled
                ).testTag("chunks.discover.enabled"), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("discovery.discover_screen.enable_discovery", "Enable Discovery"), Modifier.weight(1f), fontWeight = FontWeight.Bold)
                    ChunksSwitch(identity = "discovery", checked = enabled, onCheckedChange = null)
                }
                Text(if (enabled)
                    tr("discovery.discover_screen.refresh_or_search_manually_or_enable_background",
                        "Refresh or search manually, or enable background checks below. Choosing a result opens Add for review.")
                else
                    tr("discovery.discover_screen.discovery_is_off_chunks_makes_no_feed",
                        "Discovery is off. Chunks makes no feed or search requests. Saved feeds stay saved but are not read."),
                    style = MaterialTheme.typography.bodyMedium)
                if (!enabled && qBittorrentProfiles.isNotEmpty()) Text(tr("native_discovery.rules_continue",
                    "Rules you set up on qBittorrent can still run there. Change them on that client to stop them."),
                    style = MaterialTheme.typography.bodySmall)
                notice?.let {
                    Text(it, color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        }
        if (!sourcesLoaded) { item(key = "section:loading") { Text(tr("common.loading", "Loading…")) }; return@LazyColumn }
        if (enabled && !changingEnabled && activeSelection == null && qBittorrentProfiles.isNotEmpty()) {
            item(key = "section:native-discovery") { gate?.let { NativeDiscoverySection(it, qBittorrentProfiles) } }
        }
        if (enabled && !changingEnabled && activeSelection == null) item(key = "section:release") {
            gate?.let { PublicReleaseReview(it, onReviewAdd) }
        }
        if (enabled && !changingEnabled && activeSelection == null) item(key = "section:manifest") {
            gate?.let { owner ->
                PublicManifestReview(owner, onReviewAdd, watch?.takeUnless { watchSourceChanging }) { address ->
                    saveSource("", address, FeedSubscription.Kind.FEED, null, null) {
                        if (notice == null) notice = tr("discovery.discover_screen.subscription_saved_in_feeds",
                            "Subscription saved in Feeds.")
                    }
                }
            }
        }
        item(key = "section:feeds") {
            FeedsSection(subs, enabled, signInUpdating, watch, watchSourceChanging, ::setSourceWatched,
                savedFilters, ::setSourceAlertFilter, gate = gate,
                sourceTicket = { source -> if (source.id in signInUpdating) null else store?.ticket(source) },
                onRefresh = ::refresh, onRemove = { sub ->
                val s = store ?: return@FeedsSection
                DiscoveryResults.clearWatchedSearch(sub.id)
                DiscoveryResults.feeds.retire(sub.id)
                DiscoveryResults.searches.retire(sub.id)
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    withContext(NonCancellable) {
                        val (removed, current, settings) = withContext(Dispatchers.IO) {
                            val watchStore = DiscoveryWatchStore(context)
                            val removal = s.remove(sub.id)
                            val retired = watchStore.retireSearchSources(setOf(sub.id))
                            syncWatch(context)
                            Triple(removal && retired, s.list(), watchStore.settings())
                        }
                        DiscoveryResults.states.remove(sub.id)
                        DiscoveryResults.searchStates.remove(sub.id)
                        subscriptions = current
                        watch = settings
                        notice = if (removed) null else tr("discovery.discover_screen.the_source_or_its_scheduled_search_could",
                            "The source or its scheduled search could not be removed.")
                    }
                }
            }, onAdd = ::saveSource, onReplaceKey = { sub, key, done ->
                val s = store ?: return@FeedsSection
                DiscoveryResults.searches.retire(sub.id)
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    withContext(NonCancellable) {
                        val (saved, current, settings) = withContext(Dispatchers.IO) {
                            val watches = DiscoveryWatchStore(context)
                            val result = watches.replaceIndexerKey(s, sub, key)
                            syncWatch(context)
                            Triple(result, s.list(), watches.settings())
                        }
                        DiscoveryResults.clearWatchedSearch(sub.id)
                        watch = settings
                        notice = when (saved) {
                            is FeedSubscriptionStore.Saved.Persisted -> tr("discovery.discover_screen.the_key_for_was_replaced",
                                "The key for {subLabel} was replaced.",
                                sub.label)
                            is FeedSubscriptionStore.Saved.MemoryOnly ->
                                tr("discovery.discover_screen.the_new_key_is_active_until_chunks",
                                    "The new key is active until Chunks closes. Its replacement on disk could not be confirmed.")
                            is FeedSubscriptionStore.Saved.Refused -> saved.message
                        }
                        if (saved !is FeedSubscriptionStore.Saved.Refused) {
                            done()
                        }
                        subscriptions = current
                    }
                }
            }, onChangeSignIn = { sub, signIn, done ->
                val s = store ?: return@FeedsSection
                if (sub.id in signInUpdating) return@FeedsSection
                signInUpdating = signInUpdating + sub.id
                DiscoveryResults.feeds.retire(sub.id)
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    withContext(NonCancellable) {
                        try {
                            val (saved, current) = withContext(Dispatchers.IO) { s.changeFeedSignIn(sub, signIn) to s.list() }
                            val replacement = current.singleOrNull { it.id == sub.id }
                            if (replacement == null || DiscoveryResults.states[sub.id].fromCurrentSource(replacement) == null)
                                DiscoveryResults.states.remove(sub.id)
                            subscriptions = current
                            notice = when (saved) {
                                is FeedSubscriptionStore.Saved.Persisted -> if (signIn == null)
                                    tr("discovery.discover_screen.sign_in_removed_reads_for_this_feed",
                                        "Sign-in removed. Reads for this feed are held until it is reconnected.")
                                    else tr("discovery.discover_screen.the_sign_in_for_was_saved",
                                        "The sign-in for {subLabel} was saved.",
                                        sub.label)
                                is FeedSubscriptionStore.Saved.MemoryOnly ->
                                    tr("discovery.discover_screen.the_sign_in_changed_for_this_session",
                                        "The sign-in changed for this session. Chunks could not confirm the change on disk.")
                                is FeedSubscriptionStore.Saved.Refused -> saved.message
                            }
                            if (saved !is FeedSubscriptionStore.Saved.Refused) done()
                        } finally {
                            signInUpdating = signInUpdating - sub.id
                        }
                    }
                }
            }, clock = clock)
        }
        item(key = "section:prowlarr") {
            ProwlarrConnectSection(enabled = enabled && !changingEnabled,
                check = { base, key -> gate?.let { prowlarrFactory(it).check(base, key) } ?: ProwlarrCheck.Stopped },
                import = { verified, picked ->
                    val s = store ?: return@ProwlarrConnectSection tr("common.the_indexers_could_not_be_added",
                        "The indexers could not be added.")
                    val outcome = verified.saveSelected(s, picked, clock())
                        ?: return@ProwlarrConnectSection tr("discovery.discover_screen.discovery_changed_read_the_indexers_again_before",
                            "Discovery changed. Read the indexers again before adding them.")
                    scope.launch { subscriptions = withContext(Dispatchers.IO) { s.list() } }
                    ProwlarrImport.describe(outcome)
                }, savedSources = subs, checkSaved = saved@{ source ->
                    val s = store ?: return@saved ProwlarrCheck.Refused(ProwlarrClient.SOURCE_CHANGED)
                    s.list()
                    val ticket = s.ticket(source) ?: return@saved ProwlarrCheck.Refused(ProwlarrClient.SOURCE_CHANGED)
                    gate?.let { prowlarrFactory(it).checkSaved(ticket) } ?: ProwlarrCheck.Stopped
                }, disconnect = revoke@{ review ->
                    val s = store ?: return@revoke FeedSubscriptionStore.DisconnectResult.UNCONFIRMED
                    withContext(NonCancellable) {
                        val (result, current, settings) = withContext(Dispatchers.IO) {
                            val watchStore = DiscoveryWatchStore(context)
                            val revoked = s.disconnectProwlarr(review)
                            val retired = revoked == FeedSubscriptionStore.DisconnectResult.CHANGED ||
                                watchStore.retireSearchSources(review.sources.map { it.id }.toSet())
                            syncWatch(context)
                            Triple(if (retired) revoked else FeedSubscriptionStore.DisconnectResult.UNCONFIRMED,
                                s.list(), watchStore.settings())
                        }
                        if (result != FeedSubscriptionStore.DisconnectResult.CHANGED) review.sources.forEach { source ->
                            DiscoveryResults.clearWatchedSearch(source.id)
                            DiscoveryResults.searches.retire(source.id)
                        }
                        subscriptions = current
                        watch = settings
                        result
                    }
                })
        }
        if (!enabled) return@LazyColumn
        val currentWatch = watch
        if (currentWatch != null && (subs.any { it.kind == FeedSubscription.Kind.FEED } || indexers.isNotEmpty())) item(key = "section:watch") {
            BackgroundChecksSection(currentWatch, lastWatchCheck, (subs + indexers).distinctBy { it.id }.mapNotNull { source ->
                watchStates[source.id]?.let { state ->
                    io.github.gamesbyian.chunks.retryLine(state.failures, state.issue, state.nextDueMillis)?.let { "${source.label}: $it" }
                }
            }, ::saveWatch)
        }
        val intakeGate = gate
        if (intakeGate != null && subs.any { it.kind == FeedSubscription.Kind.FEED }) item(key = "section:auto-intake") {
            FeedAutoIntakeSection(intakeGate, subs.filter { it.kind == FeedSubscription.Kind.FEED }, savedFilters)
        }
        if (currentWatch != null) items(subs.filter { it.kind == FeedSubscription.Kind.TORZNAB &&
                it.apiKey == null && it.id in currentWatch.searches }, key = { "held-search:${it.id}" }) { sub ->
            OutlinedButton(onClick = { changeSearchWatch(sub, null) }, enabled = !watchSourceChanging,
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.stop_scheduled_search_on",
                    "Stop scheduled search on {subLabel}",
                    sub.label)) }
        }
        if (indexers.isNotEmpty()) item(key = "section:indexers") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("discovery.discover_screen.search_indexers", "Search indexers"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    indexers.forEach { sub ->
                        val selected = sub in selectedIndexers
                        FilterChip(selected = selected, onClick = {
                            val ids = selectedNow().map { it.id }
                            searchIds = ArrayList(if (sub.id in ids) ids - sub.id else ids + sub.id)
                            searchScopeMessage = null
                            DiscoveryResults.clearSearch()
                        }, enabled = !changingEnabled && !savingSearchIds, label = { Text("${sub.label} · ${sub.host}") },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.search_source"))
                    }
                }
                Text(tr("discovery.discover_screen.remember_which_indexers_to_use_for_manual",
                    "Remember which indexers to use for manual searches. New indexers stay unselected after saving. Scheduled " +
                    "searches are separate."),
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = !changingEnabled && !savingSearchIds, modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        val g = gate ?: return@OutlinedButton
                        val ticket = g.begin() ?: return@OutlinedButton
                        val owner = store ?: return@OutlinedButton
                        if (savingSearchIds || selectedNow() != selectedIndexers) return@OutlinedButton
                        val ids = selectedIndexers.mapTo(linkedSetOf()) { it.id }
                        searchIds = ArrayList(ids)
                        savingSearchIds = true
                        searchScopeMessage = null
                        scope.launch {
                            try {
                                val saved = withContext(Dispatchers.IO) {
                                    var committed = false
                                    g.publishIfAllowed(ticket) {
                                        committed = owner.rememberSearchSelection(indexers, ids)
                                    }
                                    committed
                                }
                                if (g.stillAllowed(ticket)) searchScopeMessage = if (saved)
                                    tr("discovery.discover_screen.saved_search_destinations_selected",
                                        "Saved search destinations · {idsCount} selected",
                                        ids.size)
                                else tr("discovery.discover_screen.could_not_confirm_saved_destinations_check_the",
                                    "Could not confirm saved destinations. Check the selection when you reopen Discover.")
                            } finally { savingSearchIds = false }
                        }
                    }) { Text(tr("discovery.discover_screen.remember_selected_indexers", "Remember selected indexers")) }
                searchScopeMessage?.let { Text(it) }
                OutlinedTextField(value = queryText, onValueChange = { queryText = it.take(FeedSubscription.MAX_QUERY) },
                    label = { Text(tr("discovery.discover_screen.search_indexers", "Search indexers")) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("chunks.discover.query"))
                Text(if (selectedIndexers.isEmpty()) tr("discovery.discover_screen.choose_at_least_one_indexer_to_search",
                    "Choose at least one indexer to search.")
                    else tr("discovery.discover_screen.your_search_words_are_sent_to",
                        "Your search words are sent to {distinct}.",
                        selectedIndexers.map { it.host }.distinct().joinToString(", ")),
                    style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(onClick = { search(queryText) }, enabled = !savingSearchIds && queryText.isNotBlank() && selectedIndexers.isNotEmpty(),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.search")) { GlyphLabel(R.drawable.chunks_glyph_search, tr("common.search",
                            "Search")) }
                    if (activeQuery != null) OutlinedButton(onClick = DiscoveryResults::clearSearch, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.clear_search",
                        "Clear search")) }
                    val typed = DiscoverySavedFilterStore.normalize(queryText)
                    if (typed != null && typed !in savedSearches) OutlinedButton(onClick = { changeSavedSearch(true, typed) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.save_search")) { Text(tr("discovery.discover_screen.save_this_search",
                            "Save this search")) }
                    if (typed != null && typed in savedSearches) OutlinedButton(onClick = { changeSavedSearch(false, typed) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.remove_search")) { Text(tr("discovery.discover_screen.remove_saved_search",
                            "Remove saved search")) }
                }
                IndexerPageControls(queryText, selectedIndexers, !savingSearchIds) { search(queryText, it) }
                if (savedSearches.isNotEmpty()) {
                    Text(tr("discovery.discover_screen.tap_a_saved_search_to_run_it",
                        "Tap a saved search to run it. Background checks need a separate review."), style = MaterialTheme.typography.bodySmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        savedSearches.forEach { saved ->
                            androidx.compose.material3.FilterChip(selected = activeQuery == saved && DiscoveryResults.requestedPage.value == null,
                                onClick = { queryText = saved; search(saved) },
                                enabled = !savingSearchIds && selectedIndexers.isNotEmpty(),
                                label = { Text(tr("discovery.discover_screen.search", "Search: {saved}", saved)) },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.saved_search"))
                        }
                    }
                }
                if (currentWatch != null) {
                    val typed = DiscoverySavedFilterStore.normalize(queryText)?.takeIf { it in savedSearches }
                    for (sub in indexers) {
                        val queryId = currentWatch.searches[sub.id]
                        val schedule = queryId?.let(ScheduledIndexerSearch::parse)
                        val scheduled = savedSearches.firstOrNull { DiscoveryWatchPolicy.filterIdentity(it) == schedule?.wordsId }
                        if (scheduled != null && schedule != null) {
                            Text(tr("discovery.discover_screen.saved_check_on",
                                "Saved check on {subLabel}: {scheduled}{category}",
                                sub.label, scheduled, (schedule.category?.let { tr("common.category",
                                " · Category {value}",
                                it) } ?: "")), style = MaterialTheme.typography.bodySmall)
                            val checked = DiscoveryResults.watchedSearches[sub.id]
                            if (sub !in selectedIndexers) {
                                Text(tr("discovery.discover_screen.select_this_indexer_above_to_view_or",
                                    "Select this indexer above to view or recheck its results."))
                            } else if (checked != null && checked.queryId == queryId && checked.update.authority?.current != false) {
                                OutlinedButton(onClick = {
                                    if (gate?.enabled == true && sub in selectedNow() && DiscoveryResults.watchedSearches[sub.id] === checked &&
                                        checked.update.authority?.current != false) {
                                        queryText = scheduled
                                        DiscoveryResults.startSearch(scheduled, schedule.page)
                                        DiscoveryResults.searchStates[sub.id] = checked.update
                                    }
                                }, enabled = !watchSourceChanging, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text(tr("discovery.discover_screen.view_checked_results_from",
                                        "View checked results from {subLabel}",
                                        sub.label))
                                }
                            } else {
                                OutlinedButton(onClick = {
                                    if (sub !in selectedNow() || watch?.searches?.get(sub.id) != queryId ||
                                        scheduled !in savedSearches || gate?.enabled != true || savingSearchIds) return@OutlinedButton
                                    val url = schedule.request(sub, scheduled) ?: return@OutlinedButton
                                    queryText = scheduled
                                    DiscoveryResults.startSearch(scheduled, schedule.page)
                                    request(sub, url, DiscoveryResults.searches, query = scheduled, category = schedule.category)
                                }, enabled = !watchSourceChanging, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text(tr("discovery.discover_screen.check_this_search_on_now",
                                        "Check this search on {subLabel} now",
                                        sub.label))
                                }
                            }
                        }
                        ResponsiveActionGroup(maxColumns = 2) { place ->
                            if (queryId != null) OutlinedButton(onClick = { changeSearchWatch(sub, null) },
                                enabled = !watchSourceChanging, modifier = place) {
                                Text(tr("discovery.discover_screen.stop_scheduled_search_on",
                                    "Stop scheduled search on {subLabel}",
                                    sub.label))
                            }
                            if (typed != null && sub in selectedIndexers) OutlinedButton(
                                onClick = { searchWatchReview = sub to typed }, enabled = !watchSourceChanging,
                                modifier = place) { Text(tr("discovery.discover_screen.review_scheduling_on",
                                    "Review scheduling on {subLabel}",
                                    sub.label)) }
                        }
                    }
                    searchWatchReview?.takeIf { (sub, search) -> sub in selectedIndexers && typed == search }?.let { (sub, search) ->
                        val existing = currentWatch.searches[sub.id]?.let(ScheduledIndexerSearch::parse)
                        var number by remember(sub, search, existing) { mutableStateOf(existing?.category?.toString().orEmpty()) }
                        val category = number.toIntOrNull()
                        val hasWords = remember(search) { IndexerQuery.read(search) != null }
                        val valid = number.isEmpty() || (category in 1..99999 && hasWords && IndexerPage(1, category).supports(sub))
                        if ('?' !in sub.url && '#' !in sub.url) {
                            OutlinedTextField(number, { number = it }, enabled = !watchSourceChanging,
                                modifier = Modifier.testTag("chunks.discover.schedule.category"),
                                label = { Text(tr("discovery.discover_screen.scheduled_category_number_optional",
                                    "Scheduled category number, optional")) }, singleLine = true, isError = !valid)
                            Text(if (number.isEmpty()) tr("discovery.discover_screen.send_the_saved_words_without_a_category",
                                "Send the saved words without a category.")
                                else if (valid) tr("discovery.discover_screen.request_category_on_page_1_with_up",
                                    "Request category {category} on page 1 with up to 50 results. The indexer may ignore it.",
                                    category)
                                else tr("discovery.discover_screen.use_a_category_from_1_to_99999",
                                    "Use a category from 1 to 99999 or leave it blank."))
                        }
                        if (sub.id in currentWatch.searches) Text(tr("discovery.discover_screen.this_replaces_the_previous_schedule_for_this",
                            "This replaces the previous schedule for this indexer."))
                        Text(tr("discovery.discover_screen.check_for_on_at_the_first_check",
                            "Check for ‘{search}’ on {subLabel} at {host}. The first check records a baseline. Later checks find new " +
                            "items matching your saved filters.",
                            search, sub.label, sub.host),
                            style = MaterialTheme.typography.bodySmall)
                        if (!currentWatch.enabled) Text(tr("discovery.discover_screen.enable_background_checks_separately_to_start_this",
                            "Enable background checks separately to start this schedule."),
                            style = MaterialTheme.typography.bodySmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                if (valid && searchWatchReview == (sub to search) && sub in selectedNow() &&
                                    DiscoverySavedFilterStore.normalize(queryText) == search) changeSearchWatch(sub, search, category)
                            }, enabled = valid && !watchSourceChanging && !savingSearchIds,
                                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.schedule_this_saved_search",
                                    "Schedule this saved search")) }
                            OutlinedButton(onClick = { searchWatchReview = null }, enabled = !watchSourceChanging,
                                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
                        }
                    }
                }
                if (activeQuery != null) selectedIndexers.forEach { sub ->
                    val state = DiscoveryResults.searchStates[sub.id].fromCurrentSource(sub)
                    Text(sub.label + ": " + searchStatus(state), style = MaterialTheme.typography.bodySmall,
                        color = if (state is FeedRefreshState.Failed) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        }
        item(key = "section:filters") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DiscoveryResults.requestedPage.value?.let { Text(it.description) }
                Text(if (activeQuery != null) tr("discovery.discover_screen.results_for", "Results for “{activeQuery}”", activeQuery) else tr("discovery.discover_screen.results", "Results"),
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                if (shownRows.isNotEmpty() || activeSelection != null)
                    OutlinedButton(onClick = {
                        selectionTicket = if (activeSelection == null) gate?.begin() else null
                    }, enabled = !changingEnabled, modifier = Modifier.heightIn(min = 48.dp)
                        .testTag("chunks.discover.select_text").semantics {
                            stateDescription = if (activeSelection == null) tr("discovery.discover_screen.result_actions_available",
                                "Result actions available") else tr("discovery.discover_screen.selecting_result_text",
                                "Selecting result text")
                        }) { Text(if (activeSelection == null) tr("discovery.discover_screen.select_result_text", "Select result text") else tr("common.done_selecting_text",
                            "Done selecting text")) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiscoverSort.entries.forEach { option ->
                        androidx.compose.material3.FilterChip(selected = sort == option, onClick = { sort = option },
                            label = { Text(option.label) }, modifier = Modifier.heightIn(min = 48.dp))
                    }
                }
                DiscoveryProviderOptions(providers, providerId) { providerId = it }
                if (latestOnly || allRows.any { row -> row.listings.any { it.earlier } }) {
                    FilterChip(selected = latestOnly, onClick = { latestOnly = !latestOnly },
                        label = { Text(tr("discovery.discover_screen.hide_earlier_results_after_a_failed_refresh",
                            "Hide earlier results after a failed refresh")) }, modifier = Modifier.heightIn(min = 48.dp))
                }
                DiscoverySourceOptions(sourceFilter) { sourceFilter = it }
                if (sort == DiscoverSort.HOSTS || groupFilter == ListingGroupFilter.SAME_SIZE) {
                    Text(tr("discovery.discover_screen.counts_distinct_hostnames_after_filtering_earlier_result",
                        "Counts distinct hostnames after filtering. Earlier results stay available for comparison and do not count. " +
                        "Matching sizes do not verify content or prove independent sources."),
                        style = MaterialTheme.typography.bodySmall)
                }
                if (sort == DiscoverSort.BEST_SEEDS || sort == DiscoverSort.BEST_PEERS) {
                    Text(tr("discovery.discover_screen.shows_the_highest_reported_count_among_matching",
                        "Shows the highest reported count among matching listings for each magnet. Counts can be stale. Compare " +
                        "listings before adding."))
                }
                if (groupFilter != ListingGroupFilter.ALL || allRows.any { it.listings.size > 1 }) {
                    ListingGroupOptions(groupFilter) { groupFilter = it }
                }
                OutlinedTextField(value = filterText, onValueChange = { filterText = it.take(200) },
                    label = { Text(tr("discovery.discover_screen.filter_results", "Filter results")) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("chunks.discover.filter"))
                OutlinedButton(onClick = { showFilterHelp = !showFilterHelp },
                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                        stateDescription = if (showFilterHelp) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
                    }) { Text(tr("discovery.discover_screen.filter_examples", "Filter examples")) }
                if (showFilterHelp) {
                    Text(tr("discovery.discover_screen.use_a_title_word_to_include_it",
                        "Use a title word to include it, or -word to exclude it. All included terms must match."),
                        style = MaterialTheme.typography.bodySmall)
                    Text(tr("discovery.discover_screen.listing_facts_provider_example_org_category_2000",
                        "Listing facts: provider:example.org, category:2000, minsize:500MiB, maxsize:2GiB, minseeds:5, freeleech:yes, " +
                        "maxfiles:20, mingrabs:10, age:7d. For a fixed publication date use age:2024-02-29 or " +
                        "age:2024-02-01..2024-02-29 (both days included, UTC). Use an underscore for a space in a category."),
                        style = MaterialTheme.typography.bodySmall)
                    Text(tr("discovery.discover_screen.title_attributes_episode_s01e02_season_1_min",
                        "Title attributes: episode:s01e02, season:1, min:720p, max:2160p, res:1080p, codec:x265, audio:ddp, " +
                        "audio:flac, source:web, lang:french, hdr:yes."),
                        style = MaterialTheme.typography.bodySmall)
                    Text(tr("discovery.discover_screen.expert_regex_distro_s_with_up_to",
                        "Expert: regex:^distro\\s, with up to 100 characters and no counted repetition. Use - before a term to " +
                        "exclude matches."),
                        style = MaterialTheme.typography.bodySmall)
                }
                filter.describe()?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("chunks.discover.filter_explained")) }
                if (filter.invalid.isNotEmpty()) Text(tr("discovery.discover_screen.not_understood_so_ignored",
                    "Not understood, so ignored: {invalid}",
                    filter.invalid.joinToString(", ")),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("chunks.discover.filter_invalid"))
                SavedFiltersRow(savedFilters, filterText, allRows, now, isSeen = { seenRevision >= 0 && seenStore?.isSeen(it) == true },
                    onApply = { filterText = it }, onSave = { changeSavedFilter(true, it) }, onRemove = { changeSavedFilter(false, it) })
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = hideSeen, role = Role.Switch, onValueChange = { hideSeen = it }
                ), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("discovery.discover_screen.hide_items_already_reviewed", "Hide items already reviewed"), Modifier.weight(1f))
                    ChunksSwitch(identity = "hide-reviewed", checked = hideSeen, onCheckedChange = null)
                }
                if (canFilterMatches) WatchMatchFilter(matchesOnly) { matchesOnly = it }
                val hidden = allRows.size - shownRows.size
                Text(when {
                    allRows.isEmpty() && activeQuery != null -> tr("discovery.discover_screen.no_results_for_this_search_yet",
                        "No results for this search yet.")
                    allRows.isEmpty() -> tr("discovery.discover_screen.no_results_yet_refresh_a_feed_to",
                        "No results yet. Refresh a feed to see its items.")
                    hidden == 0 && activeQuery != null -> tr("discovery.discover_screen.results_from_your_indexers",
                        "{allRowsCount} results from your indexers",
                        allRows.size)
                    hidden == 0 -> tr("discovery.discover_screen.items_from_your_feeds",
                        "{allRowsCount} items from your feeds",
                        allRows.size)
                    else -> tr("discovery.discover_screen.of_items_shown_hidden_by_filter_or",
                        "{shownRowsCount} of {allRowsCount} items shown · {hidden} hidden by filter or review history",
                        shownRows.size, allRows.size, hidden)
                }, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("chunks.discover.count"))
                if (hiddenListings > 0) {
                    OutlinedButton(onClick = { showHidden = !showHidden },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.why_hidden")
                            .semantics { stateDescription = if (showHidden) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
                        Text(if (showHidden) tr("discovery.discover_screen.hide_the_reasons", "Hide the reasons") else if (hiddenListings == 1) tr("discovery.discover_screen.why_1_listing_is_hidden",
                            "Why 1 listing is hidden")
                            else tr("discovery.discover_screen.why_listings_are_hidden",
                                "Why {hiddenListings} listings are hidden",
                                hiddenListings))
                    }
                    if (showHidden) explanations.forEach { (listing, reason) ->
                        Text(tr("discovery.discover_screen.hidden",
                            "{entryTitle} · {listingLabel} — hidden: {reason}",
                            listing.entry.title, listing.label, reason), style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("chunks.discover.hidden_reason"))
                    }
                    if (showHidden && hiddenListings > explanations.size) Text(tr("discovery.discover_screen.and_more",
                        "and {hiddenListings} more",
                        hiddenListings - explanations.size),
                        style = MaterialTheme.typography.bodySmall)
                }
                if (seenStore != null && seenStore.size > 0) OutlinedButton(onClick = {
                    scope.launch { withContext(Dispatchers.IO) { seenStore.clear() }; seenRevision++ }
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.forget_review_history",
                    "Forget review history")) }
            }
        }
        items(shownRows, key = { "result:${it.key}" }) { row ->
            val viewTicket = gate?.begin()
            fun current(listing: DiscoverListing): Boolean {
                if (viewTicket == null || gate?.stillAllowed(viewTicket) != true ||
                    DiscoveryResults.changingEnabled.value) return false
                val owner = listing.authority ?: return false
                if (owner.source.id in signInUpdating) return false
                val states = if (activeQuery == null) DiscoveryResults.states else DiscoveryResults.searchStates
                val state = states[owner.source.id].fromCurrentSource(owner.source)
                return when (state) {
                    is FeedRefreshState.Updated -> state === listing.snapshot
                    is FeedRefreshState.Failed -> state.previous === listing.snapshot
                    else -> false
                }
            }
            val comparison = comparisons[row.key]?.takeIf { it.row == row }?.index
            ResultCard(row, comparisonIndex = comparison, onCompare = { index ->
                if (displayedRows[row.key] == row) {
                    if (index == null) comparisons.remove(row.key)
                    else if (index in row.listings.indices) comparisons[row.key] = ListingComparison(row, index)
                }
            }, isSeen = { seenRevision >= 0 && seenStore?.isSeen(it.reviewKey) == true },
                selection = activeSelection, copyAllowed = { ticket, listing ->
                    selectionTicket === ticket && gate?.stillAllowed(ticket) == true && current(listing)
                }, onReview = review@{ listing, source ->
                if (selectionTicket?.let { gate?.stillAllowed(it) } == true ||
                    !current(listing) || (source == null && (!listing.watchMatch || listing.earlier))) return@review
                listing.authority?.publish {
                    if (!current(listing)) return@publish
                    if (seenStore != null) scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        withContext(NonCancellable + Dispatchers.IO) { seenStore.markSeen(listOf(listing.reviewKey)) }
                        seenRevision++
                    }
                    if (source != null) onReviewAdd(source)
                }
            })
        }
    }
    }
}

/** The separate consent for background feed checks, with Android's limits stated plainly. */
@Composable
private fun BackgroundChecksSection(
    settings: DiscoveryWatchStore.Settings,
    lastCheck: Long?,
    failing: List<String>,
    onChange: (DiscoveryWatchStore.Settings) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("common.background_checks", "Background checks"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = settings.enabled, role = Role.Switch, onValueChange = { onChange(settings.copy(enabled = it)) }
        ).testTag("chunks.discover.watch"), verticalAlignment = Alignment.CenterVertically) {
            Text(if (settings.searches.isEmpty()) tr("discovery.discover_screen.check_my_feeds_in_the_background",
                "Check my feeds in the background") else tr("discovery.discover_screen.check_my_feeds_and_saved_searches_in",
                "Check my feeds and saved searches in the background"),
                Modifier.weight(1f))
            ChunksSwitch(identity = "feed-watch", checked = settings.enabled, onCheckedChange = null)
        }
        Text(tr("discovery.discover_screen.chunks_asks_android_to_check_your_chosen",
            "Chunks asks Android to check your chosen feeds and scheduled searches when a network is available. Android decides the " +
            "exact time and may delay checks to save battery; after the device restarts, checks resume once you open Discover. The " +
            "first check of a source only notes what is already there. Later, new items that match your saved filters (or any new " +
            "item if you have none) are available to review. {notifyNewItems, select, yes {Alerts can post one count-only " +
            "notification after a check. } other {Alerts are off. }}Adjust alerts in Options → Notifications. Turning Discovery off " +
            "stops all checks.",
            settings.notifyNewItems),
            style = MaterialTheme.typography.bodySmall)
        Text(if (settings.selectedSources == null) tr("discovery.discover_screen.background_checks_include_saved_rss_and_atom",
            "Background checks include saved RSS and Atom feeds. Choose individual feeds in Sources.")
            else tr("discovery.discover_screen.background_checks_use_the_feeds_you_select",
                "Background checks use the feeds you select in Sources. New feeds need your selection."),
            style = MaterialTheme.typography.bodySmall)
        if (settings.enabled) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DiscoveryWatchPolicy.INTERVALS_MINUTES.forEach { minutes ->
                androidx.compose.material3.FilterChip(selected = settings.intervalMinutes == minutes,
                    onClick = { onChange(settings.copy(intervalMinutes = minutes)) },
                    label = { Text(if (minutes < 60) tr("discovery.discover_screen.every_min", "Every {minutes} min", minutes) else if (minutes == 60) tr("common.every_hour", "Every hour") else tr("discovery.discover_screen.every_hours",
                        "Every {minutes} hours",
                        minutes / 60)) },
                    modifier = Modifier.heightIn(min = 48.dp))
            }
        }
        if (settings.enabled) Text(lastCheck?.let {
            tr("discovery.discover_screen.last_background_check",
                "Last background check: {getDateTimeInstanceFormat}",
                java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                java.text.DateFormat.SHORT).format(java.util.Date(it)))
        } ?: tr("discovery.discover_screen.no_background_check_has_run_yet", "No background check has run yet."), style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("chunks.discover.watch_status"))
        if (settings.enabled) failing.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        if (settings.enabled) FeedNotificationAccess()
    }
}

@Composable
private fun FeedNotificationAccess() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var access by remember(context, lifecycle) { mutableStateOf<AppNoticeChannel.Access?>(null) }
    var settingsError by remember(context) { mutableStateOf<String?>(null) }
    LaunchedEffect(context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            access = withContext(Dispatchers.IO) { AppNoticeChannel.DISCOVERY.access(context) }
        }
    }
    val channel = when (access) {
        AppNoticeChannel.Access.APP_BLOCKED -> null
        AppNoticeChannel.Access.CHANNEL_BLOCKED -> AppNoticeChannel.DISCOVERY.id
        else -> return
    }

    Text(tr("discovery.discover_screen.feed_notifications_are_blocked_in_android_settings",
        "Feed notifications are blocked in Android settings. You can still refresh and review your feeds in Discover."),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    OutlinedButton(onClick = { settingsError = openNotificationSettings(context, channel) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.open_feed_notification_settings",
            "Open feed notification settings")) }
    settingsError?.let { Text(it, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

/**
 * Saved filters as chips: each says how many current results it matches that the person has
 * not reviewed yet. Applying one only narrows the list; nothing is fetched or added.
 */
@Composable
private fun SavedFiltersRow(
    saved: List<String>,
    filterText: String,
    rows: List<DiscoverRow>,
    now: Long,
    isSeen: (String) -> Boolean,
    onApply: (String) -> Unit,
    onSave: (String) -> Unit,
    onRemove: (String) -> Unit
) {
    val current = DiscoverySavedFilterStore.normalize(filterText)
    if (saved.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        saved.forEach { text ->
            val filter = DiscoveryFilter.parse(text)
            val fresh = rows.count { row -> row.listings.any { listing ->
                filter.matches(listing.entry, now, listing.host) && !isSeen(listing.reviewKey)
            } }
            androidx.compose.material3.FilterChip(selected = current == text,
                onClick = { onApply(if (current == text) "" else text) },
                label = { Text(if (rows.isEmpty()) text else tr("discovery.discover_screen.new", "{text} · {fresh} new", text, fresh)) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.saved_filter"))
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (current != null && current !in saved) OutlinedButton(onClick = { onSave(current) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.save_filter")) { Text(tr("discovery.discover_screen.save_this_filter",
                "Save this filter")) }
        if (current != null && current in saved) OutlinedButton(onClick = { onRemove(current) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.remove_filter")) { Text(tr("discovery.discover_screen.remove_saved_filter",
                "Remove saved filter")) }
    }
}

@Composable
private fun FeedsSection(
    subs: List<FeedSubscription>,
    enabled: Boolean,
    signInUpdating: Set<String>,
    watch: DiscoveryWatchStore.Settings?,
    watchSourceChanging: Boolean,
    onWatchSource: (FeedSubscription, Boolean) -> Unit,
    savedFilters: List<String>,
    onAlertFilter: (FeedSubscription, String?) -> Unit,
    gate: DiscoveryGate?,
    sourceTicket: (FeedSubscription) -> FeedSubscriptionStore.SourceTicket?,
    onRefresh: (FeedSubscription) -> Unit,
    onRemove: (FeedSubscription) -> Unit,
    onAdd: (String, String, FeedSubscription.Kind, String?, DownloadSignIn?, () -> Unit) -> Unit,
    onReplaceKey: (FeedSubscription, String, () -> Unit) -> Unit,
    onChangeSignIn: (FeedSubscription, DownloadSignIn?, () -> Unit) -> Unit,
    clock: () -> Long
) {
    val confirmSensitive = rememberSensitiveActionGate()
    var label by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf(FeedSubscription.Kind.FEED) }
    // The address and key may be private: kept in memory only, never in saved state.
    var url by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var confirmRemove by remember { mutableStateOf<String?>(null) }
    // F06.08: a replacement key is typed here, kept in memory only and sent nowhere until a search.
    var replacing by remember { mutableStateOf<String?>(null) }
    var newKey by remember { mutableStateOf("") }
    var newFeedSignIn by remember { mutableStateOf<FeedSignInDraft?>(null) }
    var editingSignIn by remember { mutableStateOf<String?>(null) }
    var signInDraft by remember { mutableStateOf(FeedSignInDraft()) }
    var revokeSignIn by remember { mutableStateOf<String?>(null) }
    var copyReview by remember { mutableStateOf<SourceStatusReview?>(null) }
    val savedReview = copyReview
    val reviewing = savedReview?.takeIf { it.current(gate, sourceTicket) }
    BackHandler(reviewing != null) { copyReview = null }
    LaunchedEffect(savedReview, reviewing) {
        if (reviewing == null && copyReview === savedReview) copyReview = null
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("discovery.discover_screen.feeds", "Feeds"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        if (subs.isEmpty()) Text(tr("discovery.discover_screen.no_feeds_yet_add_an_rss_or",
            "No feeds yet. Add an RSS or Atom feed address below."), style = MaterialTheme.typography.bodySmall)
        subs.forEach { sub ->
            val state = DiscoveryResults.states[sub.id].fromCurrentSource(sub)
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val indexer = sub.kind == FeedSubscription.Kind.TORZNAB
                    val source = if (indexer) tr("discovery.discover_screen.torznab_indexer_contacts",
                        "Torznab indexer · contacts {host}",
                        sub.host) else tr("discovery.discover_screen.rss_atom_feed_contacts",
                        "RSS/Atom feed · contacts {host}",
                        sub.host)
                    val status = when {
                        !indexer -> feedStatus(state, enabled)
                        sub.apiKey == null -> tr("discovery.discover_screen.sign_in_removed_save_a_new_key",
                            "Sign-in removed. Save a new key to use this source.")
                        enabled && watch?.searches?.containsKey(sub.id) == true ->
                            if (watch.enabled) tr("discovery.discover_screen.scheduled_search_enabled", "Scheduled search enabled.") else tr("discovery.discover_screen.scheduled_search_paused",
                                "Scheduled search paused.")
                        enabled -> tr("discovery.discover_screen.manual_search_only", "Manual search only.")
                        else -> tr("discovery.discover_screen.not_searched_while_discovery_is_off", "Not searched while Discovery is off.")
                    }
                    val review = reviewing?.takeIf { it.subscription == sub }
                    val sourceText: @Composable () -> Unit = {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(sub.label, fontWeight = FontWeight.Bold)
                            Text(source, style = MaterialTheme.typography.bodySmall)
                            Text(status, style = MaterialTheme.typography.bodySmall,
                                color = if (state is FeedRefreshState.Failed) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                    }
                    if (review == null) sourceText() else {
                        val clipboard = rememberInformationClipboard(review, sensitive = true) {
                            copyReview === review && review.current(gate, sourceTicket)
                        }
                        SelectableInformation(clipboard, sourceText)
                        ResponsiveActionGroup(maxColumns = 2) { place ->
                            OutlinedButton(onClick = { clipboard.copy(listOf(sub.label, source, status).joinToString("\n")) },
                                modifier = place) { Text(tr("discovery.discover_screen.copy_source_status", "Copy source status")) }
                            OutlinedButton(onClick = { copyReview = null }, modifier = place) {
                                Text(tr("discovery.discover_screen.done_reviewing_source_status", "Done reviewing source status"))
                            }
                        }
                    }
                    if (review == null && enabled && !DiscoveryResults.changingEnabled.value &&
                        confirmRemove != sub.id && replacing != sub.id) {
                        OutlinedButton(onClick = {
                            val session = gate?.begin() ?: return@OutlinedButton
                            val owner = sourceTicket(sub) ?: return@OutlinedButton
                            val checked = SourceStatusReview(owner, session, state)
                            if (checked.current(gate, sourceTicket)) copyReview = checked
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.review_source_status_for",
                            "Review source status for {subLabel}",
                            sub.label)) }
                    }
                    if (review == null) {
                        val expired = sub.signIn?.expiresAt?.let { clock() >= it } == true
                        val needsSignIn = sub.requiresSignIn && sub.signIn == null
                        if (!indexer && sub.requiresSignIn) Text(when {
                            expired -> DiscoveryFeedFetcher.SIGN_IN_EXPIRED
                            needsSignIn -> DiscoveryFeedFetcher.SIGN_IN_REQUIRED
                            else -> tr("discovery.discover_screen.uses_a_sign_in_saved_only_for",
                                "Uses a sign-in saved only for this feed.")
                        }, style = MaterialTheme.typography.bodySmall)
                        if (!indexer && watch != null) {
                            val watched = watch.watches(sub.id)
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(watched,
                                enabled = enabled && !watchSourceChanging && sub.id !in signInUpdating,
                                role = Role.Switch, onValueChange = { onWatchSource(sub, it) })
                                .testTag("chunks.discover.watch_source"), verticalAlignment = Alignment.CenterVertically) {
                                Text(tr("discovery.discover_screen.include_in_background_checks",
                                    "Include {subLabel} in background checks",
                                    sub.label), Modifier.weight(1f))
                                ChunksSwitch(identity = "feed-watch-source", checked = watched, onCheckedChange = null)
                            }
                            if (enabled && watched) SourceAlertFilter(sub, state as? FeedRefreshState.Updated, clock, watch.alertFilters[sub.id], savedFilters,
                                !watchSourceChanging && sub.id !in signInUpdating) { onAlertFilter(sub, it) }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (!indexer) Button(onClick = { onRefresh(sub) },
                                enabled = enabled && state !== FeedRefreshState.Refreshing && sub.id !in signInUpdating && !expired && !needsSignIn,
                                modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.refresh")) {
                                Text(if (state === FeedRefreshState.Refreshing) tr("common.refreshing", "Refreshing…") else tr("common.refresh", "Refresh"))
                            }
                            if (confirmRemove == sub.id) {
                                OutlinedButton(onClick = { confirmRemove = null; onRemove(sub) }, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text(tr("discovery.discover_screen.confirm_remove_feed", "Confirm remove feed"))
                                }
                                OutlinedButton(onClick = { confirmRemove = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.keep",
                                    "Keep")) }
                            } else OutlinedButton(onClick = { confirmRemove = sub.id }, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text(tr("discovery.discover_screen.remove_feed", "Remove feed"))
                            }
                            if (indexer && replacing != sub.id) OutlinedButton(onClick = { confirmSensitive(tr("common.change_a_saved_key",
                                "Change a saved key")) { replacing = sub.id; newKey = "" } },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.replace_key")
                                    .semantics { contentDescription = tr("discovery.discover_screen.replace_key_for",
                                        "Replace key for {subLabel}",
                                        sub.label) }) { Text(tr("common.replace_key",
                                        "Replace key…")) }
                            if (!indexer && editingSignIn != sub.id) OutlinedButton(onClick = {
                                val edit = { editingSignIn = sub.id; signInDraft = FeedSignInDraft() }
                                if (sub.signIn == null) edit() else confirmSensitive(tr("common.change_a_saved_sign_in",
                                    "Change a saved sign-in"), edit)
                            }, modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.edit_feed_signin")) {
                                Text(if (sub.signIn == null) tr("discovery.discover_screen.set_feed_sign_in", "Set feed sign-in") else tr("discovery.discover_screen.replace_feed_sign_in",
                                    "Replace feed sign-in"))
                            }
                            if (sub.signIn != null && revokeSignIn != sub.id) OutlinedButton(onClick = { revokeSignIn = sub.id },
                                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.remove_sign_in",
                                    "Remove sign-in…")) }
                        }
                        if (revokeSignIn == sub.id) {
                            Text(tr("discovery.discover_screen.this_feed_stays_saved_chunks_stops_reading",
                                "This feed stays saved. Chunks stops reading it until you save a new sign-in."))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { confirmSensitive(tr("common.remove_a_saved_sign_in", "Remove a saved sign-in")) { onChangeSignIn(sub, null) { revokeSignIn = null } } },
                                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.remove_feed_sign_in",
                                        "Remove feed sign-in")) }
                                OutlinedButton(onClick = { revokeSignIn = null },
                                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
                            }
                        }
                        if (editingSignIn == sub.id) {
                            FeedSignInFields(signInDraft) { signInDraft = it }
                            val origin = remember(sub.url) { DownloadSignIn.origin(sub.url) }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    if (origin != null && signInDraft.valid) onChangeSignIn(sub, signInDraft.signIn(origin, clock())) {
                                        editingSignIn = null
                                        signInDraft = FeedSignInDraft()
                                    }
                                }, enabled = origin != null && signInDraft.valid,
                                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.save_feed_sign_in",
                                        "Save feed sign-in")) }
                                OutlinedButton(onClick = { editingSignIn = null; signInDraft = FeedSignInDraft() },
                                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
                            }
                        }
                        if (indexer && replacing == sub.id) {
                            Text(tr("discovery.discover_screen.the_new_key_replaces_the_saved_one",
                                "The new key replaces the saved one for {host} only. It is sent only with your searches to that site.",
                                sub.host), style = MaterialTheme.typography.bodySmall)
                            SecurePasswordInput(value = newKey, onValueChange = { newKey = it.take(200) },
                                label = tr("discovery.discover_screen.new_api_key", "New API key"),
                                modifier = Modifier.fillMaxWidth().testTag("chunks.discover.new_key"))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { onReplaceKey(sub, newKey.trim()) { replacing = null; newKey = "" } },
                                    enabled = FeedSubscription.validApiKey(newKey.trim()),
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.save_key")) { Text(tr("discovery.discover_screen.save_new_key",
                                        "Save new key")) }
                                OutlinedButton(onClick = { replacing = null; newKey = "" }, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text(tr("common.cancel", "Cancel"))
                                }
                            }
                        }
                    }
                }
            }
        }
        Text(tr("discovery.discover_screen.add_a_feed_or_indexer", "Add a feed or indexer"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.compose.material3.FilterChip(selected = kind == FeedSubscription.Kind.FEED,
                onClick = { kind = FeedSubscription.Kind.FEED }, label = { Text(tr("discovery.discover_screen.rss_atom_feed",
                    "RSS/Atom feed")) },
                modifier = Modifier.heightIn(min = 48.dp))
            androidx.compose.material3.FilterChip(selected = kind == FeedSubscription.Kind.TORZNAB,
                onClick = { kind = FeedSubscription.Kind.TORZNAB }, label = { Text(tr("discovery.discover_screen.torznab_indexer",
                    "Torznab indexer")) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.kind_torznab"))
        }
        OutlinedTextField(value = label, onValueChange = { label = it.take(80) }, label = { Text(tr("discovery.discover_screen.name_optional",
            "Name (optional)")) },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        val indexerForm = kind == FeedSubscription.Kind.TORZNAB
        OutlinedTextField(value = url, onValueChange = { url = it.take(4096) },
            label = { Text(if (indexerForm) tr("discovery.discover_screen.torznab_api_address_https_api",
                "Torznab API address (https://…/api)") else tr("discovery.discover_screen.feed_address_https",
                "Feed address (https://…)")) },
            singleLine = true, modifier = Modifier.fillMaxWidth().testTag("chunks.discover.feed_url"))
        io.github.gamesbyian.chunks.HomeServiceAccess(url, io.github.gamesbyian.chunks.HomeServices.Use.SOURCES, enabled = true)
        if (indexerForm) SecurePasswordInput(value = apiKey, onValueChange = { apiKey = it.take(200) },
            label = tr("discovery.discover_screen.api_key", "API key"),
            modifier = Modifier.fillMaxWidth().testTag("chunks.discover.api_key"))
        val feedDraft = newFeedSignIn.takeUnless { indexerForm }
        if (!indexerForm) {
            OutlinedButton(onClick = { newFeedSignIn = if (feedDraft == null) FeedSignInDraft() else null },
                modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.require_feed_signin")) {
                Text(if (feedDraft == null) tr("discovery.discover_screen.this_feed_requires_sign_in", "This feed requires sign-in") else tr("discovery.discover_screen.use_public_feed_access",
                    "Use public feed access"))
            }
            feedDraft?.let { FeedSignInFields(it) { draft -> newFeedSignIn = draft } }
        }
        val check = remember(url) { TorrentLinkCheck.inspect(url) }
        when (check) {
            is TorrentLinkCheck.Fetchable -> Text(
                tr("discovery.discover_screen.chunks_will_contact_when_you_search_while",
                    "Chunks will contact {host} {indexerForm, select, yes {when you search} other {when you refresh or turn on " +
                    "background feed checks}} while Discovery is on. The address{indexerForm, select, yes { and API key are} other {, " +
                    "including any key in it, is}} stored encrypted on this device, used only for this source and never shown in " +
                    "full.",
                    check.uri.host, indexerForm),
                style = MaterialTheme.typography.bodySmall)
            is TorrentLinkCheck.Problem -> Text(
                if (check.kind == TorrentLinkCheck.Problem.Kind.CREDENTIALS) DiscoveryFeedFetcher.CREDENTIALS else DiscoveryFeedFetcher.NOT_HTTPS,
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            TorrentLinkCheck.NotALink -> if (url.isNotBlank()) Text(DiscoveryFeedFetcher.NOT_HTTPS,
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        val signInOrigin = (check as? TorrentLinkCheck.Fetchable)?.let { DownloadSignIn.origin(it.uri) }
        Button(onClick = {
            val signIn = feedDraft?.let { draft -> signInOrigin?.let { draft.signIn(it, clock()) } }
            onAdd(label, url, kind, apiKey.takeIf { indexerForm }, signIn) {
                label = ""; url = ""; apiKey = ""; newFeedSignIn = null
            }
        }, enabled = check is TorrentLinkCheck.Fetchable && (!indexerForm || FeedSubscription.validApiKey(apiKey.trim())) &&
            (feedDraft == null || (signInOrigin != null && feedDraft.valid)),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("chunks.discover.save_feed")) {
            Text(if (indexerForm) tr("discovery.discover_screen.save_indexer", "Save indexer") else tr("discovery.discover_screen.save_feed", "Save feed"))
        }
    }
}

@Composable
private fun SourceAlertFilter(source: FeedSubscription, sample: FeedRefreshState.Updated?, clock: () -> Long,
                              selected: String?, saved: List<String>, enabled: Boolean, choose: (String?) -> Unit) {
    val label = source.label
    var open by remember(source) { mutableStateOf(false) }
    val choices = remember(saved) {
        saved.filter { text -> DiscoveryFilter.parse(text).let { !it.isEmpty && it.invalid.isEmpty() } }
            .associateBy(DiscoveryWatchPolicy::filterIdentity)
    }
    val summary = when (selected) {
        null -> tr("discovery.discover_screen.alerts_follow_saved_filters", "Alerts follow saved filters")
        DiscoveryWatchPolicy.ANY_NEW_ITEM -> tr("discovery.discover_screen.alerts_for_any_new_item", "Alerts for any new item")
        else -> choices[selected]?.let { tr("discovery.discover_screen.alert_filter", "Alert filter · {value}", it) } ?: tr("discovery.discover_screen.saved_alert_filter_unavailable_alerts_held",
            "Saved alert filter unavailable. Alerts held.")
    }
    Text(summary, style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("discovery.discover_screen.filter_alerts_for", "Filter alerts for {label}…", label))
    }
    if (!open || !enabled) return
    var counts by remember(source, sample, saved) { mutableStateOf<Map<String?, Int>?>(null) }
    LaunchedEffect(source, sample, saved) {
        if (sample != null) {
            val at = clock()
            val result = withContext(Dispatchers.Default) {
                DiscoveryWatchPolicy.AlertConditions(saved).preview(source, sample.entries, at)
            }
            if (sample.fromCurrentSource(source) != null) counts = result
        }
    }
    fun preview(id: String?) = counts?.get(id)?.let { if (it == 1) " · 1 match" else tr("discovery.discover_screen.matches",
        " · {value} matches",
        it) }.orEmpty()
    fun select(value: String?) {
        open = false
        if (value != selected) choose(value)
    }
    ReviewableAlertDialog(onDismissRequest = { open = false }, title = { Text(tr("discovery.discover_screen.alert_filter_for",
        "Alert filter for {label}",
        label)) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(tr("discovery.discover_screen.this_feed_starts_a_fresh_alert_baseline",
                "This feed starts a fresh alert baseline when you change its filter. Refresh and Discover still show the full feed."))
            Text(when {
                sample == null -> tr("discovery.discover_screen.refresh_this_feed_to_preview_matches_here",
                    "Refresh this feed to preview matches here.")
                counts == null -> tr("discovery.discover_screen.checking_filters_on_this_device", "Checking filters on this device…")
                else -> tr("discovery.discover_screen.matches_from_the_last_refresh_assuming_every",
                    "Matches from the last refresh, assuming every item was new and unreviewed{truncated, select, yes { (partial " +
                    "results).} other {.}} This preview sends no alerts.",
                    sample.truncated)
            })
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = { select(null) }, modifier = place) { Text(tr("discovery.discover_screen.follow_all_saved_filters",
                    "Follow all saved filters{preview}",
                    preview(null))) }
                OutlinedButton(onClick = { select(DiscoveryWatchPolicy.ANY_NEW_ITEM) },
                    modifier = place) { Text(tr("discovery.discover_screen.alert_on_any_new_item",
                        "Alert on any new item{preview}",
                        preview(DiscoveryWatchPolicy.ANY_NEW_ITEM))) }
            }
            choices.forEach { (id, text) ->
                OutlinedButton(onClick = { select(id) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.use_filter",
                    "Use filter · {text}{preview}",
                    text, preview(id))) }
            }
        }
    }, confirmButton = {
        TextButton(onClick = { open = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.close", "Close")) }
    })
}

private class SourceStatusReview(
    private val owner: FeedSubscriptionStore.SourceTicket,
    private val session: DiscoveryGate.Ticket,
    private val state: FeedRefreshState?
) {
    val subscription get() = owner.source

    fun current(gate: DiscoveryGate?, ticket: (FeedSubscription) -> FeedSubscriptionStore.SourceTicket?): Boolean =
        !DiscoveryResults.changingEnabled.value && gate?.stillAllowed(session) == true &&
            owner.current && ticket(subscription) === owner &&
            DiscoveryResults.states[subscription.id].fromCurrentSource(subscription) === state
}

private fun searchStatus(state: FeedRefreshState?): String = when (state) {
    null -> tr("discovery.discover_screen.not_searched", "not searched")
    FeedRefreshState.Refreshing -> tr("discovery.discover_screen.searching", "searching…")
    is FeedRefreshState.Updated -> tr("discovery.discover_screen.results_2",
        "{entriesCount} results{detail}",
        state.entries.size, if (state.truncated) tr("discovery.discover_screen.first_only",
        " (first {maxENTRIES} only)",
        FeedParser.MAX_ENTRIES) else "")
    is FeedRefreshState.Failed -> state.message
}

private fun feedStatus(state: FeedRefreshState?, enabled: Boolean): String = when (state) {
    null -> if (enabled) tr("discovery.discover_screen.not_refreshed_yet", "Not refreshed yet") else tr("discovery.discover_screen.not_read_while_discovery_is_off",
        "Not read while Discovery is off")
    FeedRefreshState.Refreshing -> tr("common.refreshing", "Refreshing…")
    is FeedRefreshState.Updated -> tr("discovery.discover_screen.updated_items",
        "Updated {shortFormat} · {entriesCount} items{detail}",
        DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(state.atMillis)), state.entries.size, if (state.truncated) tr("discovery.discover_screen.first_only",
            " (first {maxENTRIES} only)",
            FeedParser.MAX_ENTRIES) else "")
    is FeedRefreshState.Failed -> state.message + (state.previous?.let { tr("discovery.discover_screen.showing_the_earlier_list",
        " Showing the earlier list.") } ?: "")
}

private data class ListingComparison(val row: DiscoverRow, val index: Int)

@Composable
private fun ResultCard(
    row: DiscoverRow,
    comparisonIndex: Int?,
    onCompare: (Int?) -> Unit,
    isSeen: (DiscoverListing) -> Boolean,
    selection: DiscoveryGate.Ticket?,
    copyAllowed: (DiscoveryGate.Ticket, DiscoverListing) -> Boolean,
    onReview: (DiscoverListing, ExternalAddSource?) -> Unit
) {
    val listing = comparisonIndex?.let { row.listings[it] } ?: row.preferred
    val e = listing.entry
    val source = e.magnet?.let { ExternalAddSource.Magnet(it) } ?: e.torrentLink?.let { ExternalAddSource.TorrentLink(it) }
    Card(Modifier.fillMaxWidth().testTag("chunks.discover.result")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (row.listings.size > 1) {
                if (row.listings.mapNotNull { it.entry.sizeBytes }.distinct().size > 1) {
                    Text(tr("discovery.discover_screen.reported_sizes_differ_for_this_magnet_check",
                        "Reported sizes differ for this magnet. Check the listing before adding."),
                        color = MaterialTheme.colorScheme.error)
                }
                Text(tr("discovery.discover_screen.distinct_hosts_in_latest_listings",
                    "Distinct hosts in latest listings · {latestHostCount}",
                    latestHostCount(row.listings)),
                    style = MaterialTheme.typography.bodySmall)
                val currentIndex = comparisonIndex
                if (currentIndex == null) {
                    OutlinedButton(onClick = { onCompare(0) }, modifier = Modifier.heightIn(min = 48.dp)
                        .testTag("chunks.discover.compare")) { Text(tr("discovery.discover_screen.compare_listings",
                            "Compare {listingsCount} listings",
                            row.listings.size)) }
                    Text(tr("discovery.discover_screen.matching_magnet_identity",
                        "Matching magnet identity · {feedLabels}",
                        row.feedLabels.joinToString(", ")),
                        style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(tr("discovery.discover_screen.listing_of_matching_magnet_identity",
                        "Listing {currentIndex} of {listingsCount} · matching magnet identity",
                        currentIndex + 1, row.listings.size),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onCompare(currentIndex - 1) }, enabled = currentIndex > 0,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.previous_listing",
                                "Previous listing")) }
                        OutlinedButton(onClick = { onCompare(currentIndex + 1) },
                            enabled = currentIndex < row.listings.lastIndex,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.next_listing", "Next listing")) }
                        ListingPicker(row, currentIndex, onCompare)
                        OutlinedButton(onClick = { onCompare(null) },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("discovery.discover_screen.close_comparison",
                                "Close comparison")) }
                    }
                }
            }
            if (selection != null) {
                val clipboard = rememberInformationClipboard(listing to selection, sensitive = true) { copyAllowed(selection, listing) }
                SelectableInformation(clipboard) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ResultInformation(listing, isSeen(listing))
                    }
                }
                OutlinedButton(onClick = { clipboard.copy(e.title) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.copy_title")
                        .semantics { contentDescription = tr("discovery.discover_screen.copy_full_title_for",
                            "Copy full title for {eTitle}",
                            e.title) }) {
                    Text(tr("discovery.discover_screen.copy_full_title", "Copy full title"))
                }
                ResultValues(listing, clipboard)
            } else {
                val seen = isSeen(listing)
                ResultInformation(listing, seen)
                val chosen = row.listings.size == 1 || comparisonIndex != null
                if (chosen && listing.watchMatch && !listing.earlier && !seen) {
                    if (e.magnet != null) Text(tr("discovery.discover_screen.review_history_applies_to_this_magnet_across",
                        "Review history applies to this magnet across feeds."),
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { onReview(listing, null) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("chunks.discover.mark_reviewed")) {
                        Text(tr("discovery.discover_screen.mark_reviewed_without_adding", "Mark reviewed without adding"))
                    }
                }
                if (source != null && chosen) {
                    Button(onClick = { onReview(listing, source) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag("chunks.discover.review_add")) { Text(tr("common.review_in_add", "Review in Add")) }
                }
            }
        }
    }
}

@Composable
private fun WatchMatchFilter(checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
        value = checked, role = Role.Switch, onValueChange = onChange
    ), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("discovery.discover_screen.only_matches_from_background_checks", "Only matches from background checks"), Modifier.weight(1f))
        ChunksSwitch(identity = "watch-matches", checked = checked, onCheckedChange = null)
    }
    if (checked) Text(tr("discovery.discover_screen.matches_stay_with_each_feeds_latest_results",
        "Matches stay with each feed’s latest results until the next refresh or app restart."),
        style = MaterialTheme.typography.bodySmall)
}

/** Never include a provider URL, tracker string, magnet parameters or opaque item key. */
internal fun resultCopyValues(listing: DiscoverListing): List<Pair<String, String>> = buildList {
    val item = listing.entry
    add(tr("discovery.discover_screen.source_host", "Source host") to listing.host)
    if (item.magnetIdentity != null) {
        val topics = io.github.gamesbyian.chunks.model.TorrentMagnetTopics.parse(requireNotNull(item.magnet))
        topics.btih?.let { add(tr("discovery.discover_screen.listed_v1_info_hash", "Listed v1 info hash") to it) }
        topics.btmh?.let { add(tr("discovery.discover_screen.listed_v2_info_hash", "Listed v2 info hash") to it) }
    }
    item.sizeBytes?.let {
        add(tr("discovery.discover_screen.displayed_size", "Displayed size") to sizeText(it))
        add(tr("discovery.discover_screen.exact_bytes", "Exact bytes") to it.toString())
    }
    item.publishedAtMillis?.let { add(tr("discovery.discover_screen.published_utc", "Published UTC") to java.time.Instant.ofEpochMilli(it).toString()) }
    add(tr("discovery.discover_screen.checked_utc", "Checked UTC") to java.time.Instant.ofEpochMilli(listing.snapshot.atMillis).toString())
    item.seeders?.let { add(tr("discovery.discover_screen.reported_seeders", "Reported seeders") to it.toString()) }
    item.peers?.let { add(tr("discovery.discover_screen.reported_peers", "Reported peers") to it.toString()) }
    item.terms.describe().forEach { add(tr("discovery.discover_screen.indexer_says", "Indexer says") to it) }
}

@Composable
private fun ResultValues(listing: DiscoverListing, clipboard: io.github.gamesbyian.chunks.InformationClipboard) {
    var expanded by remember(listing, clipboard) { mutableStateOf(false) }
    OutlinedButton({ expanded = !expanded }, Modifier.heightIn(min = 48.dp)
        .semantics { contentDescription = tr("discovery.discover_screen.copy_result_values_for",
            "Copy result values for {entryTitle}",
            listing.entry.title) }) {
        Text(if (expanded) tr("discovery.discover_screen.hide_result_values", "Hide result values") else tr("discovery.discover_screen.copy_result_values", "Copy result values…"))
    }
    if (expanded) {
        Text(tr("discovery.discover_screen.values_from_this_listing_torrent_contents_are",
            "Values from this listing. Torrent contents are unverified."))
        for ((label, value) in remember(listing) { resultCopyValues(listing) }) {
            OutlinedButton({ clipboard.copy(value) }, Modifier.heightIn(min = 48.dp)
                .semantics { contentDescription = tr("discovery.discover_screen.copy_for",
                    "Copy {label} for {entryTitle}",
                    label, listing.entry.title) }) {
                Text("$label · $value")
            }
        }
    }
}

@Composable
private fun ResultInformation(listing: DiscoverListing, seen: Boolean) {
    val e = listing.entry
    Text(e.title, fontWeight = FontWeight.Bold)
    if (listing.watchMatch) Text(tr("discovery.discover_screen.matched_a_background_check", "Matched a background check"), style = MaterialTheme.typography.labelLarge)
    val checked = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(listing.snapshot.atMillis))
    Text(tr("discovery.discover_screen.from", "From {listingLabel} · {host}", listing.label, listing.host), style = MaterialTheme.typography.bodySmall)
    Text(if (listing.earlier) tr("discovery.discover_screen.earlier_results_checked", "Earlier results · checked {checked}", checked) else tr("discovery.discover_screen.checked",
        "Checked {checked}",
        checked),
        style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues { time(tr("discovery.discover_screen.checked_2",
            "Checked"), listing.snapshot.atMillis) })
    val facts = listOfNotNull(
        e.sizeBytes?.let(::sizeText) ?: tr("discovery.discover_screen.size_unknown", "Size unknown"),
        e.publishedAtMillis?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) }
            ?: tr("discovery.discover_screen.publish_date_unknown", "Publish date unknown"),
        e.category ?: tr("discovery.discover_screen.category_unknown", "Category unknown"),
        e.categoryCodes.takeIf { it.isNotEmpty() }?.joinToString(", ") { "#$it" },
        e.seeders?.let { tr("discovery.discover_screen.seeders_reported_by_indexer",
            "{value} seeders{peers} (reported by indexer)",
            it, (e.peers?.let { p -> tr("discovery.discover_screen.peers", " · {p} peers", p) } ?: "")) }
            ?: e.peers?.let { tr("discovery.discover_screen.peers_reported_by_indexer_seeders_unknown",
                "{value} peers (reported by indexer) · Seeders unknown",
                it) },
        if (seen) tr("discovery.discover_screen.reviewed_before", "Reviewed before") else tr("discovery.discover_screen.new_2", "New"))
    Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.exactValues { bytes(tr("common.size", "Size"), e.sizeBytes); time(tr("discovery.discover_screen.published", "Published"), e.publishedAtMillis) })
    e.terms.describe().takeIf { it.isNotEmpty() }?.let {
        Text(tr("discovery.discover_screen.indexer_says_2", "Indexer says: {value}", it.joinToString(" · ")), style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("chunks.discover.listing_terms"))
    }
    ReleaseTags.of(e.title).summary()?.let {
        Text(tr("discovery.discover_screen.title_says", "Title says: {value}", it), style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("chunks.discover.release_tags"))
    }
    val sourceLabel = when {
        e.magnet != null && e.infoHash == null -> tr("discovery.discover_screen.v2_magnet_choose_this_device_for_metadata",
            "V2 magnet · choose This device for metadata review")
        DiscoverySourceFilter.HYBRID.accepts(e) -> tr("discovery.discover_screen.hybrid_magnet_v1_and_v2", "Hybrid magnet · V1 and V2")
        e.magnet != null -> tr("common.magnet_link", "Magnet link")
        e.torrentLink != null -> tr("discovery.discover_screen.torrent_file_link_from",
            "Torrent file link from {host}",
            (TorrentLinkCheck.inspect(e.torrentLink) as? TorrentLinkCheck.Fetchable)?.uri?.host.orEmpty())
        e.conflictingIdentity -> tr("discovery.discover_screen.this_source_lists_conflicting_torrent_hashes_or",
            "This source lists conflicting torrent hashes or an unsupported magnet. Check the original listing before adding.")
        e.insecureLinkOnly -> tr("discovery.discover_screen.this_item_only_has_an_http_torrent",
            "This item only has an http:// torrent link. Chunks fetches HTTPS only.")
        else -> tr("discovery.discover_screen.this_item_has_no_usable_magnet_or", "This item has no usable magnet or HTTPS .torrent link.")
    }
    Text(sourceLabel, style = MaterialTheme.typography.bodySmall)
}


private fun sizeText(bytes: Long): String {
    val units = listOf("B", "KiB", "MiB", "GiB", "TiB")
    var v = bytes.toDouble(); var i = 0
    while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
    return if (i == 0) "$bytes B" else String.format(java.util.Locale.ROOT, "%.1f %s", v, units[i])
}

@Composable
private fun DiscoveryProviderOptions(providers: List<FeedSubscription>, selected: String?, choose: (String?) -> Unit) {
    if (providers.size < 2) return
    var expanded by remember(providers) { mutableStateOf(false) }
    val active = providers.indexOfFirst { it.id == selected }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = { expanded = !expanded }, modifier = button.semantics {
        stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
    }) {
        Text(if (active < 0) tr("discovery.discover_screen.filter_by_feed_or_indexer", "Filter by feed or indexer") else tr("discovery.discover_screen.showing",
            "Showing {active} · {providersLabel}",
            active + 1, providers[active].label))
    }
    if (!expanded) return
    Text(tr("discovery.discover_screen.only_changes_this_list_searches_and_background",
        "Only changes this list. Searches and background checks keep their selected sources."))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = selected == null, onClick = { choose(null); expanded = false },
            label = { Text(tr("discovery.discover_screen.all_subscriptions", "All subscriptions")) }, modifier = button)
        providers.forEachIndexed { index, provider ->
            FilterChip(selected = selected == provider.id, onClick = { choose(provider.id); expanded = false },
                label = { Text("${index + 1} · ${provider.label} · ${provider.host}") }, modifier = button)
        }
    }
}

@Composable
private fun DiscoverySourceOptions(current: DiscoverySourceFilter, select: (DiscoverySourceFilter) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)
        .semantics { stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
        Text(tr("discovery.discover_screen.source_type", "Source type · {currentLabel}", current.label))
    }
    if (expanded) {
        Text(tr("discovery.discover_screen.filters_this_view_only_magnet_versions_come",
            "Filters this view only. Magnet versions come from the link. Saved filters and alerts are unchanged."),
            style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DiscoverySourceFilter.entries.forEach { option ->
                FilterChip(selected = current == option, onClick = { select(option) },
                    label = { Text(option.label) }, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
    }
}

@Composable
private fun ListingPicker(row: DiscoverRow, current: Int, choose: (Int) -> Unit) {
    var open by remember(row) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("discovery.discover_screen.jump_to_listing", "Jump to listing"))
    }
    if (!open) return
    ReviewableAlertDialog(onDismissRequest = { open = false }, title = { Text(tr("discovery.discover_screen.compare_sources",
        "Compare sources")) }, text = {
        LazyColumn(Modifier.width(360.dp).heightIn(max = 400.dp)) {
            items(row.listings.size) { index ->
                val listing = row.listings[index]
                val size = listing.entry.sizeBytes?.let { tr("common.bytes", "{value} bytes", it) } ?: tr("discovery.discover_screen.size_unknown", "Size unknown")
                val seeds = listing.entry.seeders?.let { tr("discovery.discover_screen.reported_seeders_2", "{value} reported seeders", it) } ?: tr("discovery.discover_screen.seeders_unknown",
                    "Seeders unknown")
                val peers = listing.entry.peers?.let { tr("discovery.discover_screen.reported_peers_2", "{value} reported peers", it) } ?: tr("discovery.discover_screen.peers_unknown",
                    "Peers unknown")
                val state = if (listing.earlier) tr("discovery.discover_screen.earlier_result", " · Earlier result") else ""
                OutlinedButton(onClick = {
                    open = false
                    choose(index)
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag("chunks.discover.jump.$index")) {
                    Column {
                        Text(tr("discovery.discover_screen.current",
                            "{index}. {listingLabel} · {host}{index2, select, yes { · Current} other {}}",
                            index + 1, listing.label, listing.host, index == current))
                        Text(listing.entry.title, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text("$size · $seeds · $peers$state", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }, confirmButton = {
        TextButton(onClick = { open = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.close", "Close")) }
    })
}

@Composable
private fun ListingGroupOptions(current: ListingGroupFilter, select: (ListingGroupFilter) -> Unit) {
    Text(tr("discovery.discover_screen.compare_matching_listings", "Compare matching listings"), style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ListingGroupFilter.entries.forEach { option ->
            FilterChip(selected = current == option, onClick = { select(option) },
                label = { Text(option.label) }, modifier = Modifier.heightIn(min = 48.dp))
        }
    }
    if (current != ListingGroupFilter.ALL) Text(
        tr("discovery.discover_screen.only_listings_that_pass_the_other_filters",
            "Only listings that pass the other filters count. Saved filters and alerts are unchanged."),
        style = MaterialTheme.typography.bodySmall)
}
