package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.savedNoteText
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal data class LocalCompletionObservation(
    val status: LocalTransferStatus,
    val selectedFiles: List<Int>,
    val verifiedFilesComplete: Boolean,
    val nonemptyFiles: Int? = null,
    val verifiedNonempty: Int? = null
)

/** Same bounded native wanted set and piece-granular file reads used by Local file tools. */
internal fun LocalTorrentEngine.observeCompletion(infoHash: String, token: String): LocalCompletionObservation? {
    if (token.isBlank()) return null
    val inventory = readVerifiedFileInventory(infoHash)?.takeIf { it.status.nativeReviewToken == token } ?: return null
    val selected = ArrayList<Int>()
    var allVerified = true
    var nonemptyFiles = 0
    var verifiedNonempty = 0
    for (file in inventory.files) {
        if (!file.wanted) continue
        selected.add(file.index)
        val verified = file.doneBytes == file.sizeBytes
        allVerified = allVerified && verified
        if (file.sizeBytes > 0) {
            nonemptyFiles++
            if (verified) verifiedNonempty++
        }
    }
    if (selected.isEmpty()) return null
    return LocalCompletionObservation(inventory.status, selected, allVerified, nonemptyFiles, verifiedNonempty)
}

/** Fresh exact registration and priority read. Error evidence does not assert file completion. */
internal fun LocalTorrentEngine.observeDownloadFailure(infoHash: String, token: String): LocalCompletionObservation? =
    synchronized(this) {
        if (token.isBlank()) return@synchronized null
        val before = exactStatus(infoHash)?.takeIf { it.nativeReviewToken == token && it.retryableError }
            ?: return@synchronized null
        val files = readFilePriorities(infoHash, TorrentMetainfoReader.MAX_FILES)
            ?.mapNotNull { if (it.wanted) it.index else null }
            ?.takeIf { it.isNotEmpty() } ?: return@synchronized null
        val after = exactStatus(infoHash)?.takeIf {
            it.nativeReviewToken == token && it.wantedBytes == before.wantedBytes && it.retryableError && it.error == before.error
        } ?: return@synchronized null
        LocalCompletionObservation(after, files, verifiedFilesComplete = false)
    }

/** One-shot opt-ins for an exact running Local job. Process restart drops all subscriptions. */
internal class LocalCompletionWatches(private val capacity: Int = 32) {
    data class Key(val hash: String, val generation: String,
                   val topics: io.github.gamesbyian.chunks.model.TorrentIdentity?, val place: String) {
        override fun toString() = "Local completion watch"
    }
    enum class Outcome {
        WATCHING, DELIVERED, DELIVERY_BLOCKED, CONDITION_UNMET, FILES_CHANGED, FILES_UNVERIFIED, STOPPED,
        TARGET_LOST, CANCELLED, HANDOFF_REVOKED, HANDOFF_UNCERTAIN, HANDOFF_SUBMITTED, HANDOFF_BLOCKED,
        WEBHOOK_UNCERTAIN, WEBHOOK_ACKNOWLEDGED, WEBHOOK_UNACKNOWLEDGED, WEBHOOK_BLOCKED, WEBHOOK_REVOKED,
        FAILURE_UNVERIFIED, FAILURE_DELIVERED, FAILURE_DELIVERY_BLOCKED, FINISHED_WITHOUT_FAILURE, FAILURE_CONDITION_UNMET,
        COLLECTION_UNCONFIRMED, COLLECTION_CONFIRMED, COLLECTION_SKIPPED
    }

    data class Rule(
        val name: String,
        val requireCharging: Boolean = false,
        val requireUnmetered: Boolean = false,
        val requireWifi: Boolean = false,
        val match: Match = Match.ALL,
        val minimumBatteryPercent: Int? = null,
        val offerHandoff: Boolean = false,
        val onError: Boolean = false,
        val minimumSelectedMiB: Int? = null,
        val maximumSelectedMiB: Int? = null,
        val hours: CompletionHours? = null
    ) {
        private enum class Condition { SIZE, HOURS, CHARGING, UNMETERED, WIFI, BATTERY }
        private val conditions = buildList {
            if (minimumSelectedMiB != null || maximumSelectedMiB != null) add(Condition.SIZE)
            if (hours != null) add(Condition.HOURS)
            if (requireCharging) add(Condition.CHARGING)
            if (requireUnmetered) add(Condition.UNMETERED)
            if (requireWifi) add(Condition.WIFI)
            if (minimumBatteryPercent != null) add(Condition.BATTERY)
        }

        init {
            require(minimumSelectedMiB == null || minimumSelectedMiB > 0)
            require(maximumSelectedMiB == null || maximumSelectedMiB >= (minimumSelectedMiB ?: 1))
            require(!onError || !offerHandoff)
            require(validName(name) && (match == Match.ALL || conditions.isNotEmpty()) &&
                (minimumBatteryPercent == null || minimumBatteryPercent in 1..100))
        }

        enum class Match(private val labelMessage: Message) { ALL(message("local_completion_watches.all_conditions", "All conditions")), ANY(message("local_completion_watches.any_condition", "Any condition")), NONE(message("local_completion_watches.no_conditions_match",
            "No conditions match"));
            val label: String get() = labelMessage.text }

        fun permits(selectedBytes: Long? = null, readConditions: () -> DeviceTransferConditions): Boolean {
            var observed: DeviceTransferConditions? = null
            return evaluateFacts(conditions) { condition ->
                evidence(condition, selectedBytes) { observed ?: readConditions().also { observed = it } }
            } == true
        }

        data class Check(val label: String, val confirmed: Boolean?, val observedValue: String? = null,
                         val unknown: String = tr("local_completion_watches.android_status_unknown", "Android status unknown"))

        fun checks(observed: DeviceTransferConditions, selectedBytes: Long? = null): List<Check> =
            conditions.map { condition ->
                val confirmed = evidence(condition, selectedBytes) { observed }
                when (condition) {
                    Condition.SIZE -> {
                        val range = when {
                            minimumSelectedMiB == null -> tr("local_completion_watches.at_most_mib",
                                "at most {maximumSelectedMiB} MiB",
                                maximumSelectedMiB)
                            maximumSelectedMiB == null -> tr("local_completion_watches.at_least_mib",
                                "at least {minimumSelectedMiB} MiB",
                                minimumSelectedMiB)
                            else -> tr("local_completion_watches.to_mib_inclusive",
                                "{minimumSelectedMiB} to {maximumSelectedMiB} MiB inclusive",
                                minimumSelectedMiB, maximumSelectedMiB)
                        }
                        Check(tr("local_completion_watches.selected_files_total", "Selected files total {range}", range), confirmed,
                            selectedBytes?.takeIf { it >= 0 }?.let { tr("common.bytes", "{value} bytes", it) }, tr("local_completion_watches.selection_unavailable",
                                "Selection unavailable"))
                    }
                    Condition.HOURS -> Check(tr("local_completion_watches.observed_during_utc_end_excluded",
                        "Observed during {hours} UTC (end excluded)",
                        hours), confirmed,
                        observed.utcTime?.let { "$it UTC" }, tr("local_completion_watches.time_unknown", "Time unknown"))
                    Condition.CHARGING -> Check(tr("common.charging", "Charging"), confirmed)
                    Condition.UNMETERED -> Check(tr("common.unmetered_connection", "Unmetered connection"), confirmed)
                    Condition.WIFI -> Check("Wi-Fi", confirmed)
                    Condition.BATTERY -> Check(tr("local_completion_watches.battery_at_or_higher",
                        "Battery at {minimumBatteryPercent}% or higher",
                        minimumBatteryPercent), confirmed,
                        observed.batteryPercent?.let { "$it%" })
                }
            }

        private inline fun evidence(
            condition: Condition, selectedBytes: Long?, observed: () -> DeviceTransferConditions
        ): Boolean? = when (condition) {
            // Both bounds form one condition in every match mode.
            Condition.SIZE -> selectedBytes?.takeIf { it >= 0 }?.let { bytes ->
                val low = (minimumSelectedMiB ?: 0) * 1048576L
                val high = maximumSelectedMiB?.times(1048576L) ?: Long.MAX_VALUE
                bytes in low..high
            }
            Condition.HOURS -> observed().utcTime?.let(checkNotNull(hours)::includes)
            Condition.CHARGING -> observed().charging
            Condition.UNMETERED -> observed().unmetered
            Condition.WIFI -> observed().wifi
            Condition.BATTERY -> observed().batteryPercent?.let { it >= checkNotNull(minimumBatteryPercent) }
        }

        fun evaluate(checks: List<Check>): Boolean? = evaluateFacts(checks, Check::confirmed)

        private inline fun <T> evaluateFacts(items: List<T>, read: (T) -> Boolean?): Boolean? {
            val requireAll = match == Match.ALL
            var unknown = false
            for (item in items) {
                val fact = read(item)
                if (fact == null) unknown = true
                else if (fact != requireAll) return match == Match.ANY
            }
            return if (unknown) null else match != Match.ANY
        }

        fun conditionReport(checks: List<Check>): List<String> {
            val predicate = when (evaluate(checks)) {
                true -> tr("local_completion_watches.selected_condition_group_confirmed_now", "Selected condition group confirmed now")
                false -> tr("local_completion_watches.selected_condition_group_is_unmet_now", "Selected condition group is unmet now")
                null -> tr("local_completion_watches.selected_condition_group_is_unknown_now", "Selected condition group is unknown now")
            }
            return listOf(predicate) + checks.map { result ->
                val status = when (result.confirmed) {
                    true -> tr("local_completion_watches.confirmed_now", "confirmed now")
                    false -> tr("local_completion_watches.unmet_now", "unmet now")
                    null -> result.unknown
                }
                listOfNotNull(result.label, status, result.observedValue).joinToString(" · ")
            }
        }

        companion object {
            const val MAX_NAME_LENGTH = 48
            private val SUGGESTED = message("local_completion_watches.selected_files_completion", "Selected files completion")
            private val SUGGESTED_ERROR = message("local_completion_notice_panel.download_error", "Download error")
            /** These two names are kept as built in and only shown in the chosen language. */
            val SUGGESTED_NAME: String = SUGGESTED.english
            val SUGGESTED_ERROR_NAME: String = SUGGESTED_ERROR.english
            fun shownName(name: String) = savedNoteText(name, SUGGESTED, SUGGESTED_ERROR)
            val DEFAULT = Rule(SUGGESTED_NAME)
            fun validName(name: String) =
                name.isNotBlank() && name.length <= MAX_NAME_LENGTH && name.none(Char::isISOControl)
        }
    }

    /** An active rule can show its user-entered name. Terminal history carries only an ID, result and time. */
    data class Entry(val id: Long, val outcome: Outcome, val recordedAt: Long = 0, val activeName: String? = null,
        val offerHandoff: Boolean = false, val onError: Boolean = false, val omitTime: Boolean = false)
    data class CollectionAction(val name: String, val privacyRevision: Int) {
        init { require(CollectionMembershipRules.cleanName(name) == name) }
        override fun toString() = "Reviewed Collection"
    }

    data class Placement(val id: Long, val key: Key, val evidence: LocalCompletionObservation, val action: CollectionAction) {
        override fun toString() = "Pending Collection placement"
    }

    /** A reviewed destination for this rule only. The signing key stays in memory and ends with the rule. */
    class WebhookAction(val review: CompletionWebhook.Review, internal val secret: String, val privacyRevision: Int,
                        internal val sender: CompletionWebhook = CompletionWebhook()) {
        init { require(secret.length <= 128 && secret.all { it.code in 33..126 }) }
        override fun toString() = "Reviewed completion webhook"
    }

    data class WebhookDelivery(val id: Long, val key: Key, val evidence: LocalCompletionObservation, val action: WebhookAction) {
        override fun toString() = "Pending completion webhook"
    }

    data class ActiveReview(val id: Long, val rule: Rule, val selectedFiles: Int, val selectedBytes: Long,
                            val collection: CollectionAction? = null, val webhook: WebhookAction? = null)

    private data class Watch(
        val id: Long, val wantedBytes: Long, val files: List<Int>, val outcome: Outcome, val rule: Rule, val collection: CollectionAction?,
        val webhook: WebhookAction? = null, val omitTime: Boolean = false
    ) {
        fun entry() = Entry(id, outcome, omitTime = omitTime, onError = rule.onError, activeName = Rule.shownName(rule.name).takeIf { outcome == Outcome.WATCHING })
    }

    private var nextId = 1L
    private val terminal = ArrayDeque<Entry>()
    private val centreState = MutableStateFlow<List<Entry>>(emptyList())
    val centre = centreState.asStateFlow()

    /** Only fields used by the count-only checkpoint and terminal receipt writer. */
    data class History(val activeIds: List<Long> = emptyList(), val terminal: List<Entry> = emptyList())
    @Volatile var history = History()
        private set

    private val watches = LinkedHashMap<Key, Watch>()
    private val state = MutableStateFlow<Map<Key, Outcome>>(emptyMap())
    val outcomes = state.asStateFlow()

    @Synchronized fun watch(
        status: LocalTransferStatus, files: List<Int>, rule: Rule = Rule.DEFAULT, collection: CollectionAction? = null,
        webhook: WebhookAction? = null
    ): Boolean {
        if (!canWatch(status) || files.isEmpty()) return false
        if (collection != null && (rule.onError || rule.offerHandoff || localTransferKey(status) == null)) return false
        if (webhook != null && (rule.onError || rule.offerHandoff || collection != null)) return false
        val key = key(status)
        val existing = watches[key]
        if (existing?.outcome == Outcome.WATCHING) {
            return existing.rule == rule && existing.collection == collection && existing.webhook === webhook &&
                existing.files == files && existing.wantedBytes == status.wantedBytes
        }
        if (key !in watches && watches.size >= capacity) {
            val finished = watches.entries.firstOrNull { it.value.outcome != Outcome.WATCHING }?.key ?: return false
            watches.remove(finished)
        }
        watches[key] = Watch(nextId++, status.wantedBytes, files.toList(), Outcome.WATCHING, rule, collection, webhook)
        publish()
        return true
    }

    @Synchronized fun cancel(key: Key) {
        val removed = watches.remove(key) ?: return
        if (removed.outcome == Outcome.WATCHING) rememberOutcome(removed.copy(outcome = Outcome.CANCELLED, webhook = null))
        publish()
    }

    @Synchronized fun cancelRule(id: Long) {
        val current = watches.entries.firstOrNull { it.value.id == id && it.value.outcome == Outcome.WATCHING }
        if (current != null) cancel(current.key)
    }

    private fun Watch.activeReview(): ActiveReview? =
        if (outcome == Outcome.WATCHING) ActiveReview(id, rule, files.size, wantedBytes, collection, webhook) else null

    @Synchronized fun reviewRule(id: Long): ActiveReview? =
        watches.values.firstOrNull { it.id == id }?.activeReview()

    @Synchronized fun selectionFor(review: ActiveReview): LocalCompletionTemplates.Selection? {
        val (key, watch) = watches.entries.singleOrNull { it.value.id == review.id } ?: return null
        if (watch.activeReview() != review) return null
        return LocalCompletionTemplates.Selection(key, watch.wantedBytes, watch.files)
    }

    /** Keep the exact native session and file selection. Retire callbacks and evidence for the old revision. */
    @Synchronized fun revise(expected: ActiveReview, draft: Rule): Boolean {
        val entry = watches.entries.singleOrNull { it.value.id == expected.id } ?: return false
        if (expected.rule.onError != draft.onError || entry.value.activeReview() != expected) return false
        if (expected.collection != null || expected.webhook != null) return false
        val replacement = draft.copy(name = expected.rule.name)
        if (replacement == expected.rule) return false
        entry.setValue(entry.value.copy(id = nextId++, rule = replacement))
        publish()
        return true
    }

    /** Revoke just the pending Collection or webhook action. A queued or completed action cannot be withdrawn here. */
    @Synchronized fun withdrawCollection(expected: ActiveReview): Boolean {
        if ((expected.collection == null && expected.webhook == null) || reviewRule(expected.id) != expected) return false
        val entry = watches.entries.singleOrNull { it.value.id == expected.id } ?: return false
        entry.setValue(entry.value.copy(id = nextId++, collection = null, webhook = null))
        publish()
        return true
    }

    @Synchronized fun copyTargets(source: ActiveReview): List<ActiveReview> {
        if (source.collection != null || source.webhook != null || reviewRule(source.id) != source) return emptyList()
        return watches.values.mapNotNull { it.activeReview() }.filter {
            it.id != source.id && it.collection == null && it.webhook == null && it.rule.onError == source.rule.onError && it.rule != source.rule.copy(name = it.rule.name)
        }
    }

    /** Check every selected revision under the observation lock before retiring any evidence. */
    @Synchronized fun copySettings(source: ActiveReview, targets: List<ActiveReview>): Boolean {
        if (targets.isEmpty() || targets.distinctBy { it.id }.size != targets.size ||
            !copyTargets(source).containsAll(targets)) return false
        val ids = targets.mapTo(mutableSetOf()) { it.id }
        for (entry in watches.entries) {
            val original = entry.value
            if (original.id in ids) entry.setValue(original.copy(
                id = nextId++, rule = source.rule.copy(name = original.rule.name)))
        }
        publish()
        return true
    }

    @Synchronized fun settleOffer(entry: Entry, next: Outcome): Boolean {
        val index = terminal.indexOf(entry)
        if (index < 0) return false
        terminal[index] = entry.copy(outcome = next, offerHandoff = false)
        if (entry.outcome == Outcome.COLLECTION_UNCONFIRMED || entry.outcome == Outcome.WEBHOOK_UNCERTAIN) {
            watches.entries.firstOrNull { it.value.id == entry.id && it.value.outcome == entry.outcome }
                ?.let { it.setValue(it.value.copy(outcome = next)) }
        }
        publish()
        return true
    }

    @Synchronized fun clearHistory() {
        terminal.clear()
        publish()
    }

    fun observe(
        rows: List<LocalTransferStatus>,
        readCompletion: (Key) -> LocalCompletionObservation?,
        readConditions: () -> DeviceTransferConditions = { DeviceTransferConditions(null, null, null, null) },
        readFailure: (Key) -> LocalCompletionObservation? = { null },
        deliverFailure: (Int) -> Boolean = { false },
        queuePlacement: (Placement) -> Unit = {},
        queueWebhook: (WebhookDelivery) -> Unit = {},
        deliver: (Int) -> Boolean
    ) {
        val candidates = synchronized(this) {
            if (watches.isEmpty()) return
            val locators = watches.keys.mapTo(HashSet()) { it.hash }
            val rowsByKey = HashMap<Key, LocalTransferStatus?>()
            for (row in rows) {
                if (row.infoHash !in locators) continue
                val key = key(row)
                if (key !in watches) continue
                // Duplicate exact rows are still present, but cannot establish one observation.
                rowsByKey[key] = if (rowsByKey.containsKey(key)) null else row
            }
            var changed = false
            val entries = watches.entries.iterator()
            while (entries.hasNext()) {
                val (key, watch) = entries.next()
                if (rowsByKey.containsKey(key)) continue
                entries.remove()
                if (watch.outcome == Outcome.WATCHING) rememberOutcome(watch.copy(outcome = Outcome.TARGET_LOST, webhook = null))
                changed = true
            }
            val pending = LinkedHashMap<Key, Watch>()
            for (entry in watches.entries) {
                val (key, watch) = entry
                if (watch.outcome != Outcome.WATCHING) continue
                val row = rowsByKey[key] ?: continue
                val outcome = when {
                    !identified(row) -> Outcome.TARGET_LOST
                    row.wantedBytes != watch.wantedBytes -> Outcome.FILES_CHANGED
                    watch.rule.onError && completed(row) -> Outcome.FINISHED_WITHOUT_FAILURE
                    (if (watch.rule.onError) nativeFailure(row) else completed(row)) -> {
                        pending[key] = watch
                        continue
                    }
                    row.stopped -> Outcome.STOPPED
                    else -> continue
                }
                val stoppedWatch = watch.copy(outcome = outcome, webhook = null)
                entry.setValue(stoppedWatch)
                rememberOutcome(stoppedWatch)
                changed = true
            }
            if (changed) publish()
            pending
        }
        if (candidates.isEmpty()) return
        // Native verification can block. A person can cancel while it is in flight.
        val evidence = candidates.mapValues { (key, watch) ->
            try { if (watch.rule.onError) readFailure(key) else readCompletion(key) } catch (_: Exception) { null }
        }
        synchronized(this) {
            var changed = false
            val ready = LinkedHashMap<Key, Watch>()
            for ((key, watch) in candidates) {
                if (watches[key] !== watch) continue
                val current = evidence.getValue(key)
                val outcome = when {
                    current == null || key(current.status) != key ->
                        if (watch.rule.onError) Outcome.FAILURE_UNVERIFIED else Outcome.FILES_UNVERIFIED
                    current.selectedFiles != watch.files || current.status.wantedBytes != watch.wantedBytes ->
                        Outcome.FILES_CHANGED
                    watch.rule.onError && !nativeFailure(current.status) -> Outcome.FAILURE_UNVERIFIED
                    !watch.rule.onError && (!completed(current.status) || !current.verifiedFilesComplete) -> continue
                    !watch.rule.permits(current.status.wantedBytes, readConditions) ->
                        if (watch.rule.onError) Outcome.FAILURE_CONDITION_UNMET else Outcome.CONDITION_UNMET
                    else -> {
                        val awaitingDelivery = watch.copy(outcome = if (watch.rule.onError)
                            Outcome.FAILURE_DELIVERY_BLOCKED else Outcome.DELIVERY_BLOCKED)
                        ready[key] = awaitingDelivery
                        watches[key] = awaitingDelivery
                        continue
                    }
                }
                val finished = watch.copy(outcome = outcome, webhook = null)
                watches[key] = finished
                rememberOutcome(finished)
                changed = true
            }
            val errors = ready.values.count { it.rule.onError }
            val sent = ready.size > errors && deliver(ready.size - errors)
            val errorsSent = errors > 0 && deliverFailure(errors)
            for ((key, awaitingDelivery) in ready) {
                val finished = when {
                    awaitingDelivery.rule.onError && errorsSent -> awaitingDelivery.copy(outcome = Outcome.FAILURE_DELIVERED)
                    sent && awaitingDelivery.collection != null -> {
                        queuePlacement(Placement(awaitingDelivery.id, key, requireNotNull(evidence[key]), awaitingDelivery.collection))
                        awaitingDelivery.copy(outcome = Outcome.COLLECTION_UNCONFIRMED)
                    }
                    // Recorded as uncertain before any request. The task alone carries the key onward.
                    sent && awaitingDelivery.webhook != null -> {
                        queueWebhook(WebhookDelivery(awaitingDelivery.id, key, requireNotNull(evidence[key]), awaitingDelivery.webhook))
                        awaitingDelivery.copy(outcome = Outcome.WEBHOOK_UNCERTAIN, webhook = null,
                            omitTime = awaitingDelivery.webhook.review.omitTime)
                    }
                    !awaitingDelivery.rule.onError && sent -> awaitingDelivery.copy(outcome = Outcome.DELIVERED)
                    else -> awaitingDelivery.copy(webhook = null)
                }
                watches[key] = finished
                rememberOutcome(finished)
            }
            if (changed || ready.isNotEmpty()) publish()
        }
    }

    /** A live review only. No recipient or dispatch permission is imported from a saved rule. */
    @Synchronized fun offerPostedCompletion() {
        terminal.addFirst(Entry(nextId++, Outcome.DELIVERED, System.currentTimeMillis(), offerHandoff = true))
        if (terminal.size > capacity) terminal.removeLast()
        publish()
    }

    private fun rememberOutcome(watch: Watch) {
        terminal.addFirst(watch.entry().copy(recordedAt = System.currentTimeMillis(),
            offerHandoff = watch.rule.offerHandoff && watch.outcome == Outcome.DELIVERED))
        if (terminal.size > capacity) terminal.removeLast()
    }

    private fun publish() {
        state.value = watches.mapValues { it.value.outcome }
        val active = watches.values.mapNotNull { it.takeIf { watch -> watch.outcome == Outcome.WATCHING }?.entry() }
        val recorded = terminal.filter { it.recordedAt > 0 }
        centreState.value = active + terminal
        history = History(active.map { it.id }, recorded)
    }

    companion object {
        fun key(status: LocalTransferStatus) = Key(status.infoHash, status.nativeReviewToken,
            status.verifiedV2Identity, status.savePath)

        private fun identified(status: LocalTransferStatus): Boolean =
            !status.identityUnresolved && status.savePath.isNotBlank() &&
                status.verifiedV2Identity?.let { it.v2 != null && it.legacyLocator() == status.infoHash } != false

        fun canWatch(status: LocalTransferStatus): Boolean =
            identified(status) &&
            status.nativeReviewToken.isNotBlank() && status.metadataKnown &&
                status.state == LocalTransferState.DOWNLOADING && !status.stopped && !status.stopsAfterCheck &&
                status.error == null && status.wantedBytes > 0 && status.doneBytes in 0 until status.wantedBytes

        internal fun nativeFailure(status: LocalTransferStatus): Boolean =
            identified(status) && status.metadataKnown && !status.stopsAfterCheck &&
                status.retryableError && !status.error.isNullOrBlank()

        internal fun completed(status: LocalTransferStatus): Boolean =
            identified(status) &&
            status.metadataKnown && !status.stopsAfterCheck && status.error == null &&
                (status.state == LocalTransferState.FINISHED || status.state == LocalTransferState.SEEDING) &&
                status.wantedBytes > 0 && status.doneBytes == status.wantedBytes && status.progressPpm == 1_000_000
    }
}

/** Keeps only the exact comparison inputs from the preview. */
internal data class CompletionReview(val wantedBytes: Long, val selectedFiles: List<Int>) {
    companion object {
        fun from(observation: LocalCompletionObservation) = CompletionReview(
            observation.status.wantedBytes, observation.selectedFiles.toList()
        )
    }
}
