package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
        WATCHING, DELIVERED, DELIVERY_BLOCKED, CONDITION_UNMET, FILES_CHANGED, FILES_UNVERIFIED, STOPPED,
        TARGET_LOST, CANCELLED
    }

    data class Rule(val name: String, val requireCharging: Boolean = false, val requireUnmetered: Boolean = false) {
        init { require(validName(name)) }

        fun permits(readConditions: () -> DeviceTransferConditions): Boolean {
            if (!requireCharging && !requireUnmetered) return true
            return checks(readConditions()).all { it.confirmed == true }
        }

        data class Check(val label: String, val confirmed: Boolean?)

        fun checks(observed: DeviceTransferConditions): List<Check> = buildList {
            if (requireCharging) add(Check("Charging", observed.charging))
            if (requireUnmetered) add(Check("Unmetered connection", observed.unmetered))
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

    @Synchronized fun clearHistory() {
        terminal.clear()
        publish()
    }

    fun observe(
        rows: List<LocalTransferStatus>,
        readCompletion: (Key) -> LocalCompletionObservation?,
        readConditions: () -> DeviceTransferConditions = { DeviceTransferConditions(null, null, null, null) },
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
            val sent = ready.isNotEmpty() && deliver(ready.size)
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
    private var recordedEntries: List<LocalCompletionWatches.Entry> = emptyList()
    private var retryHistoryAt = 0L

    fun readHistory(context: Context): List<LocalCompletionHistoryStore.Receipt>? =
        synchronized(historyLock) {
            if (!activityVisible(context)) return@synchronized null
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
            if (LocalCompletionHistoryStore(context).append(receipts)) historyChanges.value++
            recordedEntries = entries
            retryHistoryAt = 0L
        } catch (_: Exception) {
            retryHistoryAt = SystemClock.elapsedRealtime() + 30_000
        }
    }

    fun clearHistory(context: Context): Boolean = synchronized(historyLock) {
        if (!activityVisible(context)) return@synchronized false
        if (!LocalCompletionHistoryStore(context).clear()) return@synchronized false
        watches.clearHistory()
        recordedEntries = emptyList()
        retryHistoryAt = 0L
        historyChanges.value++
        true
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
        watches.observe(rows, readCompletion, readConditions = { DeviceTransferConditions.read(context) }) deliver@{ count ->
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
    var checkedConditions by remember(view, review, requireCharging, requireUnmetered) {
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
                                checkedConditions = listOf("Current check · ${selection.selectedFiles.size} reviewed files still selected") +
                                    checks.map { result ->
                                        "${result.label} · " + when (result.confirmed) {
                                            true -> "confirmed now"
                                            false -> "unmet now"
                                            null -> "Android status unknown"
                                        }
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
                OutlinedTextField(value = name, onValueChange = {
                    if (it.length <= LocalCompletionWatches.Rule.MAX_NAME_LENGTH) name = it
                }, enabled = !pending, singleLine = true, label = { Text("Rule name") })
                Text("When the selected files are verified complete on this device")
                Text("Only if the same ${openReview.selectedFiles.size} selected files are still wanted")
                FilterChip(selected = requireCharging, onClick = { requireCharging = !requireCharging },
                    enabled = !pending, label = { Text("Only while charging") },
                    modifier = Modifier.heightIn(min = 48.dp))
                FilterChip(selected = requireUnmetered, onClick = { requireUnmetered = !requireUnmetered },
                    enabled = !pending, label = { Text("Only on an unmetered connection") },
                    modifier = Modifier.heightIn(min = 48.dp))
                if (requireCharging || requireUnmetered) {
                    Text("Android must confirm every selected condition when the files finish.")
                }
                Text("Then post one Android notification during this download session")
                val label = name.trim()
                OutlinedButton(enabled = !pending, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                    val rule = LocalCompletionWatches.Rule(LocalCompletionWatches.Rule.SUGGESTED_NAME,
                        requireCharging, requireUnmetered)
                    checkSelection(openReview, rule, checkOnly = true)
                }) { Text("Check current rule conditions") }
                checkedConditions?.let { lines ->
                    val clipboard = rememberInformationClipboard(lines, sensitive = true) {
                        latestWatchable && latestView === view && checkedConditions === lines &&
                            TransferPrivacyPolicyStore.revision == privacyRevision
                    }
                    SelectableInformation(clipboard) { Text(lines.joinToString("\n"), style = MaterialTheme.typography.bodySmall) }
                }
                OutlinedButton(enabled = !pending && LocalCompletionWatches.Rule.validName(label),
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        checkSelection(openReview, LocalCompletionWatches.Rule(label, requireCharging, requireUnmetered))
                    }) {
                    Text("Enable completion rule")
                }
                OutlinedButton(enabled = !pending, modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        review = null
                        name = LocalCompletionWatches.Rule.SUGGESTED_NAME
                        requireCharging = false
                        requireUnmetered = false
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
    LocalCompletionWatches.Outcome.CONDITION_UNMET -> "Download finished. Android did not confirm all device conditions for this rule."
    LocalCompletionWatches.Outcome.FILES_CHANGED -> "The selected files changed. Review the download before watching again."
    LocalCompletionWatches.Outcome.FILES_UNVERIFIED -> "The current file selection could not be verified."
    LocalCompletionWatches.Outcome.STOPPED -> "The download stopped before completing."
    LocalCompletionWatches.Outcome.TARGET_LOST -> "The watched download is no longer in this engine session."
    LocalCompletionWatches.Outcome.CANCELLED -> "The completion rule was turned off."
}
