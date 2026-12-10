package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

internal data class LocalCompletionObservation(
    val status: LocalTransferStatus,
    val selectedFiles: List<Int>,
    val verifiedFilesComplete: Boolean
)

/** Same bounded native wanted set and piece-granular file reads used by Local file tools. */
internal fun LocalTorrentEngine.observeCompletion(infoHash: String, token: String): LocalCompletionObservation? {
    if (token.isBlank()) return null
    val inventory = readVerifiedFileInventory(infoHash)?.takeIf { it.status.nativeReviewToken == token } ?: return null
    val selected = inventory.files.filter { it.wanted }.takeIf { it.isNotEmpty() } ?: return null
    return LocalCompletionObservation(inventory.status, selected.map { it.index },
        verifiedFilesComplete = selected.all { it.doneBytes == it.sizeBytes })
}

/** Fresh exact registration and priority read. Error evidence does not assert file completion. */
internal fun LocalTorrentEngine.observeDownloadFailure(infoHash: String, token: String): LocalCompletionObservation? =
    synchronized(this) {
        val before = exactStatus(infoHash)?.takeIf { it.nativeReviewToken == token && it.retryableError }
            ?: return@synchronized null
        val files = readFilePriorities(infoHash, 10_000)?.filter { it.wanted }?.map { it.index }
            ?.takeIf { it.isNotEmpty() } ?: return@synchronized null
        val after = exactStatus(infoHash)?.takeIf {
            it.nativeReviewToken == token && it.wantedBytes == before.wantedBytes && it.retryableError && it.error == before.error
        } ?: return@synchronized null
        LocalCompletionObservation(after, files, verifiedFilesComplete = false)
    }

/** One-shot opt-ins for an exact running Local job. Process restart drops all subscriptions. */
internal class LocalCompletionWatches(private val capacity: Int = 32) {
    data class Key(val hash: String, val generation: String)
    enum class Outcome {
        WATCHING, DELIVERED, DELIVERY_BLOCKED, SUBMISSION_UNVERIFIED, CONDITION_UNMET, FILES_CHANGED, FILES_UNVERIFIED, STOPPED,
        TARGET_LOST, CANCELLED, WEBHOOK_SUBMISSION_UNVERIFIED, WEBHOOK_ACKNOWLEDGED, WEBHOOK_NOT_SENT,
        ANDROID_APP_SUBMISSION_UNVERIFIED, ANDROID_APP_SUBMITTED, ANDROID_APP_NOT_STARTED,
        PLEX_SCAN_SUBMISSION_UNVERIFIED, PLEX_SCAN_ACKNOWLEDGED, PLEX_SCAN_NOT_SENT,
        FAILURE_UNVERIFIED, FAILURE_SUBMISSION_UNVERIFIED, FAILURE_DELIVERED, FAILURE_DELIVERY_BLOCKED,
        FINISHED_WITHOUT_FAILURE, APPLYING_COLLECTION, COLLECTION_UPDATE_UNVERIFIED,
        COLLECTION_MEMBERSHIP_CONFIRMED, COLLECTION_NOT_APPLIED;

        val active get() = this == WATCHING || this == APPLYING_COLLECTION
    }

    enum class Event(val label: String, val channelId: String, val channelName: String) {
        COMPLETION("Selected files finish", "chunks_watched_completion", "Watched download completions"),
        NATIVE_FAILURE("The download reports an engine error", "chunks_watched_failure", "Watched download failures")
    }

    data class Rule(
        val name: String,
        val requireCharging: Boolean = false,
        val requireUnmetered: Boolean = false,
        val requireWifi: Boolean = false,
        val match: Match = Match.ALL,
        val minimumBatteryPercent: Int? = null,
        val offerWebhook: Boolean = false,
        val offerAndroidApp: Boolean = false,
        val offerPlexScan: Boolean = false,
        val event: Event = Event.COMPLETION
    ) {
        init {
            require(validName(name) && (match == Match.ALL || hasConditions) &&
                (minimumBatteryPercent == null || minimumBatteryPercent in 1..100))
            require(event == Event.COMPLETION || (!offerWebhook && !offerAndroidApp && !offerPlexScan))
        }

        enum class Match(val label: String) { ALL("All conditions"), ANY("Any condition"), NONE("No conditions match") }
        fun handoffs(): List<CompletionHandoffKind> = buildList {
            if (offerWebhook) add(CompletionHandoffKind.WEBHOOK)
            if (offerAndroidApp) add(CompletionHandoffKind.ANDROID_APP)
            if (offerPlexScan) add(CompletionHandoffKind.PLEX_SCAN)
        }
        private val hasConditions get() = requireCharging || requireUnmetered || requireWifi ||
            minimumBatteryPercent != null

        fun permits(readConditions: () -> DeviceTransferConditions): Boolean =
            !hasConditions || evaluate(checks(readConditions())) == true

        data class Check(val label: String, val confirmed: Boolean?, val observedValue: String? = null)

        fun checks(observed: DeviceTransferConditions): List<Check> = buildList {
            if (requireCharging) add(Check("Charging", observed.charging))
            if (requireUnmetered) add(Check("Unmetered connection", observed.unmetered))
            if (requireWifi) add(Check("Wi-Fi", observed.wifi))
            minimumBatteryPercent?.let { minimum ->
                val battery = observed.batteryPercent
                add(Check("Battery at $minimum% or higher", battery?.let { it >= minimum }, battery?.let { "$it%" }))
            }
        }

        fun conditionSummary(): String {
            val conditions = checks(DeviceTransferConditions(null, null, null, null))
            return if (conditions.isEmpty()) "Any device conditions"
            else "${match.label} · ${conditions.joinToString(", ") { it.label }}"
        }

        fun evaluate(checks: List<Check>): Boolean? = when (match) {
            Match.ALL -> when {
                checks.any { it.confirmed == false } -> false
                checks.all { it.confirmed == true } -> true
                else -> null
            }
            Match.ANY, Match.NONE -> when {
                checks.any { it.confirmed == true } -> match == Match.ANY
                checks.all { it.confirmed == false } -> match == Match.NONE
                else -> null
            }
        }

        companion object {
            const val MAX_NAME_LENGTH = 48
            const val SUGGESTED_NAME = "Selected files completion"
            val DEFAULT = Rule(SUGGESTED_NAME)
            fun validName(name: String) =
                name.isNotBlank() && name.length <= MAX_NAME_LENGTH && name.none(Char::isISOControl)
        }
    }

    /** An active rule can show its user-entered name. Terminal history carries only an ID, result and time. */
    data class Entry(val id: Long, val outcome: Outcome, val recordedAt: Long = 0, val activeName: String? = null,
                     val event: Event = Event.COMPLETION)
    data class CollectionAction(val name: String, val privacyRevision: Int) {
        init { require(CollectionMembershipRules.cleanName(name) == name) }
    }

    data class ActiveReview(val id: Long, val rule: Rule, val selectedFiles: Int, val selectedBytes: Long,
                            val collectionName: String? = null)

    private data class Watch(
        val id: Long, val wantedBytes: Long, val files: List<Int>, val outcome: Outcome, val rule: Rule,
        val collection: CollectionAction?
    ) {
        fun entry() = Entry(id, outcome, activeName = rule.name.takeIf { outcome.active }, event = rule.event)
    }

    private var nextId = 1L
    private val terminal = ArrayDeque<Entry>()
    private val centreState = MutableStateFlow<List<Entry>>(emptyList())
    val centre = centreState.asStateFlow()

    private val watches = LinkedHashMap<Key, Watch>()
    private val state = MutableStateFlow<Map<Key, Outcome>>(emptyMap())
    val outcomes = state.asStateFlow()

    @Synchronized fun watch(
        status: LocalTransferStatus, files: List<Int>, rule: Rule = Rule.DEFAULT, collection: CollectionAction? = null
    ): Boolean {
        if (!canWatch(status) || files.isEmpty() || (collection != null && rule.event != Event.COMPLETION)) return false
        val key = key(status)
        val existing = watches[key]
        if (existing?.outcome?.active == true) {
            return existing.rule == rule && existing.files == files && existing.wantedBytes == status.wantedBytes &&
                existing.collection == collection
        }
        if (key !in watches && watches.size >= capacity) {
            val finished = watches.entries.firstOrNull { !it.value.outcome.active }?.key ?: return false
            watches.remove(finished)
        }
        watches[key] = Watch(nextId++, status.wantedBytes, files.toList(), Outcome.WATCHING, rule, collection)
        publish()
        return true
    }

    @Synchronized fun cancel(key: Key) {
        val removed = watches.remove(key) ?: return
        if (removed.outcome == Outcome.WATCHING) rememberOutcome(removed.copy(outcome = Outcome.CANCELLED))
        publish()
    }

    @Synchronized fun cancelRule(id: Long) {
        val current = watches.entries.firstOrNull { it.value.id == id && it.value.outcome.active }
        if (current != null) cancel(current.key)
    }

    @Synchronized fun reviewRule(id: Long): ActiveReview? = watches.values
        .firstOrNull { it.id == id && it.outcome.active }
        ?.let { ActiveReview(it.id, it.rule, it.files.size, it.wantedBytes, it.collection?.name) }

    @Synchronized fun clearHistory(clearPersisted: () -> Boolean = { true }): Boolean {
        if (!clearPersisted()) return false
        terminal.clear()
        publish()
        return true
    }

    fun observe(
        rows: List<LocalTransferStatus>,
        readCompletion: (Key) -> LocalCompletionObservation?,
        readConditions: () -> DeviceTransferConditions = { DeviceTransferConditions(null, null, null, null) },
        beforeDelivery: (List<Long>) -> Boolean = { true },
        offerHandoffs: (List<Pair<Long, CompletionHandoffKind>>) -> Unit = {},
        readFailure: (Key) -> LocalCompletionObservation? = { null },
        beforeFailureDelivery: (List<Long>) -> Boolean = { false },
        deliverFailure: (Int) -> Boolean = { false },
        applyCollection: (Key, LocalCompletionObservation, CollectionAction, () -> Boolean) -> Boolean = { _, _, _, _ -> false },
        deliver: (Int) -> Boolean
    ) {
        val candidates = synchronized(this) {
            if (watches.isEmpty()) return
            val rowsByKey = rows.groupBy(::key)
            val missing = watches.entries.filter { (key, _) -> key !in rowsByKey }.map { it.key }
            missing.forEach { key ->
                val removed = watches.remove(key)
                if (removed?.outcome == Outcome.WATCHING) rememberOutcome(removed.copy(outcome = Outcome.TARGET_LOST))
            }
            val pending = LinkedHashMap<Key, Watch>()
            for ((key, watch) in watches) {
                if (watch.outcome != Outcome.WATCHING) continue
                val row = rowsByKey.getValue(key).singleOrNull() ?: continue
                val outcome = when {
                    row.wantedBytes != watch.wantedBytes -> Outcome.FILES_CHANGED
                    (watch.rule.event == Event.COMPLETION && completed(row)) ||
                        (watch.rule.event == Event.NATIVE_FAILURE && nativeFailure(row)) -> {
                        pending[key] = watch
                        continue
                    }
                    watch.rule.event == Event.NATIVE_FAILURE && completed(row) -> Outcome.FINISHED_WITHOUT_FAILURE
                    row.stopped -> Outcome.STOPPED
                    else -> continue
                }
                val stoppedWatch = watch.copy(outcome = outcome)
                watches[key] = stoppedWatch
                rememberOutcome(stoppedWatch)
            }
            publish()
            pending
        }
        if (candidates.isEmpty()) return
        // Native verification can block. A person can cancel while it is in flight.
        val evidence = candidates.mapValues { (key, watch) ->
            try {
                if (watch.rule.event == Event.NATIVE_FAILURE) readFailure(key) else readCompletion(key)
            } catch (_: Exception) { null }
        }
        data class Placement(val key: Key, val applying: Watch, val finished: Watch, val observed: LocalCompletionObservation)
        val placements = synchronized(this) {
            val ready = LinkedHashMap<Key, Watch>()
            for ((key, watch) in candidates) {
                if (watches[key] !== watch) continue
                val current = evidence.getValue(key)
                val failure = watch.rule.event == Event.NATIVE_FAILURE
                val outcome = when {
                    current == null || key(current.status) != key ->
                        if (failure) Outcome.FAILURE_UNVERIFIED else Outcome.FILES_UNVERIFIED
                    current.selectedFiles != watch.files || current.status.wantedBytes != watch.wantedBytes ->
                        Outcome.FILES_CHANGED
                    failure && !nativeFailure(current.status) -> Outcome.FAILURE_UNVERIFIED
                    !failure && (!completed(current.status) || !current.verifiedFilesComplete) -> continue
                    !watch.rule.permits(readConditions) -> Outcome.CONDITION_UNMET
                    else -> {
                        val awaitingDelivery = if (failure) Outcome.FAILURE_DELIVERY_BLOCKED else Outcome.DELIVERY_BLOCKED
                        val held = watch.copy(outcome = awaitingDelivery)
                        ready[key] = held
                        watches[key] = held
                        continue
                    }
                }
                val finished = watch.copy(outcome = outcome)
                watches[key] = finished
                rememberOutcome(finished)
            }
            val (completion, failure) = ready.values.partition { it.rule.event == Event.COMPLETION }
            val sent = completion.isNotEmpty() && beforeDelivery(completion.map { it.id }) && deliver(completion.size)
            val sentFailure = failure.isNotEmpty() && beforeFailureDelivery(failure.map { it.id }) && deliverFailure(failure.size)
            val requestedHandoffs = completion.filter { it.collection == null }.flatMap { watch ->
                watch.rule.handoffs().map { watch.id to it }
            }
            if (requestedHandoffs.isNotEmpty()) offerHandoffs(requestedHandoffs)
            val pending = ArrayList<Placement>()
            for ((key, awaitingDelivery) in ready) {
                val finished = when {
                    awaitingDelivery.rule.event == Event.COMPLETION && sent -> awaitingDelivery.copy(outcome = Outcome.DELIVERED)
                    awaitingDelivery.rule.event == Event.NATIVE_FAILURE && sentFailure -> awaitingDelivery.copy(outcome = Outcome.FAILURE_DELIVERED)
                    else -> awaitingDelivery
                }
                rememberOutcome(finished)
                if (finished.collection != null) {
                    val applying = finished.copy(outcome = Outcome.APPLYING_COLLECTION)
                    watches[key] = applying
                    pending += Placement(key, applying, finished, requireNotNull(evidence[key]))
                } else watches[key] = finished
            }
            publish()
            pending
        }
        // Journal I/O and exact native rechecks for a Collection happen after releasing the watch lock.
        // Cancelling this rule invalidates its specific placement before the membership owner commits.
        for ((key, applying, finished, observed) in placements) {
            fun stillCurrent() = synchronized(this) { watches[key] === applying }
            val confirmed = applyCollection(key, observed, requireNotNull(applying.collection), ::stillCurrent)
            synchronized(this) {
                if (watches[key] === applying) {
                    watches[key] = finished
                    if (confirmed) {
                        val requests = finished.rule.handoffs().map { finished.id to it }
                        if (requests.isNotEmpty()) offerHandoffs(requests)
                    }
                    publish()
                }
            }
        }
    }

    private fun rememberOutcome(watch: Watch) {
        terminal.addFirst(watch.entry().copy(recordedAt = System.currentTimeMillis()))
        if (terminal.size > capacity) terminal.removeLast()
    }

    private fun publish() {
        state.value = watches.mapValues { it.value.outcome }
        centreState.value = watches.values.filter { it.outcome.active }.map { it.entry() } + terminal
    }

    companion object {
        fun key(status: LocalTransferStatus) = Key(status.infoHash, status.nativeReviewToken)

        fun canWatch(status: LocalTransferStatus): Boolean =
            status.nativeReviewToken.isNotBlank() && status.metadataKnown &&
                status.state == LocalTransferState.DOWNLOADING && !status.stopped && !status.stopsAfterCheck &&
                status.error == null && status.wantedBytes > 0 && status.doneBytes in 0 until status.wantedBytes

        fun completed(status: LocalTransferStatus): Boolean =
            status.metadataKnown && !status.stopsAfterCheck && status.error == null &&
                (status.state == LocalTransferState.FINISHED || status.state == LocalTransferState.SEEDING) &&
                status.wantedBytes > 0 && status.doneBytes == status.wantedBytes && status.progressPpm == 1_000_000

        private fun nativeFailure(status: LocalTransferStatus): Boolean =
            status.metadataKnown && !status.stopsAfterCheck && status.retryableError && !status.error.isNullOrBlank()
    }
}

internal object LocalCompletionNotices {
    val watches = LocalCompletionWatches()
    private const val NOTICE_ID = 4129
    private const val FAILURE_NOTICE_ID = 4130
    private val historyLock = Any()
    private val sessionId = UUID.randomUUID().toString()
    private val historyChanges = MutableStateFlow(0L)
    val historyRevision = historyChanges.asStateFlow()
    private val templatesChanges = MutableStateFlow(0L)
    val templatesRevision = templatesChanges.asStateFlow()
    private var recordedEntries: List<LocalCompletionWatches.Entry> = emptyList()
    private var retryHistoryAt = 0L
    private var historyGeneration = 0L
    private val handoffOffers = MutableStateFlow<List<CompletionHandoffOffer>>(emptyList())
    val pendingHandoffs = handoffOffers.asStateFlow()

    fun dismissHandoff(offer: CompletionHandoffOffer) = synchronized(historyLock) {
        handoffOffers.value = handoffOffers.value - offer
    }

    private fun prepareHandoffs(context: Context, requests: List<Pair<Long, CompletionHandoffKind>>) = synchronized(historyLock) {
        if (!activityVisible(context)) return@synchronized
        val now = System.currentTimeMillis()
        val revision = TransferPrivacyPolicyStore.revision
        val offers = requests.map { (rule, kind) -> CompletionHandoffOffer(UUID.randomUUID(), rule, now, revision, kind, historyGeneration) }
        handoffOffers.value = (offers + handoffOffers.value).take(LocalCompletionHistoryStore.MAX_RECEIPTS)
    }

    fun handoffAllowed(context: Context, offer: CompletionHandoffOffer): Boolean = synchronized(historyLock) {
        offer.historyGeneration == historyGeneration && offer.privacyRevision == TransferPrivacyPolicyStore.revision &&
            activityVisible(context)
    }

    /** Consume the one process-local offer only after its privacy-safe send intent is durably recorded. */
    fun claimHandoff(context: Context, offer: CompletionHandoffOffer): Boolean = synchronized(historyLock) {
        if (!handoffAllowed(context, offer) || offer !in handoffOffers.value) return@synchronized false
        val saved = recordHandoff(context, offer, offer.kind.unverified)
        // An unconfirmed local write is held too, even if it did not persist across the process boundary.
        handoffOffers.value = handoffOffers.value - offer
        saved
    }

    fun recordHandoff(context: Context, offer: CompletionHandoffOffer, outcome: LocalCompletionWatches.Outcome): Boolean =
        synchronized(historyLock) {
            if (offer.historyGeneration != historyGeneration) return@synchronized false
            val now = System.currentTimeMillis().coerceAtLeast(offer.observedAt)
            try {
                LocalCompletionHistoryStore(context).append(listOf(LocalCompletionHistoryStore.Receipt("${offer.id}.1", now, outcome)), now)
                    .also { if (it) historyChanges.value++ }
            } catch (_: Exception) { false }
        }

    fun readHistory(context: Context): List<LocalCompletionHistoryStore.Receipt>? =
        synchronized(historyLock) {
            if (!activityVisible(context) || retryHistoryAt != 0L) return@synchronized null
            try { LocalCompletionHistoryStore(context).read() } catch (_: Exception) { null }
        }

    fun publishHistory(context: Context) = synchronized(historyLock) {
        val entries = watches.centre.value.filter { it.recordedAt > 0 }
        if (entries.isEmpty() || entries == recordedEntries || SystemClock.elapsedRealtime() < retryHistoryAt)
            return@synchronized
        try {
            val receipts = entries.map {
                LocalCompletionHistoryStore.Receipt("$sessionId.${it.id}", it.recordedAt, it.outcome)
            }
            val saved = LocalCompletionHistoryStore(context).append(receipts,
                retryUnconfirmedWrite = retryHistoryAt != 0L)
            recordedEntries = entries
            retryHistoryAt = 0L
            if (saved) historyChanges.value++
        } catch (_: Exception) {
            val firstFailure = retryHistoryAt == 0L
            retryHistoryAt = SystemClock.elapsedRealtime() + 30_000
            if (firstFailure) historyChanges.value++
        }
    }

    fun clearHistory(context: Context): Boolean = watches.clearHistory {
        synchronized(historyLock) {
            if (!activityVisible(context) || !LocalCompletionHistoryStore(context).clear()) return@synchronized false
            recordedEntries = emptyList()
            retryHistoryAt = 0L
            historyGeneration++
            handoffOffers.value = emptyList()
            historyChanges.value++
            true
        }
    }

    fun readTemplates(context: Context): List<LocalCompletionHistoryStore.Template>? = synchronized(historyLock) {
        if (!activityVisible(context)) return@synchronized null
        try { LocalCompletionHistoryStore(context).templates() } catch (_: Exception) { null }
    }

    fun saveTemplate(context: Context, rule: LocalCompletionWatches.Rule): Boolean = changeTemplates(context) {
        it.saveTemplate(rule)
    }

    fun deleteTemplate(context: Context, expected: LocalCompletionHistoryStore.Template): Boolean = changeTemplates(context) {
        it.deleteTemplate(expected)
    }

    private fun changeTemplates(context: Context, change: (LocalCompletionHistoryStore) -> Boolean): Boolean = synchronized(historyLock) {
        if (!activityVisible(context)) return@synchronized false
        val saved = try { change(LocalCompletionHistoryStore(context)) } catch (_: Exception) { false }
        if (saved) templatesChanges.value++
        saved
    }

    private fun recordSubmission(
        context: Context, ids: List<Long>, event: LocalCompletionWatches.Event, outcome: LocalCompletionWatches.Outcome
    ): Boolean = synchronized(historyLock) {
        if (!allowed(context, event)) return@synchronized false
        val now = System.currentTimeMillis()
        val attempts = ids.map { LocalCompletionHistoryStore.Receipt("$sessionId.$it", now, outcome) }
        try {
            LocalCompletionHistoryStore(context).append(attempts, now, retryUnconfirmedWrite = true).also { saved ->
                if (saved) historyChanges.value++
            }
        } catch (_: Exception) { false }
    }

    private fun applyCollection(
        context: Context,
        key: LocalCompletionWatches.Key,
        witnessed: LocalCompletionObservation,
        selection: LocalCompletionWatches.CollectionAction,
        ownerCurrent: () -> Boolean,
        readCompletion: (LocalCompletionWatches.Key) -> LocalCompletionObservation?
    ): Boolean {
        val journalGeneration = synchronized(historyLock) { historyGeneration }
        fun authorized() = ownerCurrent() && selection.privacyRevision == TransferPrivacyPolicyStore.revision &&
            activityVisible(context) && synchronized(historyLock) { historyGeneration == journalGeneration }
        val receipt = "${UUID.randomUUID()}.1"
        fun record(outcome: LocalCompletionWatches.Outcome): Boolean = synchronized(historyLock) {
            if (historyGeneration != journalGeneration) return@synchronized false
            try {
                val now = System.currentTimeMillis()
                LocalCompletionHistoryStore(context).append(listOf(LocalCompletionHistoryStore.Receipt(receipt, now, outcome)), now)
                    .also { if (it) historyChanges.value++ }
            } catch (_: Exception) { false }
        }
        if (!authorized()) {
            record(LocalCompletionWatches.Outcome.COLLECTION_NOT_APPLIED)
            return false
        }
        if (!record(LocalCompletionWatches.Outcome.COLLECTION_UPDATE_UNVERIFIED)) return false

        var allowedToSet = false
        val applied = try {
            TransferCollectionStore(context).add(TransferCollectionStore.LOCAL_ENGINE_SCOPE, key.hash, selection.name) {
                val current = if (authorized()) readCompletion(key) else null
                allowedToSet = current != null && LocalCompletionWatches.key(current.status) == key && !current.status.stopped &&
                    LocalCompletionWatches.completed(current.status) && current.verifiedFilesComplete &&
                    CompletionReview.from(current) == CompletionReview.from(witnessed) && authorized()
                allowedToSet
            }
        } catch (_: Exception) { false }
        return when {
            applied -> record(LocalCompletionWatches.Outcome.COLLECTION_MEMBERSHIP_CONFIRMED) && authorized()
            !allowedToSet -> {
                record(LocalCompletionWatches.Outcome.COLLECTION_NOT_APPLIED)
                false
            }
            else -> false
        }
    }

    fun ensureNotificationChannel(context: Context, event: LocalCompletionWatches.Event): Boolean = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(event.channelId) == null) {
            manager.createNotificationChannel(NotificationChannel(event.channelId, event.channelName, NotificationManager.IMPORTANCE_LOW))
        }
        manager.getNotificationChannel(event.channelId) != null
    } catch (_: RuntimeException) { false }

    fun allowed(context: Context, event: LocalCompletionWatches.Event? = null): Boolean = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        activityVisible(context) && manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(LocalEngineService.CHANNEL_ID)?.let {
                it.importance != NotificationManager.IMPORTANCE_NONE
            } == true &&
            (event == null || manager.getNotificationChannel(event.channelId)?.importance != NotificationManager.IMPORTANCE_NONE)
    } catch (_: RuntimeException) {
        false
    }

    fun activityVisible(context: Context): Boolean = try {
        TransferPrivacyPolicyStore(context).mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER
    } catch (_: RuntimeException) {
        false
    }

    fun observe(
        context: Context,
        rows: List<LocalTransferStatus>,
        readFailure: (LocalCompletionWatches.Key) -> LocalCompletionObservation? = { null },
        failureAuthority: () -> Boolean = { true },
        completionAuthority: () -> Boolean = { true },
        readCompletion: (LocalCompletionWatches.Key) -> LocalCompletionObservation?
    ) {
        val completion = LocalCompletionWatches.Event.COMPLETION
        val nativeFailure = LocalCompletionWatches.Event.NATIVE_FAILURE
        fun notify(count: Int, event: LocalCompletionWatches.Event): Boolean {
            if (!allowed(context, event) || !ensureNotificationChannel(context, event)) return false
            val failure = event == nativeFailure
            try {
                val open = PendingIntent.getActivity(context, 0,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                val notice = Notification.Builder(context, event.channelId)
                        .setContentTitle(if (failure) "Chunks download needs attention" else "Chunks download finished")
                        .setContentText(when {
                            failure && count == 1 -> "A watched download reported an engine error."
                            failure -> "$count watched downloads reported engine errors."
                            count == 1 -> "The selected files finished downloading."
                            else -> "$count watched downloads finished."
                        })
                        .setSmallIcon(if (failure) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
                        .setVisibility(Notification.VISIBILITY_SECRET)
                        .setContentIntent(open).setAutoCancel(true).build()
                if (!allowed(context, event)) return false
                context.getSystemService(NotificationManager::class.java).notify(if (failure) FAILURE_NOTICE_ID else NOTICE_ID, notice)
                return true
            } catch (_: RuntimeException) { return false }
        }
        watches.observe(rows, readCompletion, readConditions = { DeviceTransferConditions.read(context) },
            beforeDelivery = { ids -> recordSubmission(context, ids, completion, LocalCompletionWatches.Outcome.SUBMISSION_UNVERIFIED) },
            offerHandoffs = { requests -> prepareHandoffs(context, requests) },
            readFailure = readFailure,
            beforeFailureDelivery = { ids -> failureAuthority() &&
                recordSubmission(context, ids, nativeFailure, LocalCompletionWatches.Outcome.FAILURE_SUBMISSION_UNVERIFIED) },
            deliverFailure = { count -> failureAuthority() && notify(count, nativeFailure) },
            applyCollection = { key, witnessed, collection, ruleCurrent ->
                applyCollection(context, key, witnessed, collection, { ruleCurrent() && completionAuthority() }, readCompletion)
            }) { count -> notify(count, completion) }
        publishHistory(context)
    }
}

/** Keeps only the exact comparison inputs from the preview. */
private data class CompletionReview(val wantedBytes: Long, val selectedFiles: List<Int>) {
    companion object {
        fun from(observation: LocalCompletionObservation) = CompletionReview(
            observation.status.wantedBytes, observation.selectedFiles.toList()
        )
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun LocalCompletionNoticePanel(
    shown: LocalTransferStatus,
    current: Boolean,
    readDeviceConditions: (Context) -> DeviceTransferConditions = { DeviceTransferConditions.read(it) },
    readSelection: () -> LocalCompletionObservation?
) {
    val context = LocalContext.current.applicationContext
    val key = LocalCompletionWatches.key(shown)
    val outcomes by LocalCompletionNotices.watches.outcomes.collectAsState()
    val canWatch = current && LocalCompletionWatches.canWatch(shown)
    val latestWatchable by rememberUpdatedState(canWatch)
    val privacyRevision = TransferPrivacyPolicyStore.revision
    val view = remember(key, canWatch, privacyRevision) { Any() }
    val latestView by rememberUpdatedState(view)
    val scope = rememberCoroutineScope()
    var pending by remember(view) { mutableStateOf(false) }
    var review by remember(view) { mutableStateOf<CompletionReview?>(null) }
    var name by remember(view) { mutableStateOf(LocalCompletionWatches.Rule.SUGGESTED_NAME) }
    var requireCharging by remember(view) { mutableStateOf(false) }
    var requireUnmetered by remember(view) { mutableStateOf(false) }
    var requireWifi by remember(view) { mutableStateOf(false) }
    var offerWebhook by remember(view) { mutableStateOf(false) }
    var offerAndroidApp by remember(view) { mutableStateOf(false) }
    var offerPlexScan by remember(view) { mutableStateOf(false) }
    var collectionName by remember(view) { mutableStateOf("") }
    var event by remember(view) { mutableStateOf(LocalCompletionWatches.Event.COMPLETION) }
    var batteryText by remember(view) { mutableStateOf("") }
    val battery = batteryText.toIntOrNull()?.takeIf { it in 1..100 }
    val batteryValid = batteryText.isEmpty() || battery != null
    var match by remember(view) { mutableStateOf(LocalCompletionWatches.Rule.Match.ALL) }
    val selected = requireCharging || requireUnmetered || requireWifi || battery != null
    val effectiveMatch = if (selected) match else LocalCompletionWatches.Rule.Match.ALL
    var checkedConditions by remember(view, review, event, requireCharging, requireUnmetered, requireWifi, batteryText, effectiveMatch) {
        mutableStateOf<List<String>?>(null)
    }
    var notice by remember(view) { mutableStateOf<String?>(null) }
    val outcome = outcomes[key]
    if (outcome == null && !canWatch) return

    if (outcome?.active == true) {
        Text(if (outcome == LocalCompletionWatches.Outcome.APPLYING_COLLECTION) "Checking the reviewed Collection action."
            else "Watching this download while its current engine session runs.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            LocalCompletionNotices.watches.cancel(key)
            scope.launch(Dispatchers.IO) { LocalCompletionNotices.publishHistory(context) }
        },
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel download notice") }
    } else {
        outcome?.let { Text(it.description, style = MaterialTheme.typography.bodySmall) }
        if (canWatch) {
            fun checkSelection(
                enable: CompletionReview?, rule: LocalCompletionWatches.Rule? = null, checkOnly: Boolean = false,
                collection: LocalCompletionWatches.CollectionAction? = null
            ) {
                if (pending) return
                pending = true
                notice = null
                checkedConditions = null
                val ruleEvent = rule?.event
                scope.launch {
                    try {
                        val (allowed, selection, checks) = withContext(Dispatchers.IO) {
                            val authorized = LocalCompletionNotices.allowed(context, ruleEvent)
                            val selection = if (authorized) readSelection() else null
                            val checks = if (checkOnly && selection != null && rule != null &&
                                LocalCompletionWatches.key(selection.status) == key && CompletionReview.from(selection) == enable)
                                rule.checks(readDeviceConditions(context)) else emptyList()
                            Triple(authorized, selection, checks)
                        }
                        notice = when {
                            !allowed || TransferPrivacyPolicyStore.revision != privacyRevision ||
                                !LocalCompletionNotices.allowed(context, ruleEvent) -> {
                                review = null
                                "Watching this download needs Android notifications and visible transfer activity."
                            }
                            !latestWatchable || latestView !== view || selection == null ||
                                LocalCompletionWatches.key(selection.status) != key ||
                                !LocalCompletionWatches.canWatch(selection.status) -> {
                                review = null
                                "The download changed. Refresh before watching."
                            }
                            enable == null -> {
                                review = CompletionReview.from(selection)
                                "Preview only. No notice was scheduled."
                            }
                            enable != review || CompletionReview.from(selection) != enable -> {
                                review = null
                                "The selected files changed. Review the download again."
                            }
                            checkOnly -> {
                                val predicate = when (requireNotNull(rule).evaluate(checks)) {
                                    true -> "Selected condition group confirmed now"
                                    false -> "Selected condition group is unmet now"
                                    null -> "Selected condition group is unknown now"
                                }
                                checkedConditions = listOf("Current check · ${selection.selectedFiles.size} reviewed files still selected",
                                    predicate) +
                                    checks.map { result ->
                                        val status = when (result.confirmed) {
                                            true -> "confirmed now"
                                            false -> "unmet now"
                                            null -> "Android status unknown"
                                        }
                                        listOfNotNull(result.label, status, result.observedValue).joinToString(" · ")
                                    }
                                null
                            }
                            rule != null && LocalCompletionNotices.watches.watch(
                                selection.status, selection.selectedFiles, rule, collection) -> {
                                review = null
                                null
                            }
                            else -> "Could not watch this download."
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        review = null
                        notice = "Could not verify the current download."
                    } finally {
                        pending = false
                    }
                }
            }

            val openReview = review
            if (openReview == null) {
                OutlinedButton(enabled = !pending, modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { checkSelection(null) }) { Text("Review a download notification rule") }
            } else {
                val templateRevision by LocalCompletionNotices.templatesRevision.collectAsState()
                var templates by remember(view) { mutableStateOf<List<LocalCompletionHistoryStore.Template>?>(null) }
                LaunchedEffect(view, templateRevision) {
                    templates = withContext(Dispatchers.IO) { LocalCompletionNotices.readTemplates(context) }
                }
                val saved = templates.orEmpty()
                if (saved.isNotEmpty()) {
                    Text("Use a saved rule template", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        saved.forEach { template ->
                            OutlinedButton(enabled = !pending, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                                if (TransferPrivacyPolicyStore.revision == privacyRevision && latestView === view) {
                                    val rule = template.rule
                                    name = rule.name
                                    requireCharging = rule.requireCharging
                                    requireUnmetered = rule.requireUnmetered
                                    requireWifi = rule.requireWifi
                                    offerWebhook = rule.offerWebhook
                                    offerAndroidApp = rule.offerAndroidApp
                                    offerPlexScan = rule.offerPlexScan
                                    collectionName = ""
                                    event = rule.event
                                    batteryText = rule.minimumBatteryPercent?.toString().orEmpty()
                                    match = rule.match
                                    notice = "Template loaded. Review the current download before enabling the rule."
                                }
                            }) {
                                Column {
                                    Text(template.rule.name)
                                    Text(template.rule.event.label, style = MaterialTheme.typography.bodySmall)
                                    Text(template.rule.conditionSummary(), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
                OutlinedTextField(value = name, onValueChange = {
                    if (it.length <= LocalCompletionWatches.Rule.MAX_NAME_LENGTH) name = it
                }, enabled = !pending, singleLine = true, label = { Text("Rule name") })
                Text("When", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LocalCompletionWatches.Event.entries.forEach { choice ->
                        FilterChip(selected = event == choice, enabled = !pending, onClick = {
                            if (event != choice) {
                                event = choice
                                offerWebhook = false
                                offerAndroidApp = false
                                offerPlexScan = false
                                collectionName = ""
                                if (name in setOf(LocalCompletionWatches.Rule.SUGGESTED_NAME, "Download engine error"))
                                    name = if (choice == LocalCompletionWatches.Event.NATIVE_FAILURE) "Download engine error"
                                        else LocalCompletionWatches.Rule.SUGGESTED_NAME
                            }
                        }, label = { Text(choice.label) }, modifier = Modifier.heightIn(min = 48.dp))
                    }
                }
                val completion = event == LocalCompletionWatches.Event.COMPLETION
                Text(if (completion) "When the selected files are verified complete on this device"
                    else "When this exact download reports an engine or disk error in a fresh read")
                Text("Only if the same ${openReview.selectedFiles.size} selected files are still wanted")
                val all = effectiveMatch == LocalCompletionWatches.Rule.Match.ALL
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = requireCharging, onClick = { requireCharging = !requireCharging },
                        enabled = !pending, label = { Text(if (all) "Only while charging" else "Charging") },
                        modifier = Modifier.heightIn(min = 48.dp))
                    FilterChip(selected = requireUnmetered, onClick = { requireUnmetered = !requireUnmetered },
                        enabled = !pending, label = { Text(if (all) "Only on an unmetered connection" else "Unmetered connection") },
                        modifier = Modifier.heightIn(min = 48.dp))
                    FilterChip(selected = requireWifi, onClick = { requireWifi = !requireWifi },
                        enabled = !pending, label = { Text(if (all) "Only on Wi-Fi" else "Wi-Fi") },
                        modifier = Modifier.heightIn(min = 48.dp))
                }
                OutlinedTextField(value = batteryText, onValueChange = {
                    if (it.length <= 3 && it.all { digit -> digit in '0'..'9' }) batteryText = it
                }, enabled = !pending, singleLine = true, isError = !batteryValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text("Minimum battery percent") },
                    supportingText = { Text(if (batteryValid) "Leave blank for any battery level." else "Enter 1 to 100.") })
                if (selected) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LocalCompletionWatches.Rule.Match.entries.forEach { choice ->
                            FilterChip(selected = effectiveMatch == choice, onClick = { match = choice },
                                enabled = !pending, label = { Text(choice.label) },
                                modifier = Modifier.heightIn(min = 48.dp))
                        }
                    }
                    val timing = if (completion) "when the files finish." else "when the engine reports an error."
                    Text(when (effectiveMatch) {
                        LocalCompletionWatches.Rule.Match.ALL -> "Android must confirm every selected condition $timing"
                        LocalCompletionWatches.Rule.Match.ANY -> "Android must confirm at least one selected condition $timing"
                        LocalCompletionWatches.Rule.Match.NONE -> "Android must report every selected condition as unmet $timing"
                    })
                }
                Text("Then post one Android notification during this download session")
                val cleanedCollection = CollectionMembershipRules.cleanName(collectionName)
                val collectionValid = collectionName.isEmpty() || cleanedCollection != null
                if (completion) {
                    OutlinedTextField(value = collectionName, onValueChange = {
                        if (it.length <= CollectionMembershipRules.MAX_CODE_POINTS * 2) collectionName = it
                    }, enabled = !pending, singleLine = true, isError = !collectionValid,
                        label = { Text("Also add to Collection") },
                        supportingText = { Text(if (collectionValid) "Optional. Applies only to this download on this device."
                            else "Enter a valid Collection name or leave it blank.") })
                    FilterChip(selected = offerWebhook, onClick = { offerWebhook = !offerWebhook }, enabled = !pending,
                        modifier = Modifier.heightIn(min = 48.dp), label = { Text("Prepare a webhook for review") })
                    FilterChip(selected = offerAndroidApp, onClick = { offerAndroidApp = !offerAndroidApp }, enabled = !pending,
                        modifier = Modifier.heightIn(min = 48.dp), label = { Text("Prepare an Android app handoff") })
                    FilterChip(selected = offerPlexScan, onClick = { offerPlexScan = !offerPlexScan }, enabled = !pending,
                        modifier = Modifier.heightIn(min = 48.dp), label = { Text("Offer a Plex library scan") })
                    if (offerWebhook || offerAndroidApp || offerPlexScan) Text("Review the destination and event in Options → Automation after completion before anything is sent.",
                        style = MaterialTheme.typography.bodySmall)
                }
                val label = name.trim()
                fun ruleWithName(ruleName: String) = LocalCompletionWatches.Rule(
                    ruleName, requireCharging, requireUnmetered, requireWifi, effectiveMatch, battery,
                    completion && offerWebhook, completion && offerAndroidApp, completion && offerPlexScan, event)
                val validTemplate = batteryValid && LocalCompletionWatches.Rule.validName(label)
                val validDraft = validTemplate && collectionValid
                OutlinedButton(enabled = !pending && validTemplate, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                    if (pending || !validTemplate || latestView !== view) return@OutlinedButton
                    val template = ruleWithName(label)
                    pending = true
                    scope.launch {
                        try {
                            val savedTemplate = withContext(Dispatchers.IO) {
                                TransferPrivacyPolicyStore.revision == privacyRevision &&
                                    LocalCompletionNotices.saveTemplate(context, template)
                            }
                            notice = if (savedTemplate && cleanedCollection != null)
                                "Rule template saved for future reviews. Review a Collection separately for each download."
                                else if (savedTemplate) "Rule template saved for future reviews."
                                else "The rule template could not be saved."
                        } finally {
                            pending = false
                        }
                    }
                }) { Text("Save rule template") }
                OutlinedButton(enabled = !pending && batteryValid, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                    checkSelection(openReview, ruleWithName(LocalCompletionWatches.Rule.SUGGESTED_NAME), checkOnly = true)
                }) { Text("Check current rule conditions") }
                checkedConditions?.let { lines ->
                    val clipboard = rememberInformationClipboard(lines, sensitive = true) {
                        latestWatchable && latestView === view && checkedConditions === lines &&
                            TransferPrivacyPolicyStore.revision == privacyRevision
                    }
                    SelectableInformation(clipboard) { Text(lines.joinToString("\n"), style = MaterialTheme.typography.bodySmall) }
                }
                OutlinedButton(enabled = !pending && validDraft,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        val action = cleanedCollection?.takeIf { completion }
                            ?.let { LocalCompletionWatches.CollectionAction(it, privacyRevision) }
                        checkSelection(openReview, ruleWithName(label), collection = action)
                    }) {
                    Text(if (completion) "Enable completion rule" else "Enable download error rule")
                }
                OutlinedButton(enabled = !pending, modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        review = null
                        name = LocalCompletionWatches.Rule.SUGGESTED_NAME
                        requireCharging = false
                        requireUnmetered = false
                        requireWifi = false
                        offerWebhook = false
                        offerAndroidApp = false
                        offerPlexScan = false
                        collectionName = ""
                        event = LocalCompletionWatches.Event.COMPLETION
                        batteryText = ""
                        match = LocalCompletionWatches.Rule.Match.ALL
                        notice = null
                    }) { Text("Close rule preview") }
            }
        }
    }
    notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

internal val LocalCompletionWatches.Outcome.description get() = when (this) {
    LocalCompletionWatches.Outcome.WATCHING -> "Waiting for the selected files to finish."
    LocalCompletionWatches.Outcome.DELIVERED -> "Completion notice submitted to Android."
    LocalCompletionWatches.Outcome.DELIVERY_BLOCKED -> "Download finished. The completion notice could not be posted."
    LocalCompletionWatches.Outcome.SUBMISSION_UNVERIFIED -> "Chunks could not confirm the outcome of this notification submission."
    LocalCompletionWatches.Outcome.WEBHOOK_SUBMISSION_UNVERIFIED -> "Webhook submission outcome is unknown. It will not be repeated."
    LocalCompletionWatches.Outcome.WEBHOOK_ACKNOWLEDGED -> "The webhook endpoint acknowledged the request."
    LocalCompletionWatches.Outcome.WEBHOOK_NOT_SENT -> "No webhook request was sent."
    LocalCompletionWatches.Outcome.ANDROID_APP_SUBMISSION_UNVERIFIED -> "Android app handoff outcome is unknown. It will not be repeated."
    LocalCompletionWatches.Outcome.ANDROID_APP_SUBMITTED -> "Android accepted the app handoff request. The receiving app controls what happens next."
    LocalCompletionWatches.Outcome.ANDROID_APP_NOT_STARTED -> "Android did not start the chosen app for this handoff."
    LocalCompletionWatches.Outcome.PLEX_SCAN_SUBMISSION_UNVERIFIED -> "Plex may have received the scan request. Check the same library before requesting another scan."
    LocalCompletionWatches.Outcome.PLEX_SCAN_ACKNOWLEDGED -> "Plex acknowledged the scan request. Check Plex for individual files."
    LocalCompletionWatches.Outcome.PLEX_SCAN_NOT_SENT -> "No Plex scan request was sent for this completion."
    LocalCompletionWatches.Outcome.FAILURE_UNVERIFIED -> "A fresh read could not confirm the watched download’s error."
    LocalCompletionWatches.Outcome.FAILURE_SUBMISSION_UNVERIFIED -> "The download error notification outcome is unknown. It will not be repeated."
    LocalCompletionWatches.Outcome.FAILURE_DELIVERED -> "Download error notice submitted to Android."
    LocalCompletionWatches.Outcome.FAILURE_DELIVERY_BLOCKED -> "The confirmed download error could not be posted to Android."
    LocalCompletionWatches.Outcome.FINISHED_WITHOUT_FAILURE -> "The watched download finished before an engine error was confirmed."
    LocalCompletionWatches.Outcome.APPLYING_COLLECTION -> "Checking the reviewed Collection action."
    LocalCompletionWatches.Outcome.COLLECTION_UPDATE_UNVERIFIED -> "Collection membership could not be confirmed. Review it in transfer Details."
    LocalCompletionWatches.Outcome.COLLECTION_MEMBERSHIP_CONFIRMED -> "Collection membership confirmed on this device."
    LocalCompletionWatches.Outcome.COLLECTION_NOT_APPLIED -> "The Collection action ended before changing membership."
    LocalCompletionWatches.Outcome.CONDITION_UNMET -> "The selected device condition group was unmet or unavailable when the event occurred."
    LocalCompletionWatches.Outcome.FILES_CHANGED -> "The selected files changed. Review the download before watching again."
    LocalCompletionWatches.Outcome.FILES_UNVERIFIED -> "The current file selection could not be verified."
    LocalCompletionWatches.Outcome.STOPPED -> "The download stopped before completing."
    LocalCompletionWatches.Outcome.TARGET_LOST -> "The watched download is no longer in this engine session."
    LocalCompletionWatches.Outcome.CANCELLED -> "The rule was turned off."
}
