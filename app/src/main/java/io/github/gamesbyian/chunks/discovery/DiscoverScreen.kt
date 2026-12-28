package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.GlyphLabel
import io.github.gamesbyian.chunks.R
import io.github.gamesbyian.chunks.exactValues
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import io.github.gamesbyian.chunks.SecurePasswordInput
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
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
import androidx.lifecycle.compose.LifecycleEventEffect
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
    filterStoreFactory: (android.content.Context) -> DiscoverySavedFilterStore = { DiscoverySavedFilterStore(it) },
    searchStoreFactory: (android.content.Context) -> DiscoverySavedFilterStore = { DiscoverySavedFilterStore.searches(it) },
    syncWatch: (android.content.Context) -> Unit = { DiscoveryWatch.sync(it) },
    clock: () -> Long = System::currentTimeMillis,
    prowlarrFactory: (DiscoveryGate) -> ProwlarrClient = { ProwlarrClient(it) }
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
    val jobs = DiscoveryResults.foregroundJobs

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            val g = DiscoveryRuntime.gate(context)
            val s = storeFactory(context)
            Triple(g, s, s.list()) to DiscoverySeenStore(context).also { it.size }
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
            notice = if (ok) null else "The background check setting could not be saved."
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
                notice = if (saved) null else "The watched-source change could not be confirmed."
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
                notice = if (saved) null else "The feed’s alert filter could not be confirmed."
            } finally { watchSourceChanging = false }
        }
    }

    fun clearWatchedSearch(id: String) {
        val checked = DiscoveryResults.watchedSearches.remove(id) ?: return
        if (DiscoveryResults.searchStates[id] === checked.update) {
            DiscoveryResults.clearSearch()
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
                        "This search could not be saved securely, so it is kept only until Chunks closes."
                    is DiscoverySavedFilterStore.Saved.Refused -> saved.message
                } else {
                    val retired = watchStore.retireSearch(DiscoveryWatchPolicy.filterIdentity(text)) { s.remove(text) }
                    if (retired) null else "The saved search or its background check could not be removed."
                }
                if (!add) syncWatch(context)
                message to watchStore.settings()
            }
            savedSearches = withContext(Dispatchers.IO) { s.list() }
            watch = settings
            if (!add) {
                val queryId = DiscoveryWatchPolicy.filterIdentity(text)
                DiscoveryResults.watchedSearches.filterValues { ScheduledIndexerSearch.parse(it.queryId)?.wordsId == queryId }.keys.forEach(::clearWatchedSearch)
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
                clearWatchedSearch(sub.id)
                searchWatchReview = null
                notice = if (saved) null else "The saved search check could not be confirmed."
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
                        "This filter could not be saved securely, so it is kept only until Chunks closes."
                    is DiscoverySavedFilterStore.Saved.Refused -> saved.message
                } else if (s.remove(text)) null else "The saved filter could not be removed."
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
                        !saved && on -> "Discovery could not be turned on because the setting could not be saved."
                        !saved -> "Discovery is off now, but the setting could not be saved; it may be on again after a restart."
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
        jobKey: String,
        states: MutableMap<String, FeedRefreshState>,
        previous: FeedRefreshState.Updated? = null,
        query: String? = null, category: Int? = null
    ) {
        val g = gate ?: return
        if (DiscoveryResults.changingEnabled.value) return
        val source = store?.ticket(sub) ?: return
        val filters = filterStore
        val reviewed = seen
        scope.launchDiscoveryRequest(g, jobs, jobKey, states, sub.id, previous, source, restore = { result ->
            if (filters == null || reviewed == null) emptySet() else withContext(Dispatchers.IO) {
                DiscoveryWatchStore(context).foregroundMatches(sub, query, result, filters::list, category, reviewed::isSeen)
            }
        }) { ticket, active ->
            withContext(Dispatchers.IO) { fetcherFactory(g).refresh(url, ticket, source.source, active) }
        }
    }

    fun refresh(sub: FeedSubscription) {
        if (sub.id in signInUpdating || jobs[sub.id]?.isActive == true) return
        val previous = when (val s = DiscoveryResults.states[sub.id].fromCurrentSource(sub)) {
            is FeedRefreshState.Updated -> s
            is FeedRefreshState.Failed -> s.previous
            else -> null
        }
        request(sub, sub.url, sub.id, DiscoveryResults.states, previous)
    }

    fun clearSearch() {
        jobs.keys.filter { it.startsWith(SEARCH) }.forEach { jobs.remove(it)?.cancel() }
        DiscoveryResults.clearSearch()
    }

    val subs = subscriptions.orEmpty()
    val indexers = subs.filter { it.kind == FeedSubscription.Kind.TORZNAB && it.apiKey != null }
    fun selectedNow() = indexers.filter { searchIds?.contains(it.id) != false }
    val selectedIndexers = selectedNow()

    fun search(query: String, page: IndexerPage? = null) {
        if (gate?.enabled != true || DiscoveryResults.changingEnabled.value) return
        if (savingSearchIds || selectedIndexers.isEmpty() || selectedNow() != selectedIndexers) return
        if (page != null && selectedIndexers.any { page.request(it, query) == null }) return
        clearSearch()
        DiscoveryResults.requestedPage.value = page
        DiscoveryResults.searchQuery.value = query.trim()
        selectedIndexers.forEach { sub ->
            val url = (if (page == null) sub.searchUrl(query) else page.request(sub, query)) ?: return@forEach
            request(sub, url, SEARCH + sub.id, DiscoveryResults.searchStates, query = query.trim().takeIf { page == null })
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
    val (shownRows, filteredOut) = remember(allRows, filter, now, watchOnly, hideSeen, seenRevision, seenStore,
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
                    "This feed could not be saved securely, so it is kept only until Chunks closes."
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
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
                Text("Discover", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = enabled, enabled = gate != null && !changingEnabled, role = Role.Switch, onValueChange = ::setEnabled
                ).testTag("chunks.discover.enabled"), verticalAlignment = Alignment.CenterVertically) {
                    Text("Enable Discovery", Modifier.weight(1f), fontWeight = FontWeight.Bold)
                    ChunksSwitch(identity = "discovery", checked = enabled, onCheckedChange = null)
                }
                Text(if (enabled)
                    "Refresh or search manually, or enable background checks below. Choosing a result opens Add for review."
                else
                    "Discovery is off. Chunks makes no feed or search requests. Saved feeds stay saved but are not read.",
                    style = MaterialTheme.typography.bodyMedium)
                notice?.let {
                    Text(it, color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        }
        if (!sourcesLoaded) { item(key = "section:loading") { Text("Loading…") }; return@LazyColumn }
        if (enabled && !changingEnabled && activeSelection == null) item(key = "section:release") {
            gate?.let { PublicReleaseReview(it, onReviewAdd) }
        }
        if (enabled && !changingEnabled && activeSelection == null) item(key = "section:manifest") {
            gate?.let { owner ->
                PublicManifestReview(owner, onReviewAdd, watch?.takeUnless { watchSourceChanging }) { address ->
                    saveSource("", address, FeedSubscription.Kind.FEED, null, null) {
                        if (notice == null) notice = "Subscription saved in Feeds."
                    }
                }
            }
        }
        item(key = "section:feeds") {
            FeedsSection(subs, enabled, jobs.keys, signInUpdating, watch, watchSourceChanging, ::setSourceWatched,
                savedFilters, ::setSourceAlertFilter, gate = gate,
                sourceTicket = { source -> if (source.id in signInUpdating) null else store?.ticket(source) },
                onRefresh = ::refresh, onRemove = { sub ->
                val s = store ?: return@FeedsSection
                jobs.remove(sub.id)?.cancel()
                jobs.remove(SEARCH + sub.id)?.cancel()
                clearWatchedSearch(sub.id)
                DiscoveryResults.states.remove(sub.id)
                DiscoveryResults.searchStates.remove(sub.id)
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
                        notice = if (removed) null else "The source or its scheduled search could not be removed."
                    }
                }
            }, onAdd = ::saveSource, onReplaceKey = { sub, key, done ->
                val s = store ?: return@FeedsSection
                jobs.remove(SEARCH + sub.id)?.cancel()
                DiscoveryResults.searchStates.remove(sub.id)
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    withContext(NonCancellable) {
                        val (saved, current, settings) = withContext(Dispatchers.IO) {
                            val watches = DiscoveryWatchStore(context)
                            val result = watches.replaceIndexerKey(s, sub, key)
                            syncWatch(context)
                            Triple(result, s.list(), watches.settings())
                        }
                        clearWatchedSearch(sub.id)
                        watch = settings
                        notice = when (saved) {
                            is FeedSubscriptionStore.Saved.Persisted -> "The key for ${sub.label} was replaced."
                            is FeedSubscriptionStore.Saved.MemoryOnly ->
                                "The new key is active until Chunks closes. Its replacement on disk could not be confirmed."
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
                jobs.remove(sub.id)?.cancel()
                DiscoveryResults.states.remove(sub.id)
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
                                    "Sign-in removed. Reads for this feed are held until it is reconnected."
                                    else "The sign-in for ${sub.label} was saved."
                                is FeedSubscriptionStore.Saved.MemoryOnly ->
                                    "The sign-in changed for this session. Chunks could not confirm the change on disk."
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
                    val s = store ?: return@ProwlarrConnectSection "The indexers could not be added."
                    val outcome = verified.saveSelected(s, picked, clock())
                        ?: return@ProwlarrConnectSection "Discovery changed. Read the indexers again before adding them."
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
                            jobs.remove(SEARCH + source.id)?.cancel()
                            clearWatchedSearch(source.id)
                            DiscoveryResults.searchStates.remove(source.id)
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
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Stop scheduled search on ${sub.label}") }
        }
        if (indexers.isNotEmpty()) item(key = "section:indexers") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Search indexers", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    indexers.forEach { sub ->
                        val selected = sub in selectedIndexers
                        FilterChip(selected = selected, onClick = {
                            val ids = selectedNow().map { it.id }
                            searchIds = ArrayList(if (sub.id in ids) ids - sub.id else ids + sub.id)
                            searchScopeMessage = null
                            clearSearch()
                        }, enabled = !changingEnabled && !savingSearchIds, label = { Text("${sub.label} · ${sub.host}") },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.search_source"))
                    }
                }
                Text("Remember which indexers to use for manual searches. New indexers stay unselected after saving. Scheduled searches are separate.",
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
                                    "Saved search destinations · ${ids.size} selected"
                                else "Could not confirm saved destinations. Check the selection when you reopen Discover."
                            } finally { savingSearchIds = false }
                        }
                    }) { Text("Remember selected indexers") }
                searchScopeMessage?.let { Text(it) }
                OutlinedTextField(value = queryText, onValueChange = { queryText = it.take(FeedSubscription.MAX_QUERY) },
                    label = { Text("Search indexers") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("chunks.discover.query"))
                Text(if (selectedIndexers.isEmpty()) "Choose at least one indexer to search."
                    else "Your search words are sent to " + selectedIndexers.map { it.host }.distinct().joinToString(", ") + ".",
                    style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(onClick = { search(queryText) }, enabled = !savingSearchIds && queryText.isNotBlank() && selectedIndexers.isNotEmpty(),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.search")) { GlyphLabel(R.drawable.chunks_glyph_search, "Search") }
                    if (activeQuery != null) OutlinedButton(onClick = ::clearSearch, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear search") }
                    val typed = DiscoverySavedFilterStore.normalize(queryText)
                    if (typed != null && typed !in savedSearches) OutlinedButton(onClick = { changeSavedSearch(true, typed) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.save_search")) { Text("Save this search") }
                    if (typed != null && typed in savedSearches) OutlinedButton(onClick = { changeSavedSearch(false, typed) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.remove_search")) { Text("Remove saved search") }
                }
                IndexerPageControls(queryText, selectedIndexers, !savingSearchIds) { search(queryText, it) }
                if (savedSearches.isNotEmpty()) {
                    Text("Tap a saved search to run it. Background checks need a separate review.", style = MaterialTheme.typography.bodySmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        savedSearches.forEach { saved ->
                            androidx.compose.material3.FilterChip(selected = activeQuery == saved && DiscoveryResults.requestedPage.value == null,
                                onClick = { queryText = saved; search(saved) },
                                enabled = !savingSearchIds && selectedIndexers.isNotEmpty(),
                                label = { Text("Search: $saved") },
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
                            Text("Saved check on ${sub.label}: $scheduled" + (schedule.category?.let { " · Category $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
                            val checked = DiscoveryResults.watchedSearches[sub.id]
                            if (sub !in selectedIndexers) {
                                Text("Select this indexer above to view or recheck its results.")
                            } else if (checked != null && checked.queryId == queryId && checked.update.authority?.current != false) {
                                OutlinedButton(onClick = {
                                    if (gate?.enabled == true && sub in selectedNow() && DiscoveryResults.watchedSearches[sub.id] === checked &&
                                        checked.update.authority?.current != false) {
                                        clearSearch()
                                        queryText = scheduled
                                        DiscoveryResults.searchQuery.value = scheduled
                                        DiscoveryResults.requestedPage.value = schedule.page
                                        DiscoveryResults.searchStates[sub.id] = checked.update
                                    }
                                }, enabled = !watchSourceChanging, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text("View checked results from ${sub.label}")
                                }
                            } else {
                                OutlinedButton(onClick = {
                                    if (sub !in selectedNow() || watch?.searches?.get(sub.id) != queryId ||
                                        scheduled !in savedSearches || gate?.enabled != true || savingSearchIds) return@OutlinedButton
                                    val url = schedule.request(sub, scheduled) ?: return@OutlinedButton
                                    clearSearch()
                                    queryText = scheduled
                                    DiscoveryResults.searchQuery.value = scheduled
                                    DiscoveryResults.requestedPage.value = schedule.page
                                    request(sub, url, SEARCH + sub.id, DiscoveryResults.searchStates, query = scheduled, category = schedule.category)
                                }, enabled = !watchSourceChanging, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text("Check this search on ${sub.label} now")
                                }
                            }
                        }
                        ResponsiveActionGroup(maxColumns = 2) { place ->
                            if (queryId != null) OutlinedButton(onClick = { changeSearchWatch(sub, null) },
                                enabled = !watchSourceChanging, modifier = place) {
                                Text("Stop scheduled search on ${sub.label}")
                            }
                            if (typed != null && sub in selectedIndexers) OutlinedButton(
                                onClick = { searchWatchReview = sub to typed }, enabled = !watchSourceChanging,
                                modifier = place) { Text("Review scheduling on ${sub.label}") }
                        }
                    }
                    searchWatchReview?.takeIf { (sub, search) -> sub in selectedIndexers && typed == search }?.let { (sub, search) ->
                        val existing = currentWatch.searches[sub.id]?.let(ScheduledIndexerSearch::parse)
                        var number by remember(sub, search, existing) { mutableStateOf(existing?.category?.toString().orEmpty()) }
                        val category = number.toIntOrNull()
                        val valid = number.isEmpty() || (category in 1..99999 && IndexerPage(1, category).request(sub, search) != null)
                        if ('?' !in sub.url && '#' !in sub.url) {
                            OutlinedTextField(number, { number = it }, enabled = !watchSourceChanging,
                                modifier = Modifier.testTag("chunks.discover.schedule.category"),
                                label = { Text("Scheduled category number, optional") }, singleLine = true, isError = !valid)
                            Text(if (number.isEmpty()) "Send the saved words without a category."
                                else if (valid) "Request category $category on page 1 with up to 50 results. The indexer may ignore it."
                                else "Use a category from 1 to 99999 or leave it blank.")
                        }
                        if (sub.id in currentWatch.searches) Text("This replaces the previous schedule for this indexer.")
                        Text("Check for ‘$search’ on ${sub.label} at ${sub.host}. The first check records a baseline. Later checks find new items matching your saved filters.",
                            style = MaterialTheme.typography.bodySmall)
                        if (!currentWatch.enabled) Text("Enable background checks separately to start this schedule.",
                            style = MaterialTheme.typography.bodySmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                if (valid && searchWatchReview == (sub to search) && sub in selectedNow() &&
                                    DiscoverySavedFilterStore.normalize(queryText) == search) changeSearchWatch(sub, search, category)
                            }, enabled = valid && !watchSourceChanging && !savingSearchIds,
                                modifier = Modifier.heightIn(min = 48.dp)) { Text("Schedule this saved search") }
                            OutlinedButton(onClick = { searchWatchReview = null }, enabled = !watchSourceChanging,
                                modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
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
                Text(if (activeQuery != null) "Results for “$activeQuery”" else "Results",
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                if (shownRows.isNotEmpty() || activeSelection != null)
                    OutlinedButton(onClick = {
                        selectionTicket = if (activeSelection == null) gate?.begin() else null
                    }, enabled = !changingEnabled, modifier = Modifier.heightIn(min = 48.dp)
                        .testTag("chunks.discover.select_text").semantics {
                            stateDescription = if (activeSelection == null) "Result actions available" else "Selecting result text"
                        }) { Text(if (activeSelection == null) "Select result text" else "Done selecting text") }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiscoverSort.entries.forEach { option ->
                        androidx.compose.material3.FilterChip(selected = sort == option, onClick = { sort = option },
                            label = { Text(option.label) }, modifier = Modifier.heightIn(min = 48.dp))
                    }
                }
                DiscoveryProviderOptions(providers, providerId) { providerId = it }
                if (latestOnly || allRows.any { row -> row.listings.any { it.earlier } }) {
                    FilterChip(selected = latestOnly, onClick = { latestOnly = !latestOnly },
                        label = { Text("Hide earlier results after a failed refresh") }, modifier = Modifier.heightIn(min = 48.dp))
                }
                DiscoverySourceOptions(sourceFilter) { sourceFilter = it }
                if (sort == DiscoverSort.HOSTS || groupFilter == ListingGroupFilter.SAME_SIZE) {
                    Text("Counts distinct hostnames after filtering. Earlier results stay available for comparison and do not count. Matching sizes do not verify content or prove independent sources.",
                        style = MaterialTheme.typography.bodySmall)
                }
                if (sort == DiscoverSort.BEST_SEEDS || sort == DiscoverSort.BEST_PEERS) {
                    Text("Shows the highest reported count among matching listings for each magnet. Counts can be stale. Compare listings before adding.")
                }
                if (groupFilter != ListingGroupFilter.ALL || allRows.any { it.listings.size > 1 }) {
                    ListingGroupOptions(groupFilter) { groupFilter = it }
                }
                OutlinedTextField(value = filterText, onValueChange = { filterText = it.take(200) },
                    label = { Text("Filter results") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("chunks.discover.filter"))
                OutlinedButton(onClick = { showFilterHelp = !showFilterHelp },
                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                        stateDescription = if (showFilterHelp) "Expanded" else "Collapsed"
                    }) { Text("Filter examples") }
                if (showFilterHelp) {
                    Text("Use a title word to include it, or -word to exclude it. All included terms must match.",
                        style = MaterialTheme.typography.bodySmall)
                    Text("Listing facts: provider:example.org, category:2000, minsize:500MiB, maxsize:2GiB, minseeds:5, freeleech:yes, maxfiles:20, mingrabs:10, age:7d. For a fixed publication date use age:2024-02-29 or age:2024-02-01..2024-02-29 (both days included, UTC). Use an underscore for a space in a category.",
                        style = MaterialTheme.typography.bodySmall)
                    Text("Title attributes: episode:s01e02, season:1, min:720p, max:2160p, res:1080p, codec:x265, audio:ddp, audio:flac, source:web, lang:french, hdr:yes.",
                        style = MaterialTheme.typography.bodySmall)
                    Text("Expert: regex:^distro\\s, with up to 100 characters and no counted repetition. Use - before a term to exclude matches.",
                        style = MaterialTheme.typography.bodySmall)
                }
                filter.describe()?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("chunks.discover.filter_explained")) }
                if (filter.invalid.isNotEmpty()) Text("Not understood, so ignored: " + filter.invalid.joinToString(", "),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("chunks.discover.filter_invalid"))
                SavedFiltersRow(savedFilters, filterText, allRows, now, isSeen = { seenRevision >= 0 && seenStore?.isSeen(it) == true },
                    onApply = { filterText = it }, onSave = { changeSavedFilter(true, it) }, onRemove = { changeSavedFilter(false, it) })
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = hideSeen, role = Role.Switch, onValueChange = { hideSeen = it }
                ), verticalAlignment = Alignment.CenterVertically) {
                    Text("Hide items already reviewed", Modifier.weight(1f))
                    ChunksSwitch(identity = "hide-reviewed", checked = hideSeen, onCheckedChange = null)
                }
                if (canFilterMatches) WatchMatchFilter(matchesOnly) { matchesOnly = it }
                val hidden = allRows.size - shownRows.size
                Text(when {
                    allRows.isEmpty() && activeQuery != null -> "No results for this search yet."
                    allRows.isEmpty() -> "No results yet. Refresh a feed to see its items."
                    hidden == 0 && activeQuery != null -> "${allRows.size} results from your indexers"
                    hidden == 0 -> "${allRows.size} items from your feeds"
                    else -> "${shownRows.size} of ${allRows.size} items shown · $hidden hidden by filter or review history"
                }, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("chunks.discover.count"))
                if (filteredOut.isNotEmpty()) {
                    OutlinedButton(onClick = { showHidden = !showHidden },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.why_hidden")
                            .semantics { stateDescription = if (showHidden) "Expanded" else "Collapsed" }) {
                        Text(if (showHidden) "Hide the reasons" else if (filteredOut.size == 1) "Why 1 listing is hidden"
                            else "Why ${filteredOut.size} listings are hidden")
                    }
                    if (showHidden) filteredOut.take(MAX_EXPLAINED).forEach { (listing, reason) ->
                        Text("${listing.entry.title} · ${listing.label} — hidden: $reason", style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("chunks.discover.hidden_reason"))
                    }
                    if (showHidden && filteredOut.size > MAX_EXPLAINED) Text("and ${filteredOut.size - MAX_EXPLAINED} more",
                        style = MaterialTheme.typography.bodySmall)
                }
                if (seenStore != null && seenStore.size > 0) OutlinedButton(onClick = {
                    scope.launch { withContext(Dispatchers.IO) { seenStore.clear() }; seenRevision++ }
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Forget review history") }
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
        Text("Background checks", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = settings.enabled, role = Role.Switch, onValueChange = { onChange(settings.copy(enabled = it)) }
        ).testTag("chunks.discover.watch"), verticalAlignment = Alignment.CenterVertically) {
            Text(if (settings.searches.isEmpty()) "Check my feeds in the background" else "Check my feeds and saved searches in the background",
                Modifier.weight(1f))
            ChunksSwitch(identity = "feed-watch", checked = settings.enabled, onCheckedChange = null)
        }
        Text("Chunks asks Android to check your chosen feeds and scheduled searches when a network is available. Android " +
            "decides the exact time and may delay checks to save battery; after the device restarts, checks resume once " +
            "you open Discover. The first check of a source only notes what is already there. Later, new items that " +
            "match your saved filters (or any new item if you have none) are available to review. " +
            (if (settings.notifyNewItems) "Alerts can post one count-only notification after a check. " else "Alerts are off. ") +
            "Adjust alerts in Options → Notifications. Turning Discovery off stops all checks.",
            style = MaterialTheme.typography.bodySmall)
        Text(if (settings.selectedSources == null) "Background checks include saved RSS and Atom feeds. Choose individual feeds in Sources."
            else "Background checks use the feeds you select in Sources. New feeds need your selection.",
            style = MaterialTheme.typography.bodySmall)
        if (settings.enabled) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DiscoveryWatchPolicy.INTERVALS_MINUTES.forEach { minutes ->
                androidx.compose.material3.FilterChip(selected = settings.intervalMinutes == minutes,
                    onClick = { onChange(settings.copy(intervalMinutes = minutes)) },
                    label = { Text(if (minutes < 60) "Every $minutes min" else if (minutes == 60) "Every hour" else "Every ${minutes / 60} hours") },
                    modifier = Modifier.heightIn(min = 48.dp))
            }
        }
        if (settings.enabled) Text(lastCheck?.let {
            "Last background check: " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                java.text.DateFormat.SHORT).format(java.util.Date(it))
        } ?: "No background check has run yet.", style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("chunks.discover.watch_status"))
        if (settings.enabled) failing.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        if (settings.enabled) FeedNotificationAccess()
    }
}

@Composable
private fun FeedNotificationAccess() {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(NotificationManager::class.java) } ?: return
    var notificationState by remember(manager) { mutableStateOf(feedNotificationState(manager)) }
    var settingsUnavailable by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { notificationState = feedNotificationState(manager) }
    val (appBlocked, channelBlocked) = notificationState
    if (!appBlocked && !channelBlocked) return

    Text("Feed notifications are blocked in Android settings. You can still refresh and review your feeds in Discover.",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    OutlinedButton(onClick = {
        val destination = if (appBlocked) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        else Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_CHANNEL_ID, DiscoveryWatch.CHANNEL_ID)
        settingsUnavailable = try {
            context.startActivity(destination.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            false
        } catch (_: ActivityNotFoundException) { true } catch (_: SecurityException) { true }
    }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Open feed notification settings") }
    if (settingsUnavailable) Text("Android notification settings could not be opened.",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

private fun feedNotificationState(manager: NotificationManager): Pair<Boolean, Boolean> =
    !manager.areNotificationsEnabled() to
        (manager.getNotificationChannel(DiscoveryWatch.CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE)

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
                label = { Text(if (rows.isEmpty()) text else "$text · $fresh new") },
                modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.saved_filter"))
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (current != null && current !in saved) OutlinedButton(onClick = { onSave(current) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.save_filter")) { Text("Save this filter") }
        if (current != null && current in saved) OutlinedButton(onClick = { onRemove(current) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.remove_filter")) { Text("Remove saved filter") }
    }
}

@Composable
private fun FeedsSection(
    subs: List<FeedSubscription>,
    enabled: Boolean,
    refreshing: Set<String>,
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
        Text("Feeds", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        if (subs.isEmpty()) Text("No feeds yet. Add an RSS or Atom feed address below.", style = MaterialTheme.typography.bodySmall)
        subs.forEach { sub ->
            val state = DiscoveryResults.states[sub.id].fromCurrentSource(sub)
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val indexer = sub.kind == FeedSubscription.Kind.TORZNAB
                    val source = if (indexer) "Torznab indexer · contacts ${sub.host}" else "RSS/Atom feed · contacts ${sub.host}"
                    val status = when {
                        !indexer -> feedStatus(state, enabled)
                        sub.apiKey == null -> "Sign-in removed. Save a new key to use this source."
                        enabled && watch?.searches?.containsKey(sub.id) == true ->
                            if (watch.enabled) "Scheduled search enabled." else "Scheduled search paused."
                        enabled -> "Manual search only."
                        else -> "Not searched while Discovery is off."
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
                                modifier = place) { Text("Copy source status") }
                            OutlinedButton(onClick = { copyReview = null }, modifier = place) {
                                Text("Done reviewing source status")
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
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Review source status for ${sub.label}") }
                    }
                    if (review == null) {
                        val expired = sub.signIn?.expiresAt?.let { clock() >= it } == true
                        val needsSignIn = sub.requiresSignIn && sub.signIn == null
                        if (!indexer && sub.requiresSignIn) Text(when {
                            expired -> DiscoveryFeedFetcher.SIGN_IN_EXPIRED
                            needsSignIn -> DiscoveryFeedFetcher.SIGN_IN_REQUIRED
                            else -> "Uses a sign-in saved only for this feed."
                        }, style = MaterialTheme.typography.bodySmall)
                        if (!indexer && watch != null) {
                            val watched = watch.watches(sub.id)
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(watched,
                                enabled = enabled && !watchSourceChanging && sub.id !in signInUpdating,
                                role = Role.Switch, onValueChange = { onWatchSource(sub, it) })
                                .testTag("chunks.discover.watch_source"), verticalAlignment = Alignment.CenterVertically) {
                                Text("Include ${sub.label} in background checks", Modifier.weight(1f))
                                ChunksSwitch(identity = "feed-watch-source", checked = watched, onCheckedChange = null)
                            }
                            if (enabled && watched) SourceAlertFilter(sub, state as? FeedRefreshState.Updated, clock, watch.alertFilters[sub.id], savedFilters,
                                !watchSourceChanging && sub.id !in signInUpdating) { onAlertFilter(sub, it) }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (!indexer) Button(onClick = { onRefresh(sub) },
                                enabled = enabled && sub.id !in refreshing && sub.id !in signInUpdating && !expired && !needsSignIn,
                                modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.refresh")) {
                                Text(if (sub.id in refreshing) "Refreshing…" else "Refresh")
                            }
                            if (confirmRemove == sub.id) {
                                OutlinedButton(onClick = { confirmRemove = null; onRemove(sub) }, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text("Confirm remove feed")
                                }
                                OutlinedButton(onClick = { confirmRemove = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Keep") }
                            } else OutlinedButton(onClick = { confirmRemove = sub.id }, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text("Remove feed")
                            }
                            if (indexer && replacing != sub.id) OutlinedButton(onClick = { confirmSensitive("Change a saved key") { replacing = sub.id; newKey = "" } },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.replace_key")
                                    .semantics { contentDescription = "Replace key for ${sub.label}" }) { Text("Replace key…") }
                            if (!indexer && editingSignIn != sub.id) OutlinedButton(onClick = {
                                val edit = { editingSignIn = sub.id; signInDraft = FeedSignInDraft() }
                                if (sub.signIn == null) edit() else confirmSensitive("Change a saved sign-in", edit)
                            }, modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.edit_feed_signin")) {
                                Text(if (sub.signIn == null) "Set feed sign-in" else "Replace feed sign-in")
                            }
                            if (sub.signIn != null && revokeSignIn != sub.id) OutlinedButton(onClick = { revokeSignIn = sub.id },
                                modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove sign-in…") }
                        }
                        if (revokeSignIn == sub.id) {
                            Text("This feed stays saved. Chunks stops reading it until you save a new sign-in.")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { confirmSensitive("Remove a saved sign-in") { onChangeSignIn(sub, null) { revokeSignIn = null } } },
                                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove feed sign-in") }
                                OutlinedButton(onClick = { revokeSignIn = null },
                                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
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
                                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Save feed sign-in") }
                                OutlinedButton(onClick = { editingSignIn = null; signInDraft = FeedSignInDraft() },
                                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                            }
                        }
                        if (indexer && replacing == sub.id) {
                            Text("The new key replaces the saved one for ${sub.host} only. It is sent only with your searches " +
                                "to that site.", style = MaterialTheme.typography.bodySmall)
                            SecurePasswordInput(value = newKey, onValueChange = { newKey = it.take(200) },
                                label = "New API key",
                                modifier = Modifier.fillMaxWidth().testTag("chunks.discover.new_key"))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { onReplaceKey(sub, newKey.trim()) { replacing = null; newKey = "" } },
                                    enabled = FeedSubscription.validApiKey(newKey.trim()),
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.save_key")) { Text("Save new key") }
                                OutlinedButton(onClick = { replacing = null; newKey = "" }, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text("Cancel")
                                }
                            }
                        }
                    }
                }
            }
        }
        Text("Add a feed or indexer", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.compose.material3.FilterChip(selected = kind == FeedSubscription.Kind.FEED,
                onClick = { kind = FeedSubscription.Kind.FEED }, label = { Text("RSS/Atom feed") },
                modifier = Modifier.heightIn(min = 48.dp))
            androidx.compose.material3.FilterChip(selected = kind == FeedSubscription.Kind.TORZNAB,
                onClick = { kind = FeedSubscription.Kind.TORZNAB }, label = { Text("Torznab indexer") },
                modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.kind_torznab"))
        }
        OutlinedTextField(value = label, onValueChange = { label = it.take(80) }, label = { Text("Name (optional)") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        val indexerForm = kind == FeedSubscription.Kind.TORZNAB
        OutlinedTextField(value = url, onValueChange = { url = it.take(4096) },
            label = { Text(if (indexerForm) "Torznab API address (https://…/api)" else "Feed address (https://…)") },
            singleLine = true, modifier = Modifier.fillMaxWidth().testTag("chunks.discover.feed_url"))
        io.github.gamesbyian.chunks.HomeServiceAccess(url, io.github.gamesbyian.chunks.HomeServices.Use.SOURCES, enabled = true)
        if (indexerForm) SecurePasswordInput(value = apiKey, onValueChange = { apiKey = it.take(200) },
            label = "API key",
            modifier = Modifier.fillMaxWidth().testTag("chunks.discover.api_key"))
        val feedDraft = newFeedSignIn.takeUnless { indexerForm }
        if (!indexerForm) {
            OutlinedButton(onClick = { newFeedSignIn = if (feedDraft == null) FeedSignInDraft() else null },
                modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.discover.require_feed_signin")) {
                Text(if (feedDraft == null) "This feed requires sign-in" else "Use public feed access")
            }
            feedDraft?.let { FeedSignInFields(it) { draft -> newFeedSignIn = draft } }
        }
        val check = remember(url) { TorrentLinkCheck.inspect(url) }
        when (check) {
            is TorrentLinkCheck.Fetchable -> Text(
                "Chunks will contact ${check.uri.host} " + (if (indexerForm) "when you search" else "when you refresh or turn on background feed checks") +
                    " while Discovery is on. The address" + (if (indexerForm) " and API key are" else ", including any key in it, is") +
                    " stored encrypted on this device, used only for this source and never shown in full.",
                style = MaterialTheme.typography.bodySmall)
            is TorrentLinkCheck.Problem -> Text(
                if (check.message == TorrentLinkCheck.CREDENTIALS) DiscoveryFeedFetcher.CREDENTIALS else DiscoveryFeedFetcher.NOT_HTTPS,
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
            Text(if (indexerForm) "Save indexer" else "Save feed")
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
        null -> "Alerts follow saved filters"
        DiscoveryWatchPolicy.ANY_NEW_ITEM -> "Alerts for any new item"
        else -> choices[selected]?.let { "Alert filter · $it" } ?: "Saved alert filter unavailable. Alerts held."
    }
    Text(summary, style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Filter alerts for $label…")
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
    fun preview(id: String?) = counts?.get(id)?.let { if (it == 1) " · 1 match" else " · $it matches" }.orEmpty()
    fun select(value: String?) {
        open = false
        if (value != selected) choose(value)
    }
    ReviewableAlertDialog(onDismissRequest = { open = false }, title = { Text("Alert filter for $label") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("This feed starts a fresh alert baseline when you change its filter. Refresh and Discover still show the full feed.")
            Text(when {
                sample == null -> "Refresh this feed to preview matches here."
                counts == null -> "Checking filters on this device…"
                else -> "Matches from the last refresh, assuming every item was new and unreviewed" +
                    (if (sample.truncated) " (partial results)." else ".") +
                    " This preview sends no alerts."
            })
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = { select(null) }, modifier = place) { Text("Follow all saved filters" + preview(null)) }
                OutlinedButton(onClick = { select(DiscoveryWatchPolicy.ANY_NEW_ITEM) },
                    modifier = place) { Text("Alert on any new item" + preview(DiscoveryWatchPolicy.ANY_NEW_ITEM)) }
            }
            choices.forEach { (id, text) ->
                OutlinedButton(onClick = { select(id) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Use filter · $text" + preview(id)) }
            }
        }
    }, confirmButton = {
        TextButton(onClick = { open = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") }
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

private const val SEARCH = "search:"

private fun searchStatus(state: FeedRefreshState?): String = when (state) {
    null -> "not searched"
    FeedRefreshState.Refreshing -> "searching…"
    is FeedRefreshState.Updated -> "${state.entries.size} results" + if (state.truncated) " (first ${FeedParser.MAX_ENTRIES} only)" else ""
    is FeedRefreshState.Failed -> state.message
}

private fun feedStatus(state: FeedRefreshState?, enabled: Boolean): String = when (state) {
    null -> if (enabled) "Not refreshed yet" else "Not read while Discovery is off"
    FeedRefreshState.Refreshing -> "Refreshing…"
    is FeedRefreshState.Updated -> "Updated ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(state.atMillis))} · " +
        "${state.entries.size} items" + if (state.truncated) " (first ${FeedParser.MAX_ENTRIES} only)" else ""
    is FeedRefreshState.Failed -> state.message + (state.previous?.let { " Showing the earlier list." } ?: "")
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
                    Text("Reported sizes differ for this magnet. Check the listing before adding.",
                        color = MaterialTheme.colorScheme.error)
                }
                Text("Distinct hosts in latest listings · ${latestHostCount(row.listings)}",
                    style = MaterialTheme.typography.bodySmall)
                val currentIndex = comparisonIndex
                if (currentIndex == null) {
                    OutlinedButton(onClick = { onCompare(0) }, modifier = Modifier.heightIn(min = 48.dp)
                        .testTag("chunks.discover.compare")) { Text("Compare ${row.listings.size} listings") }
                    Text("Matching magnet identity · " + row.feedLabels.joinToString(", "),
                        style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("Listing ${currentIndex + 1} of ${row.listings.size} · matching magnet identity",
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onCompare(currentIndex - 1) }, enabled = currentIndex > 0,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Previous listing") }
                        OutlinedButton(onClick = { onCompare(currentIndex + 1) },
                            enabled = currentIndex < row.listings.lastIndex,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Next listing") }
                        ListingPicker(row, currentIndex, onCompare)
                        OutlinedButton(onClick = { onCompare(null) },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Close comparison") }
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
                        .semantics { contentDescription = "Copy full title for ${e.title}" }) {
                    Text("Copy full title")
                }
                ResultValues(listing, clipboard)
            } else {
                val seen = isSeen(listing)
                ResultInformation(listing, seen)
                val chosen = row.listings.size == 1 || comparisonIndex != null
                if (chosen && listing.watchMatch && !listing.earlier && !seen) {
                    if (e.magnet != null) Text("Review history applies to this magnet across feeds.",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { onReview(listing, null) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("chunks.discover.mark_reviewed")) {
                        Text("Mark reviewed without adding")
                    }
                }
                if (source != null && chosen) {
                    Button(onClick = { onReview(listing, source) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag("chunks.discover.review_add")) { Text("Review in Add") }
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
        Text("Only matches from background checks", Modifier.weight(1f))
        ChunksSwitch(identity = "watch-matches", checked = checked, onCheckedChange = null)
    }
    if (checked) Text("Matches stay with each feed’s latest results until the next refresh or app restart.",
        style = MaterialTheme.typography.bodySmall)
}

/** Never include a provider URL, tracker string, magnet parameters or opaque item key. */
internal fun resultCopyValues(listing: DiscoverListing): List<Pair<String, String>> = buildList {
    val item = listing.entry
    add("Source host" to listing.host)
    if (item.magnetIdentity != null) {
        val topics = io.github.gamesbyian.chunks.model.TorrentMagnetTopics.parse(requireNotNull(item.magnet))
        topics.btih?.let { add("Listed v1 info hash" to it) }
        topics.btmh?.let { add("Listed v2 info hash" to it) }
    }
    item.sizeBytes?.let {
        add("Displayed size" to sizeText(it))
        add("Exact bytes" to it.toString())
    }
    item.publishedAtMillis?.let { add("Published UTC" to java.time.Instant.ofEpochMilli(it).toString()) }
    add("Checked UTC" to java.time.Instant.ofEpochMilli(listing.snapshot.atMillis).toString())
    item.seeders?.let { add("Reported seeders" to it.toString()) }
    item.peers?.let { add("Reported peers" to it.toString()) }
    item.terms.describe().forEach { add("Indexer says" to it) }
}

@Composable
private fun ResultValues(listing: DiscoverListing, clipboard: io.github.gamesbyian.chunks.InformationClipboard) {
    var expanded by remember(listing, clipboard) { mutableStateOf(false) }
    OutlinedButton({ expanded = !expanded }, Modifier.heightIn(min = 48.dp)
        .semantics { contentDescription = "Copy result values for ${listing.entry.title}" }) {
        Text(if (expanded) "Hide result values" else "Copy result values…")
    }
    if (expanded) {
        Text("Values from this listing. Torrent contents are unverified.")
        for ((label, value) in remember(listing) { resultCopyValues(listing) }) {
            OutlinedButton({ clipboard.copy(value) }, Modifier.heightIn(min = 48.dp)
                .semantics { contentDescription = "Copy $label for ${listing.entry.title}" }) {
                Text("$label · $value")
            }
        }
    }
}

@Composable
private fun ResultInformation(listing: DiscoverListing, seen: Boolean) {
    val e = listing.entry
    Text(e.title, fontWeight = FontWeight.Bold)
    if (listing.watchMatch) Text("Matched a background check", style = MaterialTheme.typography.labelLarge)
    val checked = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(listing.snapshot.atMillis))
    Text("From ${listing.label} · ${listing.host}", style = MaterialTheme.typography.bodySmall)
    Text(if (listing.earlier) "Earlier results · checked $checked" else "Checked $checked",
        style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues { time("Checked", listing.snapshot.atMillis) })
    val facts = listOfNotNull(
        e.sizeBytes?.let(::sizeText) ?: "Size unknown",
        e.publishedAtMillis?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) }
            ?: "Publish date unknown",
        e.category ?: "Category unknown",
        e.categoryCodes.takeIf { it.isNotEmpty() }?.joinToString(", ") { "#$it" },
        e.seeders?.let { "$it seeders" + (e.peers?.let { p -> " · $p peers" } ?: "") + " (reported by indexer)" }
            ?: e.peers?.let { "$it peers (reported by indexer) · Seeders unknown" },
        if (seen) "Reviewed before" else "New")
    Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.exactValues { bytes("Size", e.sizeBytes); time("Published", e.publishedAtMillis) })
    e.terms.describe().takeIf { it.isNotEmpty() }?.let {
        Text("Indexer says: " + it.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("chunks.discover.listing_terms"))
    }
    ReleaseTags.of(e.title).summary()?.let {
        Text("Title says: $it", style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("chunks.discover.release_tags"))
    }
    val sourceLabel = when {
        e.magnet != null && e.infoHash == null -> "V2 magnet · choose This device for metadata review"
        DiscoverySourceFilter.HYBRID.accepts(e) -> "Hybrid magnet · V1 and V2"
        e.magnet != null -> "Magnet link"
        e.torrentLink != null -> "Torrent file link from " +
            (TorrentLinkCheck.inspect(e.torrentLink) as? TorrentLinkCheck.Fetchable)?.uri?.host.orEmpty()
        e.conflictingIdentity -> "This source lists conflicting torrent hashes or an unsupported magnet. Check the original listing before adding."
        e.insecureLinkOnly -> "This item only has an http:// torrent link. Chunks fetches HTTPS only."
        else -> "This item has no usable magnet or HTTPS .torrent link."
    }
    Text(sourceLabel, style = MaterialTheme.typography.bodySmall)
}

private const val MAX_EXPLAINED = 50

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
        stateDescription = if (expanded) "Expanded" else "Collapsed"
    }) {
        Text(if (active < 0) "Filter by feed or indexer" else "Showing ${active + 1} · ${providers[active].label}")
    }
    if (!expanded) return
    Text("Only changes this list. Searches and background checks keep their selected sources.")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = selected == null, onClick = { choose(null); expanded = false },
            label = { Text("All subscriptions") }, modifier = button)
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
        .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }) {
        Text("Source type · ${current.label}")
    }
    if (expanded) {
        Text("Filters this view only. Magnet versions come from the link. Saved filters and alerts are unchanged.",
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
        Text("Jump to listing")
    }
    if (!open) return
    ReviewableAlertDialog(onDismissRequest = { open = false }, title = { Text("Compare sources") }, text = {
        LazyColumn(Modifier.width(360.dp).heightIn(max = 400.dp)) {
            items(row.listings.size) { index ->
                val listing = row.listings[index]
                val size = listing.entry.sizeBytes?.let { "$it bytes" } ?: "Size unknown"
                val seeds = listing.entry.seeders?.let { "$it reported seeders" } ?: "Seeders unknown"
                val peers = listing.entry.peers?.let { "$it reported peers" } ?: "Peers unknown"
                val state = if (listing.earlier) " · Earlier result" else ""
                OutlinedButton(onClick = {
                    open = false
                    choose(index)
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag("chunks.discover.jump.$index")) {
                    Column {
                        Text("${index + 1}. ${listing.label} · ${listing.host}" +
                            if (index == current) " · Current" else "")
                        Text(listing.entry.title, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text("$size · $seeds · $peers$state", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }, confirmButton = {
        TextButton(onClick = { open = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") }
    })
}

@Composable
private fun ListingGroupOptions(current: ListingGroupFilter, select: (ListingGroupFilter) -> Unit) {
    Text("Compare matching listings", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ListingGroupFilter.entries.forEach { option ->
            FilterChip(selected = current == option, onClick = { select(option) },
                label = { Text(option.label) }, modifier = Modifier.heightIn(min = 48.dp))
        }
    }
    if (current != ListingGroupFilter.ALL) Text(
        "Only listings that pass the other filters count. Saved filters and alerts are unchanged.",
        style = MaterialTheme.typography.bodySmall)
}
