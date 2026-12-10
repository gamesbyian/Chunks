package io.github.gamesbyian.chunks

import android.app.Notification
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

/** One-shot opt-ins for an exact running Local job. Process restart drops all subscriptions. */
internal class LocalCompletionWatches(private val capacity: Int = 32) {
    data class Key(val hash: String, val generation: String)
    enum class Outcome {
        WATCHING, DELIVERED, DELIVERY_BLOCKED, SUBMISSION_UNVERIFIED, CONDITION_UNMET, FILES_CHANGED, FILES_UNVERIFIED, STOPPED,
        TARGET_LOST, CANCELLED, WEBHOOK_SUBMISSION_UNVERIFIED, WEBHOOK_ACKNOWLEDGED, WEBHOOK_NOT_SENT,
        ANDROID_APP_SUBMISSION_UNVERIFIED, ANDROID_APP_SUBMITTED, ANDROID_APP_NOT_STARTED,
        PLEX_SCAN_SUBMISSION_UNVERIFIED, PLEX_SCAN_ACKNOWLEDGED, PLEX_SCAN_NOT_SENT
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
        val offerPlexScan: Boolean = false
    ) {
        init {
            require(validName(name) && (match == Match.ALL || hasConditions) &&
                (minimumBatteryPercent == null || minimumBatteryPercent in 1..100))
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
    data class Entry(val id: Long, val outcome: Outcome, val recordedAt: Long = 0, val activeName: String? = null)
    data class ActiveReview(val id: Long, val rule: Rule, val selectedFiles: Int, val selectedBytes: Long)

    private data class Watch(
        val id: Long, val wantedBytes: Long, val files: List<Int>, val outcome: Outcome, val rule: Rule
    ) {
        fun entry() = Entry(id, outcome, activeName = rule.name.takeIf { outcome == Outcome.WATCHING })
    }

    private var nextId = 1L
    private val terminal = ArrayDeque<Entry>()
    private val centreState = MutableStateFlow<List<Entry>>(emptyList())
    val centre = centreState.asStateFlow()

    private val watches = LinkedHashMap<Key, Watch>()
    private val state = MutableStateFlow<Map<Key, Outcome>>(emptyMap())
    val outcomes = state.asStateFlow()

    @Synchronized fun watch(
        status: LocalTransferStatus, files: List<Int>, rule: Rule = Rule.DEFAULT
    ): Boolean {
        if (!canWatch(status) || files.isEmpty()) return false
        val key = key(status)
        val existing = watches[key]
        if (existing?.outcome == Outcome.WATCHING) {
            return existing.rule == rule && existing.files == files && existing.wantedBytes == status.wantedBytes
        }
        if (key !in watches && watches.size >= capacity) {
            val finished = watches.entries.firstOrNull { it.value.outcome != Outcome.WATCHING }?.key ?: return false
            watches.remove(finished)
        }
        watches[key] = Watch(nextId++, status.wantedBytes, files.toList(), Outcome.WATCHING, rule)
        publish()
        return true
    }

    @Synchronized fun cancel(key: Key) {
        val removed = watches.remove(key) ?: return
        if (removed.outcome == Outcome.WATCHING) rememberOutcome(removed.copy(outcome = Outcome.CANCELLED))
        publish()
    }

    @Synchronized fun cancelRule(id: Long) {
        val current = watches.entries.firstOrNull { it.value.id == id && it.value.outcome == Outcome.WATCHING }
        if (current != null) cancel(current.key)
    }

    @Synchronized fun reviewRule(id: Long): ActiveReview? = watches.values
        .firstOrNull { it.id == id && it.outcome == Outcome.WATCHING }
        ?.let { ActiveReview(it.id, it.rule, it.files.size, it.wantedBytes) }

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
                    completed(row) -> {
                        pending[key] = watch
                        continue
                    }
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
        val evidence = candidates.mapValues { (key) ->
            try { readCompletion(key) } catch (_: Exception) { null }
        }
        synchronized(this) {
            val ready = LinkedHashMap<Key, Watch>()
            for ((key, watch) in candidates) {
                if (watches[key] !== watch) continue
                val current = evidence.getValue(key)
                val outcome = when {
                    current == null || key(current.status) != key -> Outcome.FILES_UNVERIFIED
                    current.selectedFiles != watch.files || current.status.wantedBytes != watch.wantedBytes ->
                        Outcome.FILES_CHANGED
                    !completed(current.status) || !current.verifiedFilesComplete -> continue
                    !watch.rule.permits(readConditions) -> Outcome.CONDITION_UNMET
                    else -> {
                        val awaitingDelivery = watch.copy(outcome = Outcome.DELIVERY_BLOCKED)
                        ready[key] = awaitingDelivery
                        watches[key] = awaitingDelivery
                        continue
                    }
                }
                val finished = watch.copy(outcome = outcome)
                watches[key] = finished
                rememberOutcome(finished)
            }
            val sent = ready.isNotEmpty() && beforeDelivery(ready.values.map { it.id }) && deliver(ready.size)
            val requestedHandoffs = ready.values.flatMap { watch -> watch.rule.handoffs().map { watch.id to it } }
            if (requestedHandoffs.isNotEmpty()) offerHandoffs(requestedHandoffs)
            for ((key, awaitingDelivery) in ready) {
                val finished = if (sent) awaitingDelivery.copy(outcome = Outcome.DELIVERED) else awaitingDelivery
                watches[key] = finished
                rememberOutcome(finished)
            }
            publish()
        }
    }

    private fun rememberOutcome(watch: Watch) {
        terminal.addFirst(watch.entry().copy(recordedAt = System.currentTimeMillis()))
        if (terminal.size > capacity) terminal.removeLast()
    }

    private fun publish() {
        state.value = watches.mapValues { it.value.outcome }
        centreState.value = watches.values.filter { it.outcome == Outcome.WATCHING }.map { it.entry() } + terminal
    }

    companion object {
        fun key(status: LocalTransferStatus) = Key(status.infoHash, status.nativeReviewToken)

        fun canWatch(status: LocalTransferStatus): Boolean =
            status.nativeReviewToken.isNotBlank() && status.metadataKnown &&
                status.state == LocalTransferState.DOWNLOADING && !status.stopped && !status.stopsAfterCheck &&
                status.error == null && status.wantedBytes > 0 && status.doneBytes in 0 until status.wantedBytes

        private fun completed(status: LocalTransferStatus): Boolean =
            status.metadataKnown && !status.stopsAfterCheck && status.error == null &&
                (status.state == LocalTransferState.FINISHED || status.state == LocalTransferState.SEEDING) &&
                status.wantedBytes > 0 && status.doneBytes == status.wantedBytes && status.progressPpm == 1_000_000
    }
}

internal object LocalCompletionNotices {
    val watches = LocalCompletionWatches()
    private const val NOTICE_ID = 4129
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

    private fun recordSubmission(context: Context, ids: List<Long>): Boolean = synchronized(historyLock) {
        if (!allowed(context)) return@synchronized false
        val now = System.currentTimeMillis()
        val attempts = ids.map { LocalCompletionHistoryStore.Receipt("$sessionId.$it", now,
            LocalCompletionWatches.Outcome.SUBMISSION_UNVERIFIED) }
        try {
            LocalCompletionHistoryStore(context).append(attempts, now, retryUnconfirmedWrite = true).also { saved ->
                if (saved) historyChanges.value++
            }
        } catch (_: Exception) { false }
    }

    fun allowed(context: Context): Boolean = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        activityVisible(context) && manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(LocalEngineService.CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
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
        readCompletion: (LocalCompletionWatches.Key) -> LocalCompletionObservation?
    ) {
        watches.observe(rows, readCompletion, readConditions = { DeviceTransferConditions.read(context) },
            beforeDelivery = { ids -> recordSubmission(context, ids) },
            offerHandoffs = { requests -> prepareHandoffs(context, requests) }) deliver@{ count ->
            if (!allowed(context)) return@deliver false
            try {
                val open = PendingIntent.getActivity(context, 0,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                context.getSystemService(NotificationManager::class.java).notify(NOTICE_ID,
                    Notification.Builder(context, LocalEngineService.CHANNEL_ID)
                        .setContentTitle("Chunks download finished")
                        .setContentText(if (count == 1) "The selected files finished downloading."
                            else "$count watched downloads finished.")
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setVisibility(Notification.VISIBILITY_SECRET)
                        .setContentIntent(open).setAutoCancel(true).build())
                true
            } catch (_: RuntimeException) { false }
        }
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
    var batteryText by remember(view) { mutableStateOf("") }
    val battery = batteryText.toIntOrNull()?.takeIf { it in 1..100 }
    val batteryValid = batteryText.isEmpty() || battery != null
    var match by remember(view) { mutableStateOf(LocalCompletionWatches.Rule.Match.ALL) }
    val selected = requireCharging || requireUnmetered || requireWifi || battery != null
    val effectiveMatch = if (selected) match else LocalCompletionWatches.Rule.Match.ALL
    var checkedConditions by remember(view, review, requireCharging, requireUnmetered, requireWifi, batteryText, effectiveMatch) {
        mutableStateOf<List<String>?>(null)
    }
    var notice by remember(view) { mutableStateOf<String?>(null) }
    val outcome = outcomes[key]
    if (outcome == null && !canWatch) return

    if (outcome == LocalCompletionWatches.Outcome.WATCHING) {
        Text("Watching this download while its current engine session runs.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            LocalCompletionNotices.watches.cancel(key)
            scope.launch(Dispatchers.IO) { LocalCompletionNotices.publishHistory(context) }
        },
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel completion notice") }
    } else {
        outcome?.let { Text(it.description, style = MaterialTheme.typography.bodySmall) }
        if (canWatch) {
            fun checkSelection(
                enable: CompletionReview?, rule: LocalCompletionWatches.Rule? = null, checkOnly: Boolean = false
            ) {
                if (pending) return
                pending = true
                notice = null
                checkedConditions = null
                scope.launch {
                    try {
                        val (allowed, selection, checks) = withContext(Dispatchers.IO) {
                            val authorized = LocalCompletionNotices.allowed(context)
                            val selection = if (authorized) readSelection() else null
                            val checks = if (checkOnly && selection != null && rule != null &&
                                LocalCompletionWatches.key(selection.status) == key && CompletionReview.from(selection) == enable)
                                rule.checks(readDeviceConditions(context)) else emptyList()
                            Triple(authorized, selection, checks)
                        }
                        notice = when {
                            !allowed || TransferPrivacyPolicyStore.revision != privacyRevision ||
                                !LocalCompletionNotices.allowed(context) -> {
                                review = null
                                "Completion notices need Android notifications and visible transfer activity."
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
                                selection.status, selection.selectedFiles, rule) -> {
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
                    onClick = { checkSelection(null) }) { Text("Notify when selected files finish") }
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
                                    batteryText = rule.minimumBatteryPercent?.toString().orEmpty()
                                    match = rule.match
                                    notice = "Template loaded. Review the current download before enabling the rule."
                                }
                            }) {
                                Column {
                                    Text(template.rule.name)
                                    Text(template.rule.conditionSummary(), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
                OutlinedTextField(value = name, onValueChange = {
                    if (it.length <= LocalCompletionWatches.Rule.MAX_NAME_LENGTH) name = it
                }, enabled = !pending, singleLine = true, label = { Text("Rule name") })
                Text("When the selected files are verified complete on this device")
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
                    Text(when (effectiveMatch) {
                        LocalCompletionWatches.Rule.Match.ALL -> "Android must confirm every selected condition when the files finish."
                        LocalCompletionWatches.Rule.Match.ANY -> "Android must confirm at least one selected condition when the files finish."
                        LocalCompletionWatches.Rule.Match.NONE -> "Android must report every selected condition as unmet when the files finish."
                    })
                }
                Text("Then post one Android notification during this download session")
                FilterChip(selected = offerWebhook, onClick = { offerWebhook = !offerWebhook }, enabled = !pending,
                    modifier = Modifier.heightIn(min = 48.dp), label = { Text("Prepare a webhook for review") })
                FilterChip(selected = offerAndroidApp, onClick = { offerAndroidApp = !offerAndroidApp }, enabled = !pending,
                    modifier = Modifier.heightIn(min = 48.dp), label = { Text("Prepare an Android app handoff") })
                FilterChip(selected = offerPlexScan, onClick = { offerPlexScan = !offerPlexScan }, enabled = !pending,
                    modifier = Modifier.heightIn(min = 48.dp), label = { Text("Offer a Plex library scan") })
                if (offerWebhook || offerAndroidApp || offerPlexScan) Text("Review the destination and event in Options → Automation after completion before anything is sent.",
                    style = MaterialTheme.typography.bodySmall)
                val label = name.trim()
                fun ruleWithName(ruleName: String) = LocalCompletionWatches.Rule(
                    ruleName, requireCharging, requireUnmetered, requireWifi, effectiveMatch, battery, offerWebhook, offerAndroidApp, offerPlexScan)
                val validDraft = batteryValid && LocalCompletionWatches.Rule.validName(label)
                OutlinedButton(enabled = !pending && validDraft, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                    if (pending || !validDraft || latestView !== view) return@OutlinedButton
                    val template = ruleWithName(label)
                    pending = true
                    scope.launch {
                        try {
                            val savedTemplate = withContext(Dispatchers.IO) {
                                TransferPrivacyPolicyStore.revision == privacyRevision &&
                                    LocalCompletionNotices.saveTemplate(context, template)
                            }
                            notice = if (savedTemplate) "Rule template saved for future reviews."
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
                        checkSelection(openReview, ruleWithName(label))
                    }) {
                    Text("Enable completion rule")
                }
                OutlinedButton(enabled = !pending, modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        review = null
                        name = LocalCompletionWatches.Rule.SUGGESTED_NAME
                        requireCharging = false
                        requireUnmetered = false
                        requireWifi = false
                        offerWebhook = false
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
    LocalCompletionWatches.Outcome.CONDITION_UNMET -> "Download finished. The selected device condition group was unmet or unavailable."
    LocalCompletionWatches.Outcome.FILES_CHANGED -> "The selected files changed. Review the download before watching again."
    LocalCompletionWatches.Outcome.FILES_UNVERIFIED -> "The current file selection could not be verified."
    LocalCompletionWatches.Outcome.STOPPED -> "The download stopped before completing."
    LocalCompletionWatches.Outcome.TARGET_LOST -> "The watched download is no longer in this engine session."
    LocalCompletionWatches.Outcome.CANCELLED -> "The completion rule was turned off."
}
