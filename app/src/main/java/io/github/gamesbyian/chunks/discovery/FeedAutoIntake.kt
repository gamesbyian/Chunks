package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.AddClientLabel
import io.github.gamesbyian.chunks.LocalTransferConditions
import io.github.gamesbyian.chunks.DeviceTransferConditions

import io.github.gamesbyian.chunks.CompletionHours
import io.github.gamesbyian.chunks.MAX_DISPATCHES
import io.github.gamesbyian.chunks.fullDispatchHistories
import io.github.gamesbyian.chunks.ExactPreferenceRecord
import io.github.gamesbyian.chunks.DispatchHistory
import io.github.gamesbyian.chunks.encodeDispatchIds
import io.github.gamesbyian.chunks.retainDispatches

import io.github.gamesbyian.chunks.WebTraffic
import android.content.Context
import io.github.gamesbyian.chunks.MagnetDraftCheck
import io.github.gamesbyian.chunks.localFeedMagnetAllowed
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O027 / F01.05: automatic intake from one subscribed RSS/Atom feed into one exact saved typed client.
 *
 * Off until Discovery, **Allow automatic intake** and a per-feed rule are all enabled. Start additionally needs
 * **Start automatically after auto-add** and the rule's own Start choice. Runs only in the typed-client policy loop,
 * so only while Chunks is open and that client is verified. The first check records the feed as it is (no
 * backlog). Later new items that match the rule's saved filter and carry one exact v1 magnet, or one HTTPS .torrent
 * link whose downloaded v1-only file has the feed's stated hash, are added once each:
 * a journal record is committed before dispatch, a lost or interrupted reply is reconciled by reading the client
 * and is never sent again. Feed text and links are not stored; the journal keeps only the torrent's identity and outcome.
 * A client that keeps complete identities ([FullIntakePort]) also gets v2 and hybrid items under both of their digests.
 */
internal object FeedAutoIntake {
    const val MAX_PER_CHECK = 3
    val intervals = listOf(1, 3, 6, 12, 24)
    const val INTERVAL_MS = 60L * 60_000
    const val MAX_BASELINE = 1000
    const val MAX_JOURNAL = 200
    private val STOPPED: String get() = tr("discovery.feed_auto_intake.automatic_intake_stopped_before_sending",
        "Automatic intake stopped before sending")
    private const val LABEL_TRIES = 20
    private const val LABEL_WAIT_MS = 500L
    private val TRANSIENT_REFUSALS by localized { setOf(tr("common.client_session_unavailable", "Client session unavailable"), tr("common.could_not_verify_the_client_first",
        "Could not verify the client first")) }
    /**
     * Refusals worth another try at the next check: the site or network was unavailable, the check stopped, or a saved
     * sign-in the person can renew was expired or unreadable (those make no request). Anything else is final.
     */
    internal fun retryable(refusal: String, link: String): Boolean = with(io.github.gamesbyian.chunks.TorrentLinkResult) {
        val host = try { java.net.URI(link).host.orEmpty() } catch (_: Exception) { "" }
        refusal in setOf(TIMEOUT, OFFLINE, BUSY, NO_HOST, PROXY, STOPPED) || refusal == signInExpired(host) ||
            refusal == signInUnreadable(host)
    }

    internal suspend fun fetchTorrentLink(link: String, proceed: () -> Boolean,
                                         signIns: io.github.gamesbyian.chunks.DownloadSignInSource): io.github.gamesbyian.chunks.TorrentLinkResult =
        when (val check = io.github.gamesbyian.chunks.TorrentLinkCheck.inspect(link)) {
            // Interrupted on cancellation; consent is rechecked before every request, redirects included.
            is io.github.gamesbyian.chunks.TorrentLinkCheck.Fetchable -> kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
                io.github.gamesbyian.chunks.TorrentLinkFetcher(signIns = signIns, traffic = WebTraffic.INTAKE)
                    .fetch(check, sameSiteOnly = true, proceed = proceed)
            }
            else -> io.github.gamesbyian.chunks.TorrentLinkResult.Refused(io.github.gamesbyian.chunks.TorrentLinkResult.UNEXPECTED)
        }

    /** A link on the feed's own HTTPS site; a feed never directs a download, or a saved sign-in, to another site. */
    internal fun sameSite(link: String, feedUrl: String): Boolean =
        io.github.gamesbyian.chunks.DownloadSignIn.origin(link)?.let { it == io.github.gamesbyian.chunks.DownloadSignIn.origin(feedUrl) } == true

    internal val RULE_CHANGED: String get() = tr("discovery.feed_auto_intake.the_feed_or_its_saved_filter_changed",
        "The feed or its saved filter changed, so nothing is added. Set this rule up again")
    internal val TOO_LONG: String get() = tr("discovery.feed_auto_intake.the_first_check_was_incomplete_use_a",
        "The first check was incomplete. Use a feed with at most 500 items")

    data class Rule(
        val feedId: String,
        /** Binds the rule to the exact subscription address and creation time without storing the address. */
        val feedBinding: String,
        /** [DiscoveryWatchPolicy.filterIdentity] of one saved filter. */
        val filter: String,
        val profileId: String,
        val start: Boolean,
        /** Null until the first successful check records the feed as it is. */
        val baseline: List<String>? = null,
        val nextDueMillis: Long = 0,
        val failures: Int = 0,
        /** Separately chosen: download .torrent links from the feed's own site, with any saved sign-in for it. */
        val links: Boolean = false,
        /** Explicit Local enrollment. Never infer permission from a saved profile ID alone. */
        val localDownloads: Boolean = false,
        val localFiles: Boolean = false,
        val localBackground: Boolean = false,
        val intervalHours: Int = 1,
        /** A separate permission. Old links and a magnet Start grant never imply this. */
        val localFileStart: Boolean = false,
        val window: CompletionHours? = null,
        val conditions: LocalTransferConditions = LocalTransferConditions(),
        val localClosed: Boolean = false,
        val localFolders: Boolean = false,
        val perCheck: Int = MAX_PER_CHECK,
        val utcDays: Int = 127,
        val paused: Boolean = false,
        val revision: String = "",
        /** Keep old exclusions while a resumed rule waits for a fresh record-only check. */
        val priorBaseline: List<String>? = null,
        val maxPayloadMiB: Int? = null,
        /** One of the remote client's own labels, set once a new transfer is confirmed. */
        val label: String? = null,
        /** An exact folder on the remote client for this rule's Adds. Null is the client's own default. */
        val folder: String? = null,
        /** Post a notification for each transfer this rule sent. */
        val notify: Boolean = false,
        /** Why the last check failed, in this app's own fixed words. */
        val issue: String? = null
    ) {
        init {
            require(folder == null || !localDownloads && folderProblem(folder) == null)
            require(label == null || !localDownloads && label == AddClientLabel.chosen(label) && AddClientLabel.problem(label) == null)
            if (maxPayloadMiB != null) {
                require(if (localDownloads) localFiles else links)
                require(maxPayloadMiB in 1..(if (localDownloads) 64 else 1048576))
            }
            require(priorBaseline == null || baseline == null)
            require(utcDays in 1..127 && perCheck in 1..MAX_PER_CHECK)
            require(intervalHours in intervals && conditions.activityWindow == null)
        }
        fun includes(day: java.time.DayOfWeek) = utcDays and (1 shl day.ordinal) != 0

        // Restrict both halves of an overnight window to explicitly chosen UTC calendar days.
        fun inWindow(now: Long): Boolean {
            val time = java.time.Instant.ofEpochMilli(now).atOffset(java.time.ZoneOffset.UTC)
            return includes(time.dayOfWeek) && window?.includes(time.toLocalTime()) != false
        }

        val intervalMillis get() = intervalHours * INTERVAL_MS
    }

    enum class State(val wire: String, private val descriptionMessage: Message, val open: Boolean = false) {
        SUBMITTING("submitting", message("discovery.feed_auto_intake.submission_recorded_awaiting_confirmation",
            "Submission recorded, awaiting confirmation"), open = true),
        ADDED("added", message("discovery.feed_auto_intake.added_and_confirmed", "Added and confirmed")),
        OBSERVED("observed", message("discovery.feed_auto_intake.requested_state_seen_on_a_later_check",
            "Requested state seen on a later check. Original Add unconfirmed")),
        PENDING("pending", message("common.requested_state_not_confirmed", "Requested state not confirmed")),
        PRESENT("present", message("common.already_in_this_client", "Already in this client")),
        REFUSED("refused", message("common.refused_before_sending", "Refused before sending")),
        UNCERTAIN("uncertain", message("discovery.feed_auto_intake.not_confirmed_not_sent_again_check_the",
            "Not confirmed. Not sent again; check the client"), open = true);
        val description: String get() = descriptionMessage.text
    }

    data class Record(val key: String, val feedId: String, val profileId: String, val hash: String, val state: State,
                      val atMillis: Long, val started: Boolean,
                      /** Null when no label was asked for; true only when the client showed it afterwards. */
                      val labelled: Boolean? = null)

    fun binding(sub: FeedSubscription): String = sha256("auto-intake-v1\u0000${sub.id}\u0000${sub.url}\u0000${sub.addedAtMillis}")

    /** The complete identity behind a stored v2 or hybrid key, or null for a v1 hash. */
    internal fun fullIdentity(key: String): io.github.gamesbyian.chunks.model.TorrentIdentity? = try {
        (if (key.length == 64) io.github.gamesbyian.chunks.model.TorrentIdentity(null, key)
            else io.github.gamesbyian.chunks.model.TorrentIdentity.decode(key))?.takeIf { it.v2 != null && it.storedIdentity() == key }
    } catch (_: IllegalArgumentException) { null }

    fun recordKey(feedId: String, hash: String): String = sha256("auto-intake-item-v1\u0000$feedId\u0000$hash")

    private fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).toHexString()

    /**
     * An item with no magnet but one HTTPS .torrent link and a stated v1 hash. The downloaded file is added only if it
     * is a v1-only torrent with exactly that hash.
     */
    internal fun exactV1Link(entry: FeedEntry): Pair<String, String>? {
        if (entry.magnet != null || entry.conflictingIdentity) return null
        val link = entry.torrentLink ?: return null
        val hash = entry.infoHash?.takeIf { it.length == 40 } ?: return null
        return hash to link
    }

    /** The downloaded bytes, only if they are a v1-only torrent with exactly [hash]. */
    internal fun verifiedV1(result: io.github.gamesbyian.chunks.TorrentLinkResult, hash: String): ByteArray? {
        val fetched = result as? io.github.gamesbyian.chunks.TorrentLinkResult.Fetched ?: return null
        if (fetched.preview.v2InfoHash != null) return null
        val strict = try { io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(fetched.bytes) } catch (_: Exception) { return null }
        return fetched.bytes.takeIf { strict.v2InfoHash == null && strict.infoHashV1 == hash }
    }

    /** One exact v1 magnet, as the feed states it. Conflicting items are left alone; [FullFeedItem] has v2 and hybrid ones. */
    internal fun exactV1(entry: FeedEntry): Pair<String, String>? {
        val identity = entry.magnetIdentity ?: return null
        val magnet = entry.magnet ?: return null
        val hash = entry.infoHash ?: return null
        if (identity != "btih:$hash" || entry.conflictingIdentity) return null
        val parsed = try { io.github.gamesbyian.chunks.rpc.ClientHashes.magnetInfoHash(magnet) } catch (_: IllegalArgumentException) { return null }
        return if (parsed == hash) hash to magnet else null
    }

    private fun candidate(entry: FeedEntry, feed: FeedSubscription, links: Boolean) =
        exactV1(entry) ?: exactV1Link(entry)?.takeIf { links && sameSite(it.second, feed.url) }

    data class Sample(val matches: Int, val magnets: Int, val documents: Int,
                      /** v2 and hybrid magnets, which only some clients can take. */ val fullMagnets: Int = 0)

    /** Offline eligibility only. No baseline, Add history, sign-in or network access. */
    fun preview(feed: FeedSubscription, snapshot: FeedRefreshState.Updated, filterText: String,
                local: Boolean, links: Boolean, checkActive: () -> Unit = {}): Sample? {
        val filter = DiscoveryFilter.parse(filterText)
        if (filter.isEmpty || filter.invalid.isNotEmpty() || snapshot.fromCurrentSource(feed) == null) return null
        val magnets = mutableSetOf<String>()
        val documents = mutableSetOf<String>()
        val full = mutableSetOf<String>()
        var matches = 0
        for (entry in snapshot.entries) {
            checkActive()
            if (!filter.matches(entry, snapshot.atMillis, feed.host)) continue
            matches++
            if (!local) FullFeedItem.magnet(entry)?.let { full += it.key }
            val (hash, value) = candidate(entry, feed, links) ?: continue
            if (entry.magnet != null) {
                if (local) {
                    val magnet = MagnetDraftCheck.inspect(value) as? MagnetDraftCheck.Valid ?: continue
                    if (!localFeedMagnetAllowed(magnet, hash)) continue
                }
                magnets += hash
            } else documents += hash
        }
        return Sample(matches, magnets.size, documents.size, full.size).takeIf { snapshot.fromCurrentSource(feed) != null }
    }

    /**
     * Rules, the dispatch journal and the per-feed set of hashes ever sent. Every read-modify-write holds one
     * process-wide lock, so a rule the person turns off cannot be restored by a check that read it earlier. Any
     * unreadable part blocks dispatch and edits until the person resets automatic intake.
     */
    class Store(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences("chunks_feed_auto_intake_v1", Context.MODE_PRIVATE)

        private val savedRules = ExactPreferenceRecord(prefs, K_RULES, "{}") { source ->
            val json = JSONObject(source)
            json.keys().asSequence().associateWith { id -> decodeRule(id, json.getJSONObject(id)) }
        }
        private val savedJournal = ExactPreferenceRecord(prefs, K_JOURNAL, "[]") { source ->
            val json = JSONArray(source)
            List(json.length()) { index -> decodeRecord(json.getJSONObject(index)) }
        }
        private val savedDispatches = ExactPreferenceRecord(prefs, K_SENT, "{}") { source ->
            DispatchHistory.decode(source, ::isIdentity)
        }

        /** Null when any stored rule cannot be read. */
        fun rulesOrNull(): Map<String, Rule>? = synchronized(LOCK) {
            if (recoveryRules == null) savedRules.read() else null
        }

        fun rules(): Map<String, Rule> = rulesOrNull().orEmpty()

        /** Null when any stored record cannot be read. */
        fun journalOrNull(): List<Record>? = synchronized(LOCK) { savedJournal.read() }

        fun journal(): List<Record> = journalOrNull().orEmpty()

        private fun sentOrNull(): DispatchHistory? = savedDispatches.read()

        /** Everything readable. Otherwise nothing is sent and only [reset] changes the store. */
        fun readable(): Boolean = synchronized(LOCK) { rulesOrNull() != null && journalOrNull() != null && sentOrNull() != null }

        /** A new or changed rule starts with no baseline; its next check records the feed without adding. */
        fun setRule(rule: Rule?, feedId: String): Boolean = synchronized(LOCK) {
            if (!readable()) return@synchronized false
            val all = rules().toMutableMap()
            if (rule == null) all.remove(feedId) else {
                if (feedId !in all && all.size >= MAX_RULES) return@synchronized false
                all[feedId] = rule.copy(baseline = null, nextDueMillis = 0, failures = 0, issue = null)
            }
            writeRules(all, all - feedId) && rules()[feedId] == all[feedId]
        }

        /** A pause/resume cycle must never revive work queued before the pause. */
        fun togglePause(expected: Rule, skipListed: Boolean = false): Boolean = synchronized(LOCK) {
            if (skipListed && !expected.paused) return@synchronized false
            val all = rulesOrNull() ?: return@synchronized false
            val id = expected.feedId
            if (all[id] != expected) return@synchronized false
            val next = expected.copy(paused = !expected.paused, revision = java.util.UUID.randomUUID().toString(),
                baseline = if (skipListed) null else expected.baseline,
                priorBaseline = if (skipListed) expected.baseline ?: expected.priorBaseline else expected.priorBaseline)
            val updated = all + (id to next)
            writeRules(updated, if (next.paused) updated else all) && rules()[id] == next
        }

        /** Postponing cannot shorten an existing backoff, change the baseline or revive queued work. */
        fun postponeDay(expected: Rule, now: Long): Boolean = synchronized(LOCK) {
            val all = rulesOrNull() ?: return@synchronized false
            if (expected.paused || all[expected.feedId] != expected || now !in 1..Long.MAX_VALUE - 24 * INTERVAL_MS ||
                expected.nextDueMillis >= now + 24 * INTERVAL_MS) return@synchronized false
            val next = expected.copy(nextDueMillis = now + 24 * INTERVAL_MS, revision = java.util.UUID.randomUUID().toString())
            val updated = all + (expected.feedId to next)
            writeRules(updated, all) && rules()[expected.feedId] == next
        }

        /** Saves the outcome of a check only if the rule was not edited or removed meanwhile. */
        fun advance(expected: Rule, next: Rule): Boolean = synchronized(LOCK) {
            val all = rulesOrNull()?.toMutableMap() ?: return@synchronized false
            if (all[expected.feedId] != expected) return@synchronized false
            all[expected.feedId] = next
            writeRules(all, all + (expected.feedId to expected))
        }

        /** True when this feed item was ever sent, and also whenever the store cannot be read. */
        fun has(feedId: String, hash: String): Boolean = synchronized(LOCK) {
            val journal = journalOrNull() ?: return@synchronized true
            val sent = sentOrNull() ?: return@synchronized true
            if (sent.contains(feedId, hash)) return@synchronized true
            if (journal.isEmpty()) return@synchronized false
            val key = recordKey(feedId, hash)
            journal.any { it.key == key }
        }

        /**
         * Commit a record, and the hash as sent for its feed, before dispatch. Open records are never trimmed; at the
         * open limit nothing more is sent.
         */
        fun begin(record: Record): Boolean = synchronized(LOCK) {
            val current = journalOrNull() ?: return@synchronized false
            val sent = retained(current) ?: return@synchronized false
            if (sent[record.feedId].orEmpty().size >= MAX_DISPATCHES) return@synchronized false
            if (current.any { it.key == record.key } || sent[record.feedId].orEmpty().contains(record.hash)) return@synchronized false
            val open = current.filter { it.state.open }
            if (open.size >= MAX_OPEN) return@synchronized false
            val settled = current.filter { !it.state.open }
            val next = listOf(record) + open + settled.take(maxOf(0, MAX_JOURNAL - open.size - 1))
            sent[record.feedId] = listOf(record.hash) + sent[record.feedId].orEmpty()
            write { putString(K_JOURNAL, encodeJournal(next)).putString(K_SENT, encodeDispatchIds(sent)) } &&
                journalOrNull()?.any { it.key == record.key } == true
        }

        fun settleObserved(record: Record, state: State, at: Long): Boolean = synchronized(LOCK) {
            if (record.state == State.PENDING) {
                if (state != State.OBSERVED) return false
            } else if (!record.state.open) return false
            if (journalOrNull()?.singleOrNull { it.key == record.key } != record) return false
            settle(record.key, state, at)
        }

        fun settle(key: String, state: State, at: Long): Boolean = synchronized(LOCK) {
            val current = journalOrNull() ?: return@synchronized false
            if (current.none { it.key == key }) return@synchronized false
            write { putString(K_JOURNAL, encodeJournal(current.map { if (it.key == key) it.copy(state = state, atMillis = at) else it })) }
        }

        /** Says whether the label asked for with this added transfer is on it. The Add record itself stays. */
        fun recordLabel(key: String, set: Boolean): Boolean = synchronized(LOCK) {
            val current = journalOrNull() ?: return@synchronized false
            if (current.none { it.key == key && it.state == State.ADDED }) return@synchronized false
            write { putString(K_JOURNAL, encodeJournal(current.map { if (it.key == key) it.copy(labelled = set) else it })) }
        }

        /** Nothing was sent for [record] (stopped or refused before any request): forget it so a later check can try again. */
        fun withdraw(record: Record): Boolean = synchronized(LOCK) {
            val current = journalOrNull() ?: return@synchronized false
            val sent = sentOrNull()?.ordered?.toMutableMap() ?: return@synchronized false
            sent[record.feedId] = sent[record.feedId].orEmpty().filter { it != record.hash }
            write { putString(K_JOURNAL, encodeJournal(current.filter { it.key != record.key })).putString(K_SENT, encodeDispatchIds(sent)) }
        }

        /**
         * Remove finished records, or with [includeUnconfirmed] stop reading the client for unconfirmed ones too.
         * Sent hashes are kept, so neither is ever resent.
         */
        fun clear(includeUnconfirmed: Boolean, includeLocal: Boolean = true): Boolean = synchronized(LOCK) {
            val current = journalOrNull() ?: return@synchronized false
            val sent = retained(current) ?: return@synchronized false
            write {
                putString(K_JOURNAL, encodeJournal(current.filter { (!includeLocal && it.profileId == "local") || (it.state.open && !includeUnconfirmed) }))
                    .putString(K_SENT, encodeDispatchIds(sent))
            }
        }

        /**
         * For an unreadable store only. Records and sent hashes are lost, so every remaining rule starts again from
         * the feed as it is and adds nothing already listed. Unreadable rules are removed.
         */
        fun reset(): Boolean = synchronized(LOCK) {
            recoveryRules?.let { return@synchronized writeRules(it, it) }
            val rules = rulesOrNull()?.mapValues { it.value.copy(baseline = null, nextDueMillis = 0, failures = 0, issue = null) }.orEmpty()
            write { putString(K_JOURNAL, "[]").putString(K_SENT, "{}") } && writeRules(rules, rules)
        }

        private fun write(block: android.content.SharedPreferences.Editor.() -> android.content.SharedPreferences.Editor) =
            try { prefs.edit().block().commit() } catch (_: RuntimeException) { false }

        private fun writeRules(all: Map<String, Rule>, fallback: Map<String, Rule>): Boolean {
            // Failed commits can still change the cache. Replace it under LOCK before another
            // journal write could flush that grant. Schedule failures keep the previous baseline.
            fun persist(values: Map<String, Rule>): Boolean = try {
                val json = JSONObject()
                values.forEach { (id, r) -> json.put(id, encodeRule(r)) }
                write { putString(K_RULES, json.toString()) }
            } catch (_: RuntimeException) { false }
            val saved = persist(all)
            recoveryRules = if (saved || persist(fallback)) null else fallback
            return saved
        }

        private fun encodeJournal(records: List<Record>): String {
            val json = JSONArray()
            records.forEach { json.put(encodeRecord(it)) }
            return json.toString()
        }

        private fun retained(records: List<Record>) = sentOrNull()?.let { sent ->
            retainDispatches(sent.ordered, records.map { it.feedId to it.hash })
        }

        internal class Overview(
            val rules: Map<String, Rule>, val journal: List<Record>, val readable: Boolean, val full: Set<String>
        )

        internal fun overview(): Overview = synchronized(LOCK) {
            val rules = rulesOrNull()
            val journal = journalOrNull()
            val sent = sentOrNull()
            Overview(rules ?: emptyMap(), journal.orEmpty(), rules != null && journal != null && sent != null,
                capacity(journal, sent))
        }

        private fun capacity(journal: List<Record>?, sent: DispatchHistory?): Set<String> =
            if (journal == null || sent == null) emptySet()
            else fullDispatchHistories(sent.ordered, journal.map { it.feedId to it.hash })

        private fun encodeRule(r: Rule) = JSONObject().put("binding", r.feedBinding).put("filter", r.filter)
            .apply { r.maxPayloadMiB?.let { put("maxPayloadMiB", it) } }
            .apply { r.label?.let { put("clientLabel", it) } }
            .apply { r.folder?.let { put("clientFolder", it) } }.put("notify", r.notify)
            .apply { r.window?.let { put("utcHours", it.toString()) } }
            .apply {
                val c = r.conditions
                if (c.enabled) put("device", JSONObject().put("wifi", c.requireWifi)
                    .put("unmetered", c.requireUnmetered).put("charging", c.requireCharging)
                    .put("battery", c.minimumBatteryPercent ?: 0))
            }
            .apply { r.priorBaseline?.let { put("priorBaseline", JSONArray(it)) } }
            .put("paused", r.paused).put("revision", r.revision)
            .put("utcDays", r.utcDays).put("perCheck", r.perCheck).put("intervalHours", r.intervalHours).put("profile", r.profileId).put("start", r.start).put("due", r.nextDueMillis).put("failures", r.failures)
            .apply { r.issue?.let { put("issue", it) } }
            .put("localFolders", r.localFolders).put("localClosed", r.localClosed).put("localFileStart", r.localFileStart).put("localBackground", r.localBackground).put("localFiles", r.localFiles).put("links", r.links).put("localDownloads", r.localDownloads).apply { r.baseline?.let { put("baseline", JSONArray(it)) } }

        private fun decodeRule(id: String, o: JSONObject): Rule {
            val baseline = o.optJSONArray("baseline")?.let { a -> (0 until a.length()).map { a.getString(it) } }
            return Rule(id, o.getString("binding"), o.getString("filter"), o.getString("profile"), o.getBoolean("start"),
                baseline, o.getLong("due"), o.getInt("failures"), o.optBoolean("links", false), o.opt("localDownloads") == true, o.opt("localFiles") == true, o.opt("localBackground") == true,
                if (o.has("intervalHours")) o.get("intervalHours") as Int else 1, o.opt("localFileStart") == true,
                if (o.has("utcHours")) requireNotNull(CompletionHours.parse(o.get("utcHours") as String)) else null,
                if (o.has("device")) o.getJSONObject("device").let { d ->
                    LocalTransferConditions(d.get("wifi") as Boolean, d.get("unmetered") as Boolean,
                        d.get("charging") as Boolean, (d.get("battery") as Int).takeUnless { it == 0 })
                } else LocalTransferConditions(), o.opt("localClosed") == true, o.opt("localFolders") == true,
                if (o.has("perCheck")) o.get("perCheck") as Int else MAX_PER_CHECK,
                if (o.has("utcDays")) o.get("utcDays") as Int else 127,
                if (o.has("paused")) o.get("paused") as Boolean else false,
                if (o.has("revision")) o.get("revision") as String else "",
                if (o.has("priorBaseline")) o.getJSONArray("priorBaseline").let { a ->
                    (0 until a.length()).map { a.getString(it) }
                } else null,
                if (o.has("maxPayloadMiB")) o.get("maxPayloadMiB") as Int else null,
                if (o.has("clientLabel")) o.get("clientLabel") as String else null,
                if (o.has("clientFolder")) o.get("clientFolder") as String else null,
                o.opt("notify") == true, (o.opt("issue") as? String)?.take(200))
        }

        private fun encodeRecord(r: Record) = JSONObject().put("key", r.key).put("feed", r.feedId).put("profile", r.profileId)
            .put("hash", r.hash).put("state", r.state.wire).put("at", r.atMillis).put("started", r.started)
            .apply { r.labelled?.let { put("labelled", it) } }

        private fun decodeRecord(o: JSONObject) = Record(o.getString("key"), o.getString("feed"), o.getString("profile"),
            o.getString("hash").also { require(isIdentity(it)) },
            State.entries.single { it.wire == o.getString("state") }, o.getLong("at"), o.getBoolean("started"),
            if (o.has("labelled")) o.get("labelled") as Boolean else null)

        private companion object {
            val LOCK = Any()
            var recoveryRules: Map<String, Rule>? = null
            const val K_RULES = "rules"
            const val K_JOURNAL = "journal"
            const val K_SENT = "sent"
            const val MAX_OPEN = 100
            const val MAX_RULES = 50
            val V1 = Regex("[0-9a-f]{40}")
            fun isIdentity(text: String) = text.matches(V1) || fullIdentity(text) != null
        }
    }

    /** The exact job exists even if its current state cannot confirm either Start or Stop. */
    data class ObservedJob(val started: Boolean?)

    /** What a client's own Add cannot do. Items outside it are skipped, never sent in another form. */
    data class Limits(
        /** No category or label can be set. */
        val noLabel: Boolean = false,
        val documentsOnly: Boolean = false
    )

    internal interface Target {
        val limits: Limits get() = Limits()
        suspend fun add(request: ClientAddRequest, eligible: () -> Boolean, beforeAdd: suspend () -> String?): ClientOperationOutcome
        suspend fun addFolder(request: ClientAddRequest, eligible: () -> Boolean,
                              beforeAdd: suspend () -> String?): ClientOperationOutcome =
            ClientOperationOutcome.Refused(request.source.infoHash, tr("common.unsupported_local_folder", "Unsupported Local folder"))
        suspend fun observe(hash: String): ObservedJob?
        /** Whether v2 and hybrid items can be added here now. Throws when unsure. */
        suspend fun acceptsFull(): Boolean = false
        /** Registers one v2 or hybrid item under its complete identity. */
        suspend fun addFull(item: FullFeedItem, folder: String?, start: Boolean, eligible: () -> Boolean,
                            beforeAdd: () -> String?): ClientOperationOutcome =
            ClientOperationOutcome.Refused(item.key, tr("discovery.feed_auto_intake.this_client_does_not_keep_complete_v2",
                "This client does not keep complete v2 identities"))
        /** True only when the client shows [label] on the job afterwards. */
        suspend fun label(hash: String, label: String, eligible: () -> Boolean): Boolean = false
    }

    /** Null when [folder] can be sent to a client exactly as it is written. */
    fun folderProblem(folder: String): String? = if (io.github.gamesbyian.chunks.rpc.ClientHashes.usableDirectory(folder)) null
        else tr("discovery.feed_auto_intake.enter_the_full_folder_path_on_the",
            "Enter the full folder path on the client, starting with /.")

    /** Admits one write at a time where a client's writes are shared with other owners. Null: not now, and nothing was sent. */
    interface Exclusive {
        suspend fun <T : Any> run(write: suspend () -> T): T?

        object None : Exclusive {
            override suspend fun <T : Any> run(write: suspend () -> T): T? = write()
        }
    }

    /** Dependencies of one check, replaceable in tests. */
    class Runner(
        private val store: Store,
        private val gate: DiscoveryGate,
        private val sources: () -> List<FeedSubscription>,
        private val filters: () -> List<String>,
        private val fetch: (FeedSubscription, DiscoveryGate.Ticket, () -> Boolean) -> FeedFetch,
        private val clock: () -> Long = System::currentTimeMillis,
        private val sourceGuard: (FeedSubscription) -> (() -> Boolean) = { { true } },
        private val device: (LocalTransferConditions) -> DeviceTransferConditions = { DeviceTransferConditions(null, null, null, null) },
        /** Downloads one HTTPS .torrent link with the same checks as a manual link fetch. */
        private val fetchLink: suspend (String, () -> Boolean) -> io.github.gamesbyian.chunks.TorrentLinkResult = { link, proceed ->
            fetchTorrentLink(link, proceed, io.github.gamesbyian.chunks.DownloadSignInSource.current)
        },
        private val notice: (confirmed: Boolean, local: Boolean) -> Unit = { _, _ -> }
    ) {
        private class IntakeRevoked : CancellationException(tr("discovery.feed_auto_intake.intake_authorization_ended",
            "Intake authorization ended"))

        /** One pass for [profileId]. Returns the number of Add requests sent. */
        internal suspend fun tick(profileId: String, ownerCurrent: () -> Boolean, exclusive: Exclusive = Exclusive.None,
                         limits: Limits = Limits(),
                         /** For a client whose Add authority cannot read other jobs. */
                         observe: (suspend (hash: String) -> ObservedJob?)? = null,
                         full: (io.github.gamesbyian.chunks.rpc.TorrentClient) -> FullIntakePort? = {
                             (it as? io.github.gamesbyian.chunks.rpc.QBittorrentClient)?.let(::QBittorrentFullIntake) },
                         /** Asked again for every Add, so authority for one registration is never reused. */
                         operations: suspend () -> ClientOperations): Int {
            if (profileId == "local") return 0
            return pass(profileId, ownerCurrent) {
                object : Target {
                    override val limits = limits
                    override suspend fun add(request: ClientAddRequest, eligible: () -> Boolean, beforeAdd: suspend () -> String?): ClientOperationOutcome {
                        var approved = false
                        return recorded(request.source.infoHash, eligible, { approved }) { ops ->
                            ops.add(request, beforeAdd = { beforeAdd().also { approved = it == null } })
                        }
                    }
                    override suspend fun acceptsFull() = full(operations().client)?.ready() == true
                    override suspend fun addFull(item: FullFeedItem, folder: String?, start: Boolean, eligible: () -> Boolean,
                                                 beforeAdd: () -> String?): ClientOperationOutcome {
                        var approved = false
                        return recorded(item.key, eligible, { approved }) { ops ->
                            full(ops.client)?.add(item, folder, start) { beforeAdd().also { approved = it == null } }
                                ?: ClientOperationOutcome.Refused(item.key, STOPPED)
                        }
                    }
                    private suspend fun recorded(hash: String, eligible: () -> Boolean, approved: () -> Boolean,
                                                 command: suspend (ClientOperations) -> ClientOperationOutcome): ClientOperationOutcome {
                        val owner = currentCoroutineContext()[RemoteWriteOwnerFence]
                        // Keep the account fence and check the rule on every protocol challenge, too.
                        return try {
                            withContext(RemoteWriteOwnerFence {
                                owner?.ensureCurrent()
                                if (!eligible()) throw IntakeRevoked()
                                true
                            }) {
                                io.github.gamesbyian.chunks.rpc.recordedRule(profileId, hash,
                                    io.github.gamesbyian.chunks.model.TransferActionKind.ADD,
                                    io.github.gamesbyian.chunks.model.TransferActionOrigin.FEED) {
                                    val ops = operations()
                                    exclusive.run { command(ops) } ?: ClientOperationOutcome.Refused(hash, STOPPED)
                                }
                            }
                        } catch (_: IntakeRevoked) {
                            if (approved()) ClientOperationOutcome.Uncertain(hash, tr("discovery.feed_auto_intake.authorization_ended_during_add",
                                "Authorization ended during Add"))
                            else ClientOperationOutcome.Refused(hash, STOPPED)
                        }
                    }
                    override suspend fun label(hash: String, label: String, eligible: () -> Boolean): Boolean {
                        val owner = currentCoroutineContext()[RemoteWriteOwnerFence]
                        return try {
                            withContext(io.github.gamesbyian.chunks.model.TransferActionRule(
                                io.github.gamesbyian.chunks.model.TransferActionOrigin.FEED) + RemoteWriteOwnerFence {
                                owner?.ensureCurrent()
                                if (!eligible()) throw IntakeRevoked()
                                true
                            }) {
                                val ops = operations()
                                // The Add itself asked for a fresh list first, which takes a moment.
                                repeat(LABEL_TRIES) { attempt ->
                                    if (attempt > 0) kotlinx.coroutines.delay(LABEL_WAIT_MS)
                                    val identity = fullIdentity(hash)
                                    exclusive.run {
                                        if (identity != null) full(ops.client)?.label(identity, profileId, label, eligible) == true
                                        else AddClientLabel.set(ops.client, profileId, hash, label, tr("common.the_client", "The client"), eligible).set
                                    }?.let { return@withContext it }
                                }
                                false
                            }
                        } catch (_: IntakeRevoked) {
                            false
                        }
                    }
                    override suspend fun observe(hash: String): ObservedJob? = fullIdentity(hash)?.let { identity ->
                        // Without a port nothing can be read: an error leaves the record as it is.
                        (full(operations().client) ?: throw java.io.IOException(tr("discovery.feed_auto_intake.unsupported_client",
                            "Unsupported client"))).observe(identity)
                    } ?: if (fullIdentity(hash) != null) null else if (observe != null) observe(hash) else operations().client.torrent(hash)
                        ?.takeIf { it.hash.equals(hash, ignoreCase = true) && it.reportedBep52 == null }?.let { ObservedJob(it.runState.started) }
                }
            }
        }

        internal suspend fun tickLocal(ownerCurrent: () -> Boolean, target: Target, background: Boolean = false, closed: Boolean = false) =
            pass("local", ownerCurrent, background || closed, closed) { target }

        private suspend fun pass(profileId: String, ownerCurrent: () -> Boolean, background: Boolean = false, closed: Boolean = false, operations: () -> Target): Int {
            if (!gate.automaticIntakeAllowed || !ownerCurrent()) return 0
            val rules = store.rules().values.filter {
                !it.paused && it.profileId == profileId && it.localDownloads == (profileId == "local") && !(it.localDownloads && it.links) &&
                    (!background || it.localBackground) && (!closed || it.localClosed)
            }
            fun ready(rule: Rule) = !rule.conditions.enabled || rule.conditions.permits(device(rule.conditions))
            val due = rules.filter { rule -> clock().let { it >= rule.nextDueMillis && rule.inWindow(it) && ready(rule) } }
            // An unreadable journal could hide an earlier request: send nothing until the person clears it.
            if (due.isEmpty()) return 0
            val overview = store.overview()
            if (!overview.readable) return 0
            val ops = operations()
            val ticket = gate.begin() ?: return 0
            val open = overview.journal.filter { it.state.open && it.profileId == profileId }
            var sent = 0
            // Only receipts already pending before this pass can qualify. Never replay Add or Start.
            val full = overview.full
            val dueFeeds = due.map { it.feedId }.toSet() - full
            val passTime = clock()
            val pending = overview.journal.filter { it.profileId == profileId && it.feedId in dueFeeds &&
                it.state == State.PENDING && it.atMillis in 1..passTime && passTime - it.atMillis in INTERVAL_MS..24 * INTERVAL_MS }
            // Rotate across feeds so a permanently mismatched record cannot occupy the budget every hour.
            val followUp = if (pending.isEmpty()) emptyList() else {
                val first = (passTime / INTERVAL_MS % pending.size).toInt()
                List(minOf(pending.size, MAX_PER_CHECK)) { offset -> pending[(first + offset) % pending.size] }
            }
            val receiptsByFeed = (open + followUp).groupBy(Record::feedId)
            for (rule in due) {
                val now = clock()
                fun active() = ownerCurrent() && gate.stillAllowed(ticket) && gate.automaticIntakeAllowed &&
                    store.rules()[rule.feedId] == rule
                if (!active()) return sent
                val sub = sources().firstOrNull { it.id == rule.feedId && it.kind == FeedSubscription.Kind.FEED }
                    ?.takeIf { binding(it) == rule.feedBinding }
                val filterText = filters().firstOrNull { DiscoveryWatchPolicy.filterIdentity(it) == rule.filter }
                val filter = filterText?.let(DiscoveryFilter::parse)?.takeIf { !it.isEmpty && it.invalid.isEmpty() }
                if (sub == null || filterText == null || filter == null) {
                    // The feed or its filter changed: nothing is added until the person reviews the rule again.
                    store.advance(rule, rule.copy(nextDueMillis = now + rule.intervalMillis, failures = rule.failures + 1, issue = RULE_CHANGED))
                    continue
                }
                val guard = sourceGuard(sub)
                fun authorized() = guard() && active() && ready(rule) && rule.inWindow(clock())
                if (!authorized()) continue
                val selected = receiptsByFeed[rule.feedId].orEmpty()
                if (selected.isNotEmpty()) {
                    reconcile(profileId, ops, selected) {
                        authorized() && sources().singleOrNull { it.id == sub.id } == sub &&
                            filterText in filters() && authorized()
                    }
                    if (!authorized()) continue
                }
                if (rule.feedId in full) {
                    store.advance(rule, rule.copy(nextDueMillis = clock() + rule.intervalMillis))
                    continue
                }
                when (val result = fetch(sub, ticket, ::authorized)) {
                    FeedFetch.Stopped -> return sent
                    is FeedFetch.Refused -> store.advance(rule, rule.copy(failures = rule.failures + 1, issue = result.message.take(200),
                        nextDueMillis = now + DiscoveryWatchPolicy.backoff(rule.intervalMillis, rule.failures + 1)))
                    // The per-check limit covers every feed bound to this client.
                    is FeedFetch.Fetched -> sent += admit(rule, sub, filterText, filter, result, ops, minOf(rule.perCheck, MAX_PER_CHECK - sent), ::authorized)
                }
            }
            return sent
        }

        private suspend fun admit(rule: Rule, sub: FeedSubscription, filterText: String, filter: DiscoveryFilter,
                                  result: FeedFetch.Fetched, ops: Target, budget: Int, active: () -> Boolean): Int {
            // Reopen the exact selections at effect boundaries, not for every network buffer.
            fun selected() = active() && sources().singleOrNull { it.id == sub.id } == sub &&
                filterText in filters() && active()
            if (!selected()) return 0
            val entries = result.parse.entries
            val digests = feedItemDigests(entries)
            val baseline = rule.baseline
            val now = clock()
            if (baseline == null) {
                // A partial first sample cannot establish which items were already listed.
                if (result.parse.truncated) {
                    store.advance(rule, rule.copy(failures = rule.failures + 1, issue = TOO_LONG,
                        nextDueMillis = now + DiscoveryWatchPolicy.backoff(rule.intervalMillis, rule.failures + 1)))
                    return 0
                }
                val present = digests.distinct()
                val exclusions = recentFeedDigests(present, rule.priorBaseline.orEmpty(), maxOf(MAX_BASELINE, present.size))
                store.advance(rule, rule.copy(baseline = exclusions, priorBaseline = null,
                    nextDueMillis = now + rule.intervalMillis, failures = 0, issue = null))
                return 0
            }
            val known = baseline.toHashSet()
            val deferred = mutableSetOf<String>()
            var sent = 0
            var downloads = 0
            // A failed capability read also applies for this feed check. Retry at the next scheduled check.
            var fullCapability: Result<Boolean>? = null
            suspend fun fullAllowed(): Boolean? {
                val checked = fullCapability ?: try {
                    Result.success(ops.acceptsFull())
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    Result.failure(failure)
                }.also { fullCapability = it }
                return checked.getOrNull()
            }
            for ((index, entry) in entries.withIndex()) {
                val digest = digests[index]
                if (digest in known) continue
                val exact = candidate(entry, sub, if (rule.localDownloads) rule.localFiles else rule.links)
                val fullMagnet = if (exact == null && !rule.localDownloads) FullFeedItem.magnet(entry) else null
                if (exact == null && fullMagnet == null || !filter.matches(entry, result.fetchedAtMillis, sub.host)) continue
                // A magnet or feed size cannot establish the exact payload before Add.
                if (rule.maxPayloadMiB != null && entry.magnet != null) continue
                if (ops.limits.documentsOnly && entry.magnet != null) continue
                var hash = exact?.first ?: requireNotNull(fullMagnet).key
                if (store.has(rule.feedId, hash)) continue
                if (sent >= budget || !active()) {
                    deferred += digest
                    continue
                }
                if (fullMagnet != null) when (fullAllowed()) {
                    null -> { deferred += digest; continue }
                    false -> continue
                    true -> Unit
                }
                var full = fullMagnet
                val source = if (exact == null) null else if (entry.magnet != null) ClientAddSource.Magnet(exact.second) else {
                    // Only the .torrent file is downloaded, from the link's own HTTPS site. A file that is not exactly
                    // this v1 torrent is never added; a network failure leaves the item for the next check.
                    if (downloads >= rule.perCheck || !selected()) { deferred += digest; continue }
                    downloads++
                    val fetched = fetchLink(exact.second, ::selected)
                    if (!active()) { deferred += digest; continue }
                    val bytes = verifiedV1(fetched, hash)
                    if (bytes == null) {
                        // A hybrid with exactly the stated v1 hash goes to a client that keeps both digests.
                        full = if (rule.localDownloads) null else FullFeedItem.document(fetched, hash)
                        if (full != null) when (fullAllowed()) {
                            null -> { deferred += digest; continue }
                            false -> continue
                            true -> Unit
                        } else {
                            // A file that is not exactly this torrent, or a final refusal, is left alone for good.
                            val refusal = (fetched as? io.github.gamesbyian.chunks.TorrentLinkResult.Refused)?.message
                            if (refusal != null && retryable(refusal, exact.second)) deferred += digest
                            continue
                        }
                        if (rule.maxPayloadMiB != null && (fetched as io.github.gamesbyian.chunks.TorrentLinkResult.Fetched)
                                .preview.sizeBytes !in 1L..(rule.maxPayloadMiB * 1048576L)) continue
                        hash = full.key
                        if (store.has(rule.feedId, hash)) continue
                        null
                    } else ClientAddSource.TorrentFile(bytes)
                }
                val definition = (source as? ClientAddSource.TorrentFile)?.preview
                if (rule.maxPayloadMiB != null && full == null &&
                    (definition == null || definition.sizeBytes !in 1L..(rule.maxPayloadMiB * 1048576L))) continue
                val folder = rule.localDownloads && definition != null && definition.files.isNotEmpty()
                if (folder && (!rule.localFiles || !rule.localFolders)) continue
                val key = recordKey(rule.feedId, hash)
                val start = !folder && rule.start && gate.autoStartAllowed &&
                    (!rule.localDownloads || source !is ClientAddSource.TorrentFile || (rule.localFiles && rule.localFileStart))
                val record = Record(key, rule.feedId, rule.profileId, hash, State.SUBMITTING, clock(), start)
                if (!selected() || !store.begin(record)) {
                    deferred += digest
                    continue
                }
                sent++
                // Consent and ownership are checked again right before the write. Until then nothing has been sent.
                var attempted = false
                val outcome = try {
                    fun eligible() = selected() && (!start || gate.autoStartAllowed)
                    fun boundary(): String? = if (!eligible()) STOPPED else { attempted = true; null }
                    val request = source?.let { ClientAddRequest(it, rule.folder, startNow = start) }
                    if (request == null) ops.addFull(requireNotNull(full), rule.folder, start, ::eligible, ::boundary)
                    else if (folder) ops.addFolder(request, ::eligible, ::boundary) else ops.add(request, ::eligible, ::boundary)
                } catch (cancel: CancellationException) {
                    if (attempted) store.settle(key, State.UNCERTAIN, clock()) else store.withdraw(record)
                    throw cancel
                } catch (_: Exception) {
                    if (attempted) ClientOperationOutcome.Uncertain(hash, tr("common.no_confirmed_reply", "No confirmed reply"))
                    else ClientOperationOutcome.Refused(hash, STOPPED)
                }
                when (outcome) {
                    is ClientOperationOutcome.Verified -> State.ADDED
                    is ClientOperationOutcome.Pending -> State.PENDING
                    is ClientOperationOutcome.Refused -> when (outcome.reason) {
                        tr("common.already_in_this_client", "Already in this client") -> State.PRESENT
                        // Nothing was sent. Forget the record and keep the item for the next check.
                        in TRANSIENT_REFUSALS, STOPPED -> null
                        else -> State.REFUSED
                    }
                    is ClientOperationOutcome.Uncertain -> State.UNCERTAIN
                }?.let { state ->
                    store.settle(key, state, clock()).also {
                        if (rule.notify && (state == State.ADDED || state == State.PENDING || state == State.UNCERTAIN) && gate.automaticIntakeAllowed)
                            notice(state == State.ADDED, rule.localDownloads)
                    }
                } ?: run {
                    store.withdraw(record)
                    deferred += digest
                }
                // The Add is already recorded. An interruption from here on leaves "label not confirmed", never a second Add.
                if (rule.label != null && outcome is ClientOperationOutcome.Verified && store.recordLabel(key, false) &&
                    selected() && ops.label(hash, rule.label, ::selected)) store.recordLabel(key, true)
            }
            // Items left for a later check stay outside the baseline. Everything the feed still lists stays known.
            val kept = digests.filter { it !in deferred }.distinct()
            val next = recentFeedDigests(kept, baseline, maxOf(MAX_BASELINE, kept.size))
            store.advance(rule, rule.copy(baseline = next, nextDueMillis = now + rule.intervalMillis, failures = 0, issue = null))
            return sent
        }

        /** An interrupted or lost Add is resolved only by reading the client. It is never sent again. */
        private suspend fun reconcile(profileId: String, ops: Target,
                                      records: List<Record> = store.journal().filter { it.state.open },
                                      ownerCurrent: () -> Boolean) {
            for (record in records) {
                if (record.profileId != profileId) continue
                if (!ownerCurrent()) return
                if (store.journalOrNull()?.singleOrNull { it.key == record.key } != record) continue
                val observed = try {
                    ops.observe(record.hash)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    continue
                }
                if (!ownerCurrent()) return
                // This single later observation cannot prove which operation created the job.
                val next = when {
                    observed == null -> if (record.state == State.SUBMITTING) State.UNCERTAIN else continue
                    observed.started == record.started -> State.OBSERVED
                    else -> State.PENDING
                }
                if (next != record.state) store.settleObserved(record, next, clock())
            }
        }
    }

    fun runner(context: Context): Runner {
        val gate = DiscoveryRuntime.gate(context)
        val sources = DiscoveryRuntime.sources(context)
        val filters = DiscoveryRuntime.filters(context)
        val fetcher = DiscoveryFeedFetcher.intake(gate)
        val signIns = io.github.gamesbyian.chunks.DownloadSignInSource.shared(context)
        return Runner(Store(context), gate, sources::list, filters::confirmed,
            { sub, ticket, active -> fetcher.refresh(sub.url, ticket, sub, active = active) },
            device = { it.observeDevice(context) },
            sourceGuard = { sub ->
                val ticket = sources.ticket(sub)
                val valid: () -> Boolean = { ticket?.current == true }
                valid
            },
            fetchLink = { link, proceed -> fetchTorrentLink(link, proceed, signIns) },
            notice = { confirmed, local -> FeedIntakeNotice.post(context, confirmed, local) })
    }
}
