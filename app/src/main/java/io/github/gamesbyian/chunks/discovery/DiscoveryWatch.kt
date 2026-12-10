package io.github.gamesbyian.chunks.discovery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Optional background feed checks (D-DISCOVERY-20261029; INTAKE-QUEUE-AND-POLICIES "Subscriptions").
 * Their own consent, separate from Enable Discovery, and Discovery-off always prevails: no check
 * starts, and one in flight stops at its next step. Android decides when a check actually runs;
 * nothing here promises continuous scanning. A first check of a feed only records what is
 * already there (no backlog). Later new items that match the saved filters (or any new item when
 * none are saved), and that were not already reviewed, are counted for one count-only
 * notification. An explicitly reviewed saved search may also be observed on one exact
 * indexer. Nothing is ever added or started.
 */
internal object DiscoveryWatchPolicy {
    val INTERVALS_MINUTES = listOf(30, 60, 180, 720)
    const val DEFAULT_INTERVAL_MINUTES = 60
    const val MAX_BACKOFF_MS = 24L * 60 * 60 * 1000
    const val MAX_KNOWN = 1000
    const val MAX_SEARCH_WATCHES = 4

    /** A null digest list means no successful check. An empty list is a valid baseline. */
    data class FeedState(val nextDueMillis: Long, val failures: Int, val known: List<String>?, val fullTopics: Boolean = false)

    data class Outcome(val states: Map<String, FeedState>, val newMatches: Int, val checked: Int, val stopped: Boolean)

    /** A truncated digest of an item key, so the store does not list item addresses or hashes. */
    fun digest(key: String): String = MessageDigest.getInstance("SHA-256")
        .digest(key.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

    const val ANY_NEW_ITEM = "any"
    fun filterIdentity(filter: String): String = MessageDigest.getInstance("SHA-256")
        .digest(filter.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun backoff(intervalMs: Long, failures: Int): Long =
        minOf(MAX_BACKOFF_MS, intervalMs shl minOf(failures, 10)).coerceAtLeast(intervalMs)

    /**
     * One pass over the due feeds. [fetch] performs the gate-checked request and returns
     * [FeedFetch.Stopped] once Discovery is off, which ends the pass at once.
     */
    fun run(
        subs: List<FeedSubscription>,
        previous: Map<String, FeedState>,
        filters: List<String>,
        intervalMs: Long,
        now: Long,
        isSeen: (String) -> Boolean,
        fetch: (FeedSubscription) -> FeedFetch,
        onFetched: (FeedSubscription, FeedFetch.Fetched) -> Unit = { _, _ -> },
        alertFilters: Map<String, String> = emptyMap(),
        watchedIndexers: Set<String> = emptySet()
    ): Outcome {
        val targets = subs.filter { it.kind == FeedSubscription.Kind.FEED || it.id in watchedIndexers }
        // Removed feeds leave no state behind.
        val states = previous.filterKeys { id -> targets.any { it.id == id } }.toMutableMap()
        val parsedFilters = filters.associate { filterIdentity(it) to DiscoveryFilter.parse(it) }
        val fresh = mutableSetOf<String>()
        var checked = 0
        for (sub in targets) {
            val state = states[sub.id]
            if (state != null && now < state.nextDueMillis) continue
            when (val result = fetch(sub)) {
                FeedFetch.Stopped -> return Outcome(states, fresh.size, checked, stopped = true)
                is FeedFetch.Refused -> {
                    val failures = (state?.failures ?: 0) + 1
                    states[sub.id] = FeedState(now + backoff(intervalMs, failures), failures, state?.known, state?.fullTopics == true)
                }
                is FeedFetch.Fetched -> {
                    checked++
                    onFetched(sub, result)
                    val entries = result.parse.entries
                    val current = entries.map { digest(it.magnetIdentity ?: it.key) }
                    state?.known?.let { baseline ->
                        val known = baseline.toHashSet()
                        val alertFilter = alertFilters[sub.id]
                        for ((index, entry) in entries.withIndex()) {
                            val key = entry.reviewKey(sub.id)
                            // An old v1 digest cannot distinguish the hybrid discussed at that time.
                            // Suppress a replay on the first successful migrated check only.
                            val knownFromLegacyWatch = state?.fullTopics != true && entry.magnetIdentity != entry.key &&
                                digest(entry.key) in known
                            if (current[index] in known || knownFromLegacyWatch || key in fresh || isSeen(key)) continue
                            val eligible = when (alertFilter) {
                                null -> parsedFilters.isEmpty() || parsedFilters.values.any { it.matches(entry, now, sub.host) }
                                ANY_NEW_ITEM -> true
                                else -> parsedFilters[alertFilter]?.takeIf { !it.isEmpty && it.invalid.isEmpty() }
                                    ?.matches(entry, now, sub.host) == true
                            }
                            if (eligible) {
                                fresh += key
                            }
                        }
                    }
                    // Newest observation first; older digests are dropped beyond the bound.
                    val known = (current + state?.known.orEmpty()).distinct().take(MAX_KNOWN)
                    states[sub.id] = FeedState(now + intervalMs, 0, known, fullTopics = true)
                }
            }
        }
        return Outcome(states, fresh.size, checked, stopped = false)
    }
}

/** Device-private watch settings and per-feed check state (digests only). */
internal class DiscoveryWatchStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private enum class WatchEdit { SCHEDULE, ALERTS, SOURCES, FILTERS, SEARCHES }

    data class Settings(val enabled: Boolean = false, val intervalMinutes: Int = DiscoveryWatchPolicy.DEFAULT_INTERVAL_MINUTES,
        /** Existing users who opted into background alerts keep that choice on upgrade. */
        val notifyNewItems: Boolean = true,
        /** Null preserves the original all-feeds selection until the person configures individual sources. */
        val selectedSources: Set<String>? = null,
        val alertFilters: Map<String, String> = emptyMap(),
        val searches: Map<String, String> = emptyMap()) {
        fun watches(id: String): Boolean = selectedSources?.contains(id) ?: true
    }

    fun settings(): Settings = synchronized(settingsLock) {
        try {
            val selected = when {
                unconfirmedSelections.containsKey(prefs) || unconfirmedAlertFilters.containsKey(prefs) -> emptySet()
                !prefs.contains(K_SELECTED) -> null
                else -> prefs.getStringSet(K_SELECTED, null)?.toSet()?.takeIf(::validSelection).orEmpty()
            }
            Settings(!unconfirmedSchedules.containsKey(prefs) && prefs.getBoolean(K_ENABLED, false),
                prefs.getInt(K_INTERVAL, DiscoveryWatchPolicy.DEFAULT_INTERVAL_MINUTES)
                    .takeIf { it in DiscoveryWatchPolicy.INTERVALS_MINUTES } ?: DiscoveryWatchPolicy.DEFAULT_INTERVAL_MINUTES,
                !unconfirmedNotifications.containsKey(prefs) && prefs.getBoolean(K_NOTIFY, true),
                selected, unconfirmedAlertFilters[prefs] ?: decodeAlertFilters(prefs.getString(K_ALERT_FILTERS, "{}")),
                if (prefs in unconfirmedSearches) emptyMap() else decodeSearches())
        } catch (_: RuntimeException) { Settings(notifyNewItems = false, selectedSources = emptySet()) }
        catch (_: org.json.JSONException) { Settings(notifyNewItems = false, selectedSources = emptySet()) }
    }

    fun setSettings(settings: Settings): Boolean = synchronized(settingsLock) {
        generation = Any()
        commitWatch {
            putBoolean(K_ENABLED, settings.enabled).putInt(K_INTERVAL, settings.intervalMinutes)
            putBoolean(K_NOTIFY, settings.notifyNewItems)
            if (settings.selectedSources == null) remove(K_SELECTED)
            else putStringSet(K_SELECTED, settings.selectedSources)
            putString(K_ALERT_FILTERS, JSONObject(settings.alertFilters).toString())
            putString(K_SEARCHES, JSONObject(settings.searches).toString())
        }
    }

    fun setWatchSchedule(enabled: Boolean, minutes: Int): Boolean = synchronized(settingsLock) {
        if (minutes !in DiscoveryWatchPolicy.INTERVALS_MINUTES) return@synchronized false
        generation = Any()
        val confirmed = try {
            commitWatch(WatchEdit.SCHEDULE) { putBoolean(K_ENABLED, enabled).putInt(K_INTERVAL, minutes) } &&
                prefs.getBoolean(K_ENABLED, !enabled) == enabled && prefs.getInt(K_INTERVAL, -1) == minutes
        } catch (_: RuntimeException) { false }
        if (confirmed) unconfirmedSchedules.remove(prefs)
        else {
            unconfirmedSchedules[prefs] = true
            commitWatch()
        }
        confirmed
    }

    fun setNotifications(allowed: Boolean): Boolean = synchronized(settingsLock) {
        generation = Any()
        val confirmed = try {
            commitWatch(WatchEdit.ALERTS) { putBoolean(K_NOTIFY, allowed) } && prefs.getBoolean(K_NOTIFY, !allowed) == allowed
        } catch (_: RuntimeException) { false }
        if (confirmed) unconfirmedNotifications.remove(prefs)
        else {
            unconfirmedNotifications[prefs] = true
            // A failed commit can still change SharedPreferences' in-process cache.
            // Keep watch reads available and remove the tentative alert permission.
            commitWatch()
        }
        confirmed
    }

    private fun commitWatch(reviewed: WatchEdit? = null,
                            edit: android.content.SharedPreferences.Editor.() -> Unit = {}): Boolean = try {
        val writer = prefs.edit().apply(edit)
        if (reviewed != WatchEdit.SCHEDULE && unconfirmedSchedules.containsKey(prefs)) writer.putBoolean(K_ENABLED, false)
        if (reviewed != WatchEdit.ALERTS && unconfirmedNotifications.containsKey(prefs)) writer.putBoolean(K_NOTIFY, false)
        if (reviewed != WatchEdit.SOURCES && unconfirmedSelections.containsKey(prefs)) writer.putStringSet(K_SELECTED, emptySet())
        if (reviewed != WatchEdit.FILTERS) unconfirmedAlertFilters[prefs]?.let {
            writer.putString(K_ALERT_FILTERS, JSONObject(it).toString())
        }
        if (reviewed != WatchEdit.SEARCHES && prefs in unconfirmedSearches) writer.putString(K_SEARCHES, "{}")
        writer.commit()
    } catch (_: RuntimeException) { false }

    /** Update source admission and discard that source's old baseline in the same write. */
    fun setSourceWatched(id: String, currentFeeds: Set<String>, watched: Boolean, current: () -> Boolean): Boolean =
        synchronized(settingsLock) {
            if (!validSelection(currentFeeds) || id !in currentFeeds || !current()) return@synchronized false
            val previous = settings().selectedSources
            val before = (previous ?: currentFeeds).intersect(currentFeeds)
            val selected = if (watched) before + id else before - id
            if (selected == previous && !unconfirmedSelections.containsKey(prefs)) return@synchronized true
            generation = Any()
            val remaining = encodeStates(states() - id)
            val saved = try {
                commitWatch(WatchEdit.SOURCES) { putStringSet(K_SELECTED, selected).putString(K_STATES, remaining) } &&
                    prefs.getStringSet(K_SELECTED, null) == selected && id !in states()
            } catch (_: RuntimeException) { false }
            if (saved) {
                unconfirmedSelections.remove(prefs)
                true
            } else {
                unconfirmedSelections[prefs] = true
                false
            }
        }

    /** A changed condition starts its own baseline. Other feeds keep their saved observations. */
    fun setSourceAlertFilter(id: String, currentFeeds: Set<String>, filter: String?, current: () -> Boolean): Boolean =
        synchronized(settingsLock) {
            if (!validSelection(currentFeeds) || id !in currentFeeds || (filter != null && !validAlertFilter(filter)) || !current())
                return@synchronized false
            val previous = settings().alertFilters
            if (previous[id] == filter && !unconfirmedAlertFilters.containsKey(prefs)) return@synchronized true
            val updated = previous.filterKeys { it in currentFeeds }.toMutableMap()
            if (filter == null) updated.remove(id) else updated[id] = filter
            generation = Any()
            val saved = try {
                commitWatch(WatchEdit.FILTERS) {
                    putString(K_ALERT_FILTERS, JSONObject(updated).toString())
                    putString(K_STATES, encodeStates(states() - id))
                } && decodeAlertFilters(prefs.getString(K_ALERT_FILTERS, "{}")) == updated && id !in states()
            } catch (_: RuntimeException) { false }
            if (saved) unconfirmedAlertFilters.remove(prefs)
            else unconfirmedAlertFilters[prefs] = previous
            saved
        }

    private fun decodeAlertFilters(raw: String?): Map<String, String> {
        require(raw != null && raw.length <= 8_000)
        val json = JSONObject(raw)
        check(json.length() <= 50)
        val rules = json.keys().asSequence().associateWith { requireNotNull(json.opt(it) as? String) }
        check(validSelection(rules.keys) && rules.values.all(::validAlertFilter))
        return rules
    }

    /** The saved query text stays in the sealed search list. Switching queries discards this source's baseline. */
    fun setSearchWatch(id: String, queryId: String?, current: () -> Boolean): Boolean = synchronized(settingsLock) {
        if (!validSelection(setOf(id)) || (queryId != null && !validQueryId(queryId)) || !current()) return false
        val previous = settings().searches
        if (previous[id] == queryId && prefs !in unconfirmedSearches) return true
        val updated = if (queryId == null) previous - id else previous + (id to queryId)
        if (updated.size > DiscoveryWatchPolicy.MAX_SEARCH_WATCHES) return false
        replaceSearches(updated, setOf(id))
    }

    fun retireSearch(queryId: String, removeSavedQuery: () -> Boolean): Boolean = synchronized(settingsLock) {
        val previous = settings().searches
        val removed = previous.filterValues { it == queryId }.keys
        val retired = removed.isEmpty() || replaceSearches(previous - removed, removed)
        // Review uses the same lock, so it cannot reschedule the query between its two removals.
        removeSavedQuery() && retired
    }

    fun retireSearchSources(ids: Set<String>): Boolean = synchronized(settingsLock) {
        val previous = settings().searches
        val removed = previous.keys.intersect(ids)
        if (removed.isEmpty()) return true
        replaceSearches(previous - removed, removed)
    }

    private fun replaceSearches(updated: Map<String, String>, changed: Set<String>): Boolean {
        generation = Any()
        val saved = try {
            commitWatch(WatchEdit.SEARCHES) {
                putString(K_SEARCHES, JSONObject(updated).toString())
                putString(K_STATES, encodeStates(states() - changed))
            } && decodeSearches() == updated && changed.none { it in states() }
        } catch (_: Exception) { false }
        if (saved) unconfirmedSearches.remove(prefs)
        else {
            unconfirmedSearches[prefs] = true
            commitWatch()
        }
        return saved
    }

    private fun decodeSearches(): Map<String, String> {
        val raw = prefs.getString(K_SEARCHES, "{}") ?: return emptyMap()
        require(raw.length <= 1_024)
        val json = JSONObject(raw)
        require(json.length() <= DiscoveryWatchPolicy.MAX_SEARCH_WATCHES)
        return json.keys().asSequence().associateWith { json.get(it) as String }.also {
            require(validSelection(it.keys) && it.values.all(::validQueryId))
        }
    }

    fun beginWatch(): Pair<Any, Settings> = synchronized(settingsLock) { generation to settings() }

    fun currentWatch(ticket: Any): Boolean = generation === ticket

    fun commitIfCurrent(ticket: Any, commit: () -> Unit) = synchronized(settingsLock) {
        if (generation === ticket) commit()
    }

    /** An unreadable state reads as no state: every feed's next check is a fresh baseline. */
    fun states(): Map<String, DiscoveryWatchPolicy.FeedState> = try {
        val json = JSONObject(prefs.getString(K_STATES, "{}") ?: "{}")
        json.keys().asSequence().associateWith { id ->
            val o = json.getJSONObject(id)
            val failures = o.getInt("fails")
            val known = o.optJSONArray("known")?.let { entries ->
                (0 until entries.length()).map { entries.getString(it) }.filter { it.length == 16 }
            }
            // Legacy empty histories after a failure could also mean the feed never succeeded.
            val baseline = if (o.optBoolean("hasBaseline", failures == 0 || !known.isNullOrEmpty())) known else null
            DiscoveryWatchPolicy.FeedState(o.getLong("next"), failures, baseline, o.optBoolean("fullTopics"))
        }
    } catch (_: Exception) { emptyMap() }

    fun write(states: Map<String, DiscoveryWatchPolicy.FeedState>, lastCheckMillis: Long?): Boolean = synchronized(settingsLock) {
        commitWatch {
            putString(K_STATES, encodeStates(states))
            if (lastCheckMillis != null) putLong(K_LAST, lastCheckMillis)
        }
    }

    private fun encodeStates(states: Map<String, DiscoveryWatchPolicy.FeedState>): String {
        val json = JSONObject()
        states.forEach { (id, s) ->
            json.put(id, JSONObject().put("next", s.nextDueMillis).put("fails", s.failures)
                .put("hasBaseline", s.known != null).put("known", JSONArray(s.known.orEmpty())).put("fullTopics", s.fullTopics))
        }
        return json.toString()
    }

    val lastCheckMillis: Long? get() = prefs.getLong(K_LAST, -1).takeIf { it >= 0 }

    internal companion object {
        private val settingsLock = Any()
        @Volatile private var generation: Any = Any()
        private val unconfirmedSchedules = java.util.WeakHashMap<android.content.SharedPreferences, Boolean>()
        private val unconfirmedNotifications = java.util.WeakHashMap<android.content.SharedPreferences, Boolean>()
        private val unconfirmedSelections = java.util.WeakHashMap<android.content.SharedPreferences, Boolean>()
        private val unconfirmedAlertFilters = java.util.WeakHashMap<android.content.SharedPreferences, Map<String, String>>()
        private val unconfirmedSearches = java.util.WeakHashMap<android.content.SharedPreferences, Boolean>()

        const val PREFS = "chunks_discovery_watch_v1"
        const val K_ENABLED = "enabled"; const val K_INTERVAL = "interval_minutes"
        const val K_NOTIFY = "notify_new_feed_items"
        private const val K_SELECTED = "selected_feed_ids"
        private const val K_ALERT_FILTERS = "alert_filter_ids"
        private const val K_SEARCHES = "watched_search_ids"
        const val K_STATES = "states"; const val K_LAST = "last_check"

        private fun validSelection(ids: Set<String>) = ids.size <= 50 &&
            ids.all { it.length in 1..64 && it.all { char -> char.isLetterOrDigit() || char == '-' } }
        private fun validAlertFilter(key: String) = key == DiscoveryWatchPolicy.ANY_NEW_ITEM || validQueryId(key)
        private fun validQueryId(key: String) = key.length == 64 && key.all { it in '0'..'9' || it in 'a'..'f' }
    }
}

internal object DiscoveryWatch {
    const val JOB_ID = 4110
    const val NOTIFICATION_ID = 4111
    const val CHANNEL_ID = "chunks_discovery"
    const val TITLE = "New items in your feeds"

    fun notice(count: Int): String = (if (count == 1) "1 new feed item" else "$count new feed items") +
        " to review in Discover. Nothing was added."

    /**
     * Schedule or cancel the periodic check to match the saved switches. Not persisted across
     * a restart of the phone: Discover schedules it again when it is next opened.
     */
    fun sync(context: Context): Boolean {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
        val gate = DiscoveryRuntime.gate(context)
        val settings = DiscoveryWatchStore(context).settings()
        if (!gate.enabled || !settings.enabled || (settings.selectedSources?.isEmpty() == true && settings.searches.isEmpty())) {
            scheduler.cancel(JOB_ID)
            return false
        }
        val interval = settings.intervalMinutes * 60_000L
        val existing = scheduler.getPendingJob(JOB_ID)
        if (existing != null && existing.intervalMillis == interval) return true
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, DiscoveryWatchJobService::class.java))
            .setPeriodic(interval)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .build()
        return scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
    }

    /** One background pass with production dependencies; returns the number of new matching items. */
    fun runOnce(context: Context, cancelled: () -> Boolean = { false }, now: Long = System.currentTimeMillis(),
        fetcher: (DiscoveryGate) -> DiscoveryFeedFetcher = { DiscoveryFeedFetcher(it) },
        subscriptions: (() -> List<FeedSubscription>)? = null,
        savedFilters: () -> List<String> = { DiscoverySavedFilterStore(context).list() },
        notifier: (Int) -> Unit = { notify(context, it) },
        publishRows: (() -> Unit) -> Unit = { it() },
        sourceStore: FeedSubscriptionStore = DiscoveryRuntime.sources(context),
        savedSearches: () -> List<String> = { DiscoverySavedFilterStore.searches(context).confirmed() }): Int {
        val gate = DiscoveryRuntime.gate(context)
        val store = DiscoveryWatchStore(context)
        val (watchTicket, settings) = store.beginWatch()
        val ticket = gate.begin() ?: return 0
        fun watchActive() = !cancelled() && store.currentWatch(watchTicket) && gate.stillAllowed(ticket)
        if (!settings.enabled || !watchActive()) return 0
        val roster = subscriptions?.invoke() ?: sourceStore.list()
        val queries = if (settings.searches.isEmpty()) emptyMap() else savedSearches().associateBy(DiscoveryWatchPolicy::filterIdentity)
        val watchedQueries = roster.filter { it.kind == FeedSubscription.Kind.TORZNAB && it.apiKey != null }
            .mapNotNull { sub -> settings.searches[sub.id]?.let(queries::get)?.let { sub.id to it } }.toMap()
        val feeds = roster.filter { (it.kind == FeedSubscription.Kind.FEED && settings.watches(it.id)) || it.id in watchedQueries }
        val sourceTickets = if (subscriptions == null) {
            feeds.associate { it.id to (sourceStore.ticket(it) ?: return 0) }
        } else emptyMap()
        fun active() = watchActive() && sourceTickets.values.all { it.current }
        val seen = DiscoverySeenStore(context)
        val f = fetcher(gate)
        val filtersUsed = savedFilters()
        val observations = mutableListOf<Pair<String, FeedRefreshState.Updated>>()
        val outcome = DiscoveryWatchPolicy.run(
            subs = feeds,
            previous = store.states(),
            filters = filtersUsed,
            intervalMs = settings.intervalMinutes * 60_000L,
            now = now,
            isSeen = seen::isSeen,
            fetch = { sub ->
                val query = watchedQueries[sub.id]
                if (query == null) f.refresh(sub.url, ticket, sub, ::active)
                else {
                    val url = sub.searchUrl(query)
                    if (url == null) FeedFetch.Stopped
                    else f.refresh(url, ticket, sub) { active() && query in savedSearches() }
                }
            },
            onFetched = { sub, fetched -> observations += sub.id to FeedRefreshState.Updated(
                fetched.parse.feedTitle, fetched.parse.entries, fetched.fetchedAtMillis, fetched.parse.truncated,
                sourceTickets[sub.id]) }, alertFilters = settings.alertFilters, watchedIndexers = watchedQueries.keys)
        if (outcome.stopped || !active() || (watchedQueries.isNotEmpty() && !savedSearches().containsAll(watchedQueries.values)))
            return 0

        var publishedCount = 0
        var committed = false
        gate.publishIfAllowed(ticket) {
            store.commitIfCurrent(watchTicket) {
                sourceStore.publishIfCurrent(sourceTickets.values) {
                    if (!active()) return@publishIfCurrent
                    // Pair the baseline update with the matching notification.
                    if (!store.write(outcome.states, if (outcome.checked > 0) now else null)) return@publishIfCurrent
                    if (savedFilters() == filtersUsed) {
                        if (outcome.newMatches > 0 && settings.notifyNewItems) notifier(outcome.newMatches)
                        publishedCount = outcome.newMatches
                    }
                    committed = true
                }
            }
        }
        publishRows {
            if (!committed || !active()) return@publishRows
            observations.forEach { (id, update) ->
                val publishRow = {
                    val current = DiscoveryResults.states[id]
                    val last = when (current) {
                        is FeedRefreshState.Updated -> current
                        is FeedRefreshState.Failed -> current.previous
                        else -> null
                    }
                    if (current !== FeedRefreshState.Refreshing && (last == null || last.atMillis < update.atMillis)) {
                        DiscoveryResults.states[id] = update
                    }
                }
                val source = sourceTickets[id]
                val publish: () -> Unit = if (id in watchedQueries) {
                    {
                        val queryId = settings.searches.getValue(id)
                        val last = DiscoveryResults.watchedSearches[id]
                        if (last == null || last.queryId != queryId || last.update.atMillis < update.atMillis)
                            DiscoveryResults.watchedSearches[id] = DiscoveryResults.WatchedSearch(queryId, update)
                    }
                } else publishRow
                if (source != null) source.publish(publish) else publish()
            }
        }
        return publishedCount
    }

    private fun notify(context: Context, count: Int) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            val includesSearches = DiscoveryWatchStore(context).settings().searches.isNotEmpty()
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Discovery",
                NotificationManager.IMPORTANCE_DEFAULT).apply { description = "New items in sources you chose to check" })
            val open = PendingIntent.getActivity(context, 0,
                Intent(context, io.github.gamesbyian.chunks.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(NOTIFICATION_ID, Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(if (includesSearches) "New items in Discover" else TITLE)
                .setContentText(if (includesSearches) "$count new ${if (count == 1) "item" else "items"} to review in Discover. Nothing was added."
                    else notice(count))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build())
        } catch (_: RuntimeException) {
            // Without notification permission the results still wait in Discover.
        }
    }
}

/** Android-scheduled background feed check; does nothing unless both switches are on. */
class DiscoveryWatchJobService : JobService() {
    @Volatile private var current: Any? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val run = Any()
        current = run
        val main = Handler(Looper.getMainLooper())
        Thread({
            try {
                DiscoveryWatch.runOnce(applicationContext, cancelled = { current !== run },
                    publishRows = { apply -> main.post { apply() } })
            } catch (_: Exception) {
                // An unavailable provider must not terminate the app process.
            } finally {
                main.post {
                    if (current === run) {
                        current = null
                        jobFinished(params, false)
                    }
                }
            }
        }, "chunks-discovery-watch").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        current = null
        return false
    }
}
