package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import java.util.UUID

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
    val selected = inventory.files.filter { it.wanted }.takeIf { it.isNotEmpty() } ?: return null
    return LocalCompletionObservation(inventory.status, selected.map { it.index },
        verifiedFilesComplete = selected.all { it.doneBytes == it.sizeBytes },
        nonemptyFiles = selected.count { it.sizeBytes > 0 },
        verifiedNonempty = selected.count { it.sizeBytes > 0 && it.doneBytes == it.sizeBytes })
}

/** Fresh exact registration and priority read. Error evidence does not assert file completion. */
internal fun LocalTorrentEngine.observeDownloadFailure(infoHash: String, token: String): LocalCompletionObservation? =
    synchronized(this) {
        if (token.isBlank()) return@synchronized null
        val before = exactStatus(infoHash)?.takeIf { it.nativeReviewToken == token && it.retryableError }
            ?: return@synchronized null
        val files = readFilePriorities(infoHash, io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.MAX_FILES)?.filter { it.wanted }?.map { it.index }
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
        init {
            require(minimumSelectedMiB == null || minimumSelectedMiB > 0)
            require(maximumSelectedMiB == null || maximumSelectedMiB >= (minimumSelectedMiB ?: 1))
            require(!onError || !offerHandoff)
            require(validName(name) && (match == Match.ALL || hasConditions) &&
                (minimumBatteryPercent == null || minimumBatteryPercent in 1..100))
        }

        enum class Match(val label: String) { ALL("All conditions"), ANY("Any condition"), NONE("No conditions match") }
        private val hasConditions get() = hours != null || requireCharging || requireUnmetered || requireWifi ||
            minimumBatteryPercent != null || minimumSelectedMiB != null || maximumSelectedMiB != null

        fun permits(selectedBytes: Long? = null, readConditions: () -> DeviceTransferConditions): Boolean =
            !hasConditions || evaluate(checks(readConditions(), selectedBytes)) == true

        data class Check(val label: String, val confirmed: Boolean?, val observedValue: String? = null,
                         val unknown: String = "Android status unknown")

        fun checks(observed: DeviceTransferConditions, selectedBytes: Long? = null): List<Check> = buildList {
            // Both bounds form one condition, including in Any and None groups.
            if (minimumSelectedMiB != null || maximumSelectedMiB != null) {
                val bytes = selectedBytes?.takeIf { it >= 0 }
                val range = when {
                    minimumSelectedMiB == null -> "at most $maximumSelectedMiB MiB"
                    maximumSelectedMiB == null -> "at least $minimumSelectedMiB MiB"
                    else -> "$minimumSelectedMiB to $maximumSelectedMiB MiB inclusive"
                }
                val low = (minimumSelectedMiB ?: 0) * 1048576L
                val high = maximumSelectedMiB?.times(1048576L) ?: Long.MAX_VALUE
                add(Check("Selected files total $range", bytes?.let { it in low..high },
                    bytes?.let { "$it bytes" }, "Selection unavailable"))
            }
            hours?.let { window ->
                add(Check("Observed during $window UTC (end excluded)", observed.utcTime?.let(window::includes),
                    observed.utcTime?.let { "$it UTC" }, "Time unknown"))
            }
            if (requireCharging) add(Check("Charging", observed.charging))
            if (requireUnmetered) add(Check("Unmetered connection", observed.unmetered))
            if (requireWifi) add(Check("Wi-Fi", observed.wifi))
            minimumBatteryPercent?.let { minimum ->
                val battery = observed.batteryPercent
                add(Check("Battery at $minimum% or higher", battery?.let { it >= minimum }, battery?.let { "$it%" }))
            }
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

        fun conditionReport(checks: List<Check>): List<String> {
            val predicate = when (evaluate(checks)) {
                true -> "Selected condition group confirmed now"
                false -> "Selected condition group is unmet now"
                null -> "Selected condition group is unknown now"
            }
            return listOf(predicate) + checks.map { result ->
                val status = when (result.confirmed) {
                    true -> "confirmed now"
                    false -> "unmet now"
                    null -> result.unknown
                }
                listOfNotNull(result.label, status, result.observedValue).joinToString(" · ")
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
        fun entry() = Entry(id, outcome, omitTime = omitTime, onError = rule.onError, activeName = rule.name.takeIf { outcome == Outcome.WATCHING })
    }

    private var nextId = 1L
    private val terminal = ArrayDeque<Entry>()
    private val centreState = MutableStateFlow<List<Entry>>(emptyList())
    val centre = centreState.asStateFlow()

    /** Only fields used by the count-only checkpoint and terminal receipt writer. */
    data class History(val activeIds: List<Long> = emptyList(), val terminal: List<Entry> = emptyList())
    private val historyState = MutableStateFlow(History())
    val history: History get() = historyState.value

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
        historyState.value = History(active.map { it.id }, recorded)
        centreState.value = active + terminal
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

internal object LocalCompletionNotices {
    val watches = LocalCompletionWatches()
    private const val NOTICE_ID = 4129
    private const val ERROR_NOTICE_ID = 4130
    private const val FILE_NOTICE_ID = 4131
    private const val EVERY_COUNT = "chunks.finished.count"
    // Service polls use a single lane. Do not walk a large incomplete file list on every tick.
    private var nextPartialCheck = 0L
    private val historyLock = Any()
    private val sessionId = UUID.randomUUID().toString()
    private val historyChanges = MutableStateFlow(0L)
    val historyRevision = historyChanges.asStateFlow()
    private var recordedHistory = LocalCompletionWatches.History()
    private var retryHistoryAt = 0L

    private fun liveEntry(receipt: LocalCompletionHistoryStore.Receipt) = watches.centre.value.firstOrNull {
        it.outcome == receipt.outcome && receipt.key == "$sessionId.${it.id}" && receipt.recordedAt == it.recordedAt
    }

    fun pendingHandoff(receipt: LocalCompletionHistoryStore.Receipt): Boolean =
        receipt.outcome == LocalCompletionWatches.Outcome.DELIVERED && receipt.currentAt(System.currentTimeMillis()) &&
            liveEntry(receipt)?.offerHandoff == true

    fun reservedHandoff(receipt: LocalCompletionHistoryStore.Receipt): Boolean =
        liveEntry(receipt.copy(outcome = LocalCompletionWatches.Outcome.HANDOFF_UNCERTAIN)) != null

    fun reservedWebhook(context: Context, reservation: LocalCompletionHistoryStore.Receipt): Boolean =
        synchronized(historyLock) {
            reservation.outcome == LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN && liveEntry(reservation) != null &&
                readHistory(context)?.contains(reservation) == true
        }

    fun transitionHandoff(context: Context, receipt: LocalCompletionHistoryStore.Receipt,
        next: LocalCompletionWatches.Outcome, omitTime: Boolean = receipt.omitTime): Boolean = synchronized(historyLock) {
        val entry = liveEntry(receipt) ?: return@synchronized false
        if (receipt.outcome == LocalCompletionWatches.Outcome.DELIVERED &&
            (!activityVisible(context) || !entry.offerHandoff || retryHistoryAt != 0L)) return@synchronized false
        try {
            LocalCompletionHistoryStore(context).transition(receipt, next, omitTime = omitTime) && watches.settleOffer(entry, next)
        } catch (_: Exception) {
            // A failed commit may still change the preference cache. Retire the live authority too.
            watches.settleOffer(entry, when (next) {
                LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN, LocalCompletionWatches.Outcome.WEBHOOK_REVOKED ->
                    LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN
                else -> if (entry.outcome == LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN) entry.outcome
                    else LocalCompletionWatches.Outcome.HANDOFF_UNCERTAIN
            })
            retryHistoryAt = SystemClock.elapsedRealtime() + 30_000
            false
        } finally {
            historyChanges.value++
        }
    }

    fun readHistory(context: Context): List<LocalCompletionHistoryStore.Receipt>? =
        synchronized(historyLock) {
            if (!activityVisible(context) || retryHistoryAt != 0L) return@synchronized null
            try { LocalCompletionHistoryStore(context).read() } catch (_: Exception) { null }
        }

    fun publishHistory(context: Context) = synchronized(historyLock) {
        if (SystemClock.elapsedRealtime() < retryHistoryAt) return@synchronized
        val snapshot = watches.history
        if (snapshot == recordedHistory && retryHistoryAt == 0L) return@synchronized
        try {
            val receipts = snapshot.terminal.map {
                LocalCompletionHistoryStore.Receipt("$sessionId.${it.id}", it.recordedAt, it.outcome, it.omitTime)
            }
            val saved = LocalCompletionHistoryStore(context).append(receipts,
                retryUnconfirmedWrite = retryHistoryAt != 0L,
                checkpoint = LocalCompletionHistoryStore.Checkpoint(sessionId, System.currentTimeMillis(), snapshot.activeIds.size))
            recordedHistory = snapshot
            retryHistoryAt = 0L
            if (saved) historyChanges.value++
        } catch (_: Exception) {
            val firstFailure = retryHistoryAt == 0L
            retryHistoryAt = SystemClock.elapsedRealtime() + 30_000
            if (firstFailure) historyChanges.value++
        }
    }

    fun earlierWatches(context: Context): List<LocalCompletionHistoryStore.Checkpoint> = synchronized(historyLock) {
        if (!activityVisible(context) || retryHistoryAt != 0L) return@synchronized emptyList()
        try { LocalCompletionHistoryStore(context).earlierWatches(sessionId) } catch (_: Exception) { emptyList() }
    }

    fun clearHistory(context: Context): Boolean = synchronized(historyLock) {
        if (!activityVisible(context)) return@synchronized false
        if (!LocalCompletionHistoryStore(context).clear()) return@synchronized false
        watches.clearHistory()
        recordedHistory = LocalCompletionWatches.History()
        retryHistoryAt = 0L
        historyChanges.value++
        true
    }

    fun withdraw(context: Context) {
        for (id in listOf(NOTICE_ID, ERROR_NOTICE_ID, FILE_NOTICE_ID, StandingDownloadNotices.noticeId, StandingErrorNotices.noticeId))
            try { context.getSystemService(NotificationManager::class.java).cancel(id) }
        catch (_: RuntimeException) { /* Withdrawal failure cannot prevent locking. */ }
    }

    /** Whether a notice can be shown now: one about an error, one about a finished download, or, with null, either. */
    fun allowed(context: Context, error: Boolean? = null): Boolean = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        activityVisible(context) && manager.areNotificationsEnabled() &&
            LocalNoticeChannel.canPost(manager, error?.let(LocalNoticeChannel::of))
    } catch (_: RuntimeException) {
        false
    }

    fun activityVisible(context: Context): Boolean = try {
        TransferPrivacyPolicyStore(context).mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER
    } catch (_: RuntimeException) {
        false
    }

    /** Its own notice, so it neither replaces nor is replaced by a chosen download's. Unread counts add up. */
    private fun postEvery(context: Context, notices: StandingDownloadRule, added: Int): Boolean {
        val error = notices === StandingErrorNotices
        if (!allowed(context, error)) return false
        return try {
            val manager = context.getSystemService(NotificationManager::class.java)
            val unread = manager.activeNotifications.firstOrNull { it.id == notices.noticeId }
                ?.notification?.extras?.getInt(EVERY_COUNT, 0) ?: 0
            val count = unread + added
            val notification = Notification.Builder(context, LocalNoticeChannel.of(error).id)
                .setContentTitle(if (error) "Chunks transfer errors" else "Chunks downloads finished")
                .setContentText(if (error) {
                    if (count == 1) "1 transfer on this device reported an error." else "$count transfer errors on this device."
                } else if (count == 1) "1 download finished on this device." else "$count downloads finished on this device.")
                .addExtras(android.os.Bundle().apply { putInt(EVERY_COUNT, count) })
                .setSmallIcon(if (error) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setContentIntent(PendingIntent.getActivity(context, 0,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .setAutoCancel(true).build()
            TransferPrivacyPolicyStore(context).postIfLocalVisible { manager.notify(notices.noticeId, notification) }
        } catch (_: RuntimeException) { false }
    }

    fun observe(
        context: Context,
        rows: List<LocalTransferStatus>,
        readFailure: (LocalCompletionWatches.Key) -> LocalCompletionObservation? = { null },
        engineCurrent: () -> Boolean = { true },
        readCompletion: (LocalCompletionWatches.Key) -> LocalCompletionObservation?
    ) {
        fun post(count: Int, failure: Boolean, files: Boolean = false): Boolean {
            if (!allowed(context, failure)) return false
            return try {
                val open = PendingIntent.getActivity(context, 0,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                val notification = Notification.Builder(context, LocalNoticeChannel.of(failure).id)
                        .setContentTitle(if (files) "Chunks file milestone" else if (failure) "Chunks download error" else "Chunks download finished")
                        .setContentText(if (files) "The selected file count reached its verification target." else if (failure) {
                            if (count == 1) "A watched download reported an engine error."
                            else "$count watched downloads reported engine errors."
                        } else if (count == 1) "The selected files finished downloading."
                            else "$count watched downloads finished.")
                        .setSmallIcon(if (failure) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
                        .setVisibility(Notification.VISIBILITY_SECRET)
                        .setContentIntent(open).setAutoCancel(true).build()
                TransferPrivacyPolicyStore(context).postIfLocalVisible {
                    context.getSystemService(NotificationManager::class.java).notify(if (files) FILE_NOTICE_ID else if (failure) ERROR_NOTICE_ID else NOTICE_ID, notification)
                }
            } catch (_: RuntimeException) { false }
        }
        try {
            val now = android.os.SystemClock.elapsedRealtime()
            val partial = now >= nextPartialCheck
            if (partial) nextPartialCheck = now + 15_000L
            DurableDownloadNotices.observe(context, rows, engineCurrent, readCompletion, readFailure,
                watches::offerPostedCompletion, samplePartial = partial, postFiles = { post(1, false, true) }) { count, error -> post(count, error) }
        } catch (_: Exception) {
            // A failed read cannot consume a waiting event. A claimed event never dispatches twice.
        }
        try { StandingDownloadNotices.observe(context, rows, engineCurrent, readCompletion) { postEvery(context, StandingDownloadNotices, it) } }
        catch (_: Exception) { /* As above. This rule cannot hold back the others. */ }
        try { StandingErrorNotices.observe(context, rows, engineCurrent, readFailure) { postEvery(context, StandingErrorNotices, it) } }
        catch (_: Exception) { /* As above. */ }
        val placements = mutableListOf<LocalCompletionWatches.Placement>()
        val webhooks = mutableListOf<LocalCompletionWatches.WebhookDelivery>()
        watches.observe(rows, readCompletion, queuePlacement = { placements.add(it) }, queueWebhook = { webhooks.add(it) },
            readConditions = { DeviceTransferConditions.read(context) },
            readFailure = readFailure, deliverFailure = { engineCurrent() && post(it, true) }) { post(it, false) }
        publishHistory(context)
        placements.forEach { place(context, it, engineCurrent, readCompletion) }
        webhooks.forEach { dispatchWebhook(context, it, engineCurrent, readCompletion) }
        dispatchStandingWebhook(context, rows, engineCurrent, readFailure, readCompletion)
    }

    private val standingLane = java.util.concurrent.atomic.AtomicBoolean()
    private var nextStandingCheck = 0L

    /** Standing webhook rules for this device, checked off the engine poll lane and never twice at once. */
    private fun dispatchStandingWebhook(
        context: Context, rows: List<LocalTransferStatus>, engineCurrent: () -> Boolean,
        readFailure: (LocalCompletionWatches.Key) -> LocalCompletionObservation?,
        readCompletion: (LocalCompletionWatches.Key) -> LocalCompletionObservation?
    ) {
        val now = SystemClock.elapsedRealtime()
        if (now < nextStandingCheck || !activityVisible(context) || !standingLane.compareAndSet(false, true)) return
        nextStandingCheck = now + 15_000L
        try {
            webhookLane.execute {
                try {
                    val byHash = rows.associateBy { it.infoHash }
                    CompletionHandoff.runner(context).tickDevice(rows.map {
                        CompletionHandoff.Runner.DeviceTransfer(it.infoHash, LocalCompletionWatches.completed(it), LocalCompletionWatches.canWatch(it), it.wantedBytes,
                            LocalCompletionWatches.nativeFailure(it), it.name, localTransferKey(it)?.storedIdentity() ?: it.infoHash)
                    }, { engineCurrent() && activityVisible(context) }, failed = { row ->
                        val key = LocalCompletionWatches.key(byHash.getValue(row.hash))
                        key.generation.isNotBlank() && readFailure(key)?.let {
                            LocalCompletionWatches.key(it.status) == key && LocalCompletionWatches.nativeFailure(it.status)
                        } == true
                    }) { row ->
                        val key = LocalCompletionWatches.key(byHash.getValue(row.hash))
                        key.generation.isNotBlank() && readCompletion(key)?.let {
                            LocalCompletionWatches.key(it.status) == key && it.selectedFiles.isNotEmpty() &&
                                LocalCompletionWatches.completed(it.status) && it.verifiedFilesComplete
                        } == true
                    }
                } catch (_: Exception) {
                    // Nothing leaves before its record is saved, so a failed check is simply repeated.
                } finally { standingLane.set(false) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { standingLane.set(false) }
    }

    private val webhookLane = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "chunks-completion-webhook").apply { isDaemon = true }
    }

    /**
     * Send only after the uncertain receipt is durable and a fresh native read matches the
     * verified completion. The POST runs off the engine poll lane. No retry or replay.
     */
    private fun dispatchWebhook(
        context: Context, task: LocalCompletionWatches.WebhookDelivery, engineCurrent: () -> Boolean,
        readCompletion: (LocalCompletionWatches.Key) -> LocalCompletionObservation?
    ) {
        val entry = watches.centre.value.singleOrNull { it.id == task.id &&
            it.outcome == LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN } ?: return
        if (entry.omitTime != task.action.review.omitTime) return
        val receipt = LocalCompletionHistoryStore.Receipt("$sessionId.${task.id}", entry.recordedAt, entry.outcome, entry.omitTime)
        fun current() = engineCurrent() && TransferPrivacyPolicyStore.revision == task.action.privacyRevision &&
            activityVisible(context) && liveEntry(receipt) != null && receipt.currentAt(System.currentTimeMillis())
        // Without a durable reservation the request could repeat after a crash. Never send it.
        // History keeps an earlier saved uncertain receipt; otherwise it later records the block.
        if (readHistory(context)?.contains(receipt) != true) {
            synchronized(historyLock) { if (liveEntry(receipt) != null) watches.settleOffer(entry, LocalCompletionWatches.Outcome.WEBHOOK_BLOCKED) }
            historyChanges.value++
            return
        }
        val verified = try {
            current() && readCompletion(task.key)?.takeIf { fresh ->
                LocalCompletionWatches.key(fresh.status) == task.key && LocalCompletionWatches.completed(fresh.status) &&
                    !fresh.status.stopped && fresh.verifiedFilesComplete &&
                    CompletionReview.from(fresh) == CompletionReview.from(task.evidence)
            } != null && current()
        } catch (_: RuntimeException) { false }
        fun settle(next: LocalCompletionWatches.Outcome) = synchronized(historyLock) {
            if (liveEntry(receipt) == null) return@synchronized
            try {
                if (LocalCompletionHistoryStore(context).transition(receipt, next)) watches.settleOffer(entry, next)
            } catch (_: Exception) {
                retryHistoryAt = SystemClock.elapsedRealtime() + 30_000
            } finally { historyChanges.value++ }
        }
        if (!verified) return settle(LocalCompletionWatches.Outcome.WEBHOOK_BLOCKED)
        try {
            webhookLane.execute {
                val result = try {
                    task.action.sender.deliver(task.action.review, receipt, task.action.secret) { current() }
                } catch (_: RuntimeException) { LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN }
                if (result != LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN) settle(result)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            settle(LocalCompletionWatches.Outcome.WEBHOOK_BLOCKED)
        }
    }

    /** Only the poll that verified completion receives a placement. History never creates one. */
    private fun place(context: Context, task: LocalCompletionWatches.Placement, engineCurrent: () -> Boolean,
                      readCompletion: (LocalCompletionWatches.Key) -> LocalCompletionObservation?) {
        val entry = watches.centre.value.singleOrNull { it.id == task.id &&
            it.outcome == LocalCompletionWatches.Outcome.COLLECTION_UNCONFIRMED } ?: return
        val receipt = LocalCompletionHistoryStore.Receipt("$sessionId.${task.id}", entry.recordedAt, entry.outcome)
        fun current() = engineCurrent() && TransferPrivacyPolicyStore.revision == task.action.privacyRevision &&
            liveEntry(receipt) != null && receipt.currentAt(System.currentTimeMillis())
        if (readHistory(context)?.contains(receipt) != true) return
        var attempted = false
        var confirmed = false
        try {
            val fresh = if (current()) readCompletion(task.key) else null
            val identity = fresh?.takeIf { LocalCompletionWatches.key(it.status) == task.key &&
                LocalCompletionWatches.completed(it.status) && !it.status.stopped && it.verifiedFilesComplete &&
                CompletionReview.from(it) == CompletionReview.from(task.evidence) }?.let { localTransferKey(it.status)?.storedIdentity() }
            if (identity != null && current()) synchronized(historyLock) {
                if (current() && readHistory(context)?.contains(receipt) == true) {
                    TransferPrivacyPolicyStore(context).postIfLocalVisible {
                        if (current()) confirmed = TransferCollectionStore(context).placeAfterCompletion(identity, task.action.name) {
                            current().also { allowed -> attempted = allowed }
                        }
                    }
                }
            }
        } catch (_: RuntimeException) { /* A possible write retains its unconfirmed receipt. */ }
        val next = when {
            confirmed -> LocalCompletionWatches.Outcome.COLLECTION_CONFIRMED
            attempted -> return
            else -> LocalCompletionWatches.Outcome.COLLECTION_SKIPPED
        }
        synchronized(historyLock) {
            if (liveEntry(receipt) == null) return
            try {
                if (LocalCompletionHistoryStore(context).transition(receipt, next)) watches.settleOffer(entry, next)
            } catch (_: Exception) {
                retryHistoryAt = SystemClock.elapsedRealtime() + 30_000
            } finally { historyChanges.value++ }
        }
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
    // A destination belongs to one open preview. Any reset or new preview needs a fresh check.
    var webhookMode by remember(view, review) { mutableStateOf(false) }
    var webhookAction by remember(view, review) { mutableStateOf<LocalCompletionWatches.WebhookAction?>(null) }
    var name by remember(view) { mutableStateOf(LocalCompletionWatches.Rule.SUGGESTED_NAME) }
    var requireCharging by remember(view) { mutableStateOf(false) }
    var requireUnmetered by remember(view) { mutableStateOf(false) }
    var collection by remember(view) { mutableStateOf("") }
    var onError by remember(view) { mutableStateOf(false) }
    var offerHandoff by remember(view) { mutableStateOf(false) }
    var requireWifi by remember(view) { mutableStateOf(false) }
    var batteryText by remember(view) { mutableStateOf("") }
    val battery = batteryText.toIntOrNull()?.takeIf { it in 1..100 }
    var sizeText by remember(view) { mutableStateOf("") }
    var hoursText by remember(view) { mutableStateOf("") }
    val hours = CompletionHours.parse(hoursText)
    var upperText by remember(view) { mutableStateOf("") }
    val upper = upperText.minimumSelectionMiB()
    val size = sizeText.minimumSelectionMiB()
    val valid = (hoursText.isEmpty() || hours != null) && validSelectionRange(sizeText, upperText) && (batteryText.isEmpty() || battery != null)
    var match by remember(view) { mutableStateOf(LocalCompletionWatches.Rule.Match.ALL) }
    val selected = hours != null || requireCharging || requireUnmetered || requireWifi || battery != null || size != null || upper != null
    val effectiveMatch = if (selected) match else LocalCompletionWatches.Rule.Match.ALL
    var checkedConditions by remember(view, review, requireCharging, requireUnmetered, requireWifi, batteryText, sizeText, upperText, hoursText, effectiveMatch) {
        mutableStateOf<List<String>?>(null)
    }
    var blocked by remember(view) { mutableStateOf(false) }
    var notice by remember(view) { mutableStateOf<String?>(null) }
    val outcome = outcomes[key]
    fun usePreset(preset: LocalCompletionWatches.Rule) {
        requireCharging = preset.requireCharging
        requireUnmetered = preset.requireUnmetered
        requireWifi = preset.requireWifi
        hoursText = preset.hours?.toString().orEmpty()
        upperText = preset.maximumSelectedMiB?.toString().orEmpty()
        sizeText = preset.minimumSelectedMiB?.toString().orEmpty()
        batteryText = preset.minimumBatteryPercent?.toString().orEmpty()
        match = preset.match
        offerHandoff = preset.offerHandoff
        checkedConditions = null
    }
    val finished = current && shown.nativeReviewToken.isNotBlank() && LocalCompletionWatches.completed(shown)
    if (outcome == null && !canWatch) {
        if (finished) androidx.compose.runtime.key(view, TransferPrivacyRuntime.lifecycleRevision) {
            SavedSelectionRecovery(key, true, true, readSelection) { _, _ -> }
        }
        return
    }

    if (outcome == LocalCompletionWatches.Outcome.WATCHING) {
        Text("Watching this download while its current engine session runs.",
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
                placement: LocalCompletionWatches.CollectionAction? = null,
                webhook: LocalCompletionWatches.WebhookAction? = null
            ) {
                if (pending) return
                pending = true
                blocked = false
                notice = null
                checkedConditions = null
                scope.launch {
                    try {
                        val (allowed, selection, checks) = withContext(Dispatchers.IO) {
                            val authorized = LocalCompletionNotices.allowed(context, rule?.onError)
                            val selection = if (authorized) readSelection() else null
                            val checks = if (checkOnly && selection != null && rule != null &&
                                LocalCompletionWatches.key(selection.status) == key && CompletionReview.from(selection) == enable)
                                rule.checks(readDeviceConditions(context), selection.status.wantedBytes) else emptyList()
                            Triple(authorized, selection, checks)
                        }
                        notice = when {
                            !allowed || TransferPrivacyPolicyStore.revision != privacyRevision ||
                                !LocalCompletionNotices.allowed(context, rule?.onError) -> {
                                review = null
                                blocked = LocalCompletionNotices.activityVisible(context)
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
                                checkedConditions = listOf(
                                    "Current check · ${selection.selectedFiles.size} reviewed files still selected"
                                ) + requireNotNull(rule).conditionReport(checks)
                                null
                            }
                            rule != null && LocalCompletionNotices.watches.watch(
                                selection.status, selection.selectedFiles, rule, placement, webhook) -> {
                                collection = ""
                                webhookMode = false
                                webhookAction = null
                                review = null
                                withContext(Dispatchers.IO) { LocalCompletionNotices.publishHistory(context) }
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
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(enabled = !pending, modifier = place,
                        onClick = {
                            onError = false
                            if (name == "Download error") name = LocalCompletionWatches.Rule.SUGGESTED_NAME
                            checkSelection(null)
                        }) { Text("Notify when selected files finish") }
                    OutlinedButton(enabled = !pending, modifier = place,
                        onClick = {
                            collection = ""
                            onError = true
                            name = "Download error"
                            offerHandoff = false
                            webhookMode = false
                            webhookAction = null
                            checkSelection(null)
                        }) { Text("Notify on download error") }
                }
                androidx.compose.runtime.key(view, TransferPrivacyRuntime.lifecycleRevision) {
                    SavedSelectionRecovery(key, false, !pending, readSelection) { preset, observation ->
                        collection = ""
                        onError = preset.onError
                        name = if (onError) "Download error" else LocalCompletionWatches.Rule.SUGGESTED_NAME
                        usePreset(preset)
                        notice = "Saved settings restored for review. No rule is active yet."
                        review = CompletionReview.from(observation)
                    }
                }
            } else {
                OutlinedTextField(value = name, onValueChange = {
                    if (it.length <= LocalCompletionWatches.Rule.MAX_NAME_LENGTH) name = it
                }, enabled = !pending, singleLine = true, label = { Text("Rule name") })
                Text(if (onError) "When this download reports a retryable engine error. No retry or external delivery."
                    else "When the selected files are verified complete on this device")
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
                }, enabled = !pending, singleLine = true, isError = batteryText.isNotEmpty() && battery == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text("Minimum battery percent") },
                    supportingText = { Text(if (batteryText.isEmpty() || battery != null) "Leave blank for any battery level." else "Enter 1 to 100.") })
                CompletionHoursField(hoursText, !pending) { hoursText = it }
                SelectionSizeFields(sizeText, upperText, !pending, { sizeText = it }, { upperText = it })
                if (selected) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LocalCompletionWatches.Rule.Match.entries.forEach { choice ->
                            FilterChip(selected = effectiveMatch == choice, onClick = { match = choice },
                                enabled = !pending, label = { Text(choice.label) },
                                modifier = Modifier.heightIn(min = 48.dp))
                        }
                    }
                    val timing = if (onError) "when the error occurs." else "when the files finish."
                    Text(when (effectiveMatch) {
                        LocalCompletionWatches.Rule.Match.ALL -> "Android must confirm every selected condition $timing"
                        LocalCompletionWatches.Rule.Match.ANY -> "Android must confirm at least one selected condition $timing"
                        LocalCompletionWatches.Rule.Match.NONE -> "Android must report every selected condition as unmet $timing"
                    })
                }
                Text("Then post one Android notification during this download session")
                val collectionName = collection.takeIf { it.length <= 256 }?.let(CollectionMembershipRules::cleanName)
                val validCollection = collection.isEmpty() || collectionName != null
                if (!onError && !offerHandoff && !webhookMode) {
                    OutlinedTextField(collection, { collection = it.take(257) },
                        enabled = !pending, isError = !validCollection, singleLine = true,
                        label = { Text("Also add to Collection (optional)") })
                    if (collection.isNotEmpty()) Text(if (collectionName == null) "Enter a valid Collection name."
                        else "After the notice, add this download to “$collectionName” on this device. No files move. Remove it later in Details.")
                }
                if (!onError && collection.isEmpty() && !webhookMode) FilterChip(selected = offerHandoff, onClick = { offerHandoff = !offerHandoff },
                    enabled = !pending, label = { Text("Offer delivery review") })
                if (!onError && collection.isEmpty() && !offerHandoff) FilterChip(selected = webhookMode,
                    onClick = { webhookMode = !webhookMode; webhookAction = null },
                    enabled = !pending, label = { Text("Send webhook after the notice") })
                if (webhookMode) androidx.compose.runtime.key(view, openReview) {
                    CompletionRuleWebhookFields(!pending, privacyRevision) { webhookAction = it }
                }
                if (offerHandoff) Text("After the notice, review the event and time in Automation history. Choose an app or an HTTPS webhook and confirm one send. Offers expire when Chunks restarts or history is cleared.")
                val label = name.trim()
                fun ruleWithName(ruleName: String) = LocalCompletionWatches.Rule(
                    ruleName, requireCharging, requireUnmetered, requireWifi, effectiveMatch, battery, offerHandoff, onError, size, upper, hours)
                if (collection.isEmpty() && !webhookMode) androidx.compose.runtime.key(view, openReview, onError) {
                    LocalCompletionTemplatePicker(!pending,
                        if (valid) ruleWithName(LocalCompletionWatches.Rule.SUGGESTED_NAME) else null,
                        onError = onError,
                        selection = remember(key, openReview) {
                            LocalCompletionTemplates.Selection(key, openReview.wantedBytes, openReview.selectedFiles)
                        }
                    ) { preset ->
                        usePreset(preset)
                        notice = "Template applied to this preview. No notice was scheduled."
                    }
                }
                OutlinedButton(enabled = !pending && valid, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                    checkSelection(openReview, ruleWithName(LocalCompletionWatches.Rule.SUGGESTED_NAME), checkOnly = true)
                }) { Text("Check current rule conditions") }
                checkedConditions?.let { lines ->
                    val clipboard = rememberInformationClipboard(lines, sensitive = true) {
                        latestWatchable && latestView === view && checkedConditions === lines &&
                            TransferPrivacyPolicyStore.revision == privacyRevision
                    }
                    SelectableInformation(clipboard) { Text(lines.joinToString("\n"), style = MaterialTheme.typography.bodySmall) }
                }
                ResponsiveActionGroup(maxColumns = 2) { place ->
                    OutlinedButton(enabled = !pending && valid && validCollection && LocalCompletionWatches.Rule.validName(label) &&
                        (!webhookMode || webhookAction != null),
                        modifier = place,
                        onClick = {
                            checkSelection(openReview, ruleWithName(label), placement = collectionName?.let {
                                LocalCompletionWatches.CollectionAction(it, privacyRevision)
                            }, webhook = webhookAction.takeIf { webhookMode })
                        }) {
                        Text(if (onError) "Enable error rule" else "Enable completion rule")
                    }
                    OutlinedButton(enabled = !pending, modifier = place,
                        onClick = {
                            review = null
                            collection = ""
                            offerHandoff = false
                            webhookMode = false
                            webhookAction = null
                            name = LocalCompletionWatches.Rule.SUGGESTED_NAME
                            requireCharging = false
                            requireUnmetered = false
                            requireWifi = false
                            sizeText = ""
                            hoursText = ""
                            upperText = ""
                            batteryText = ""
                            match = LocalCompletionWatches.Rule.Match.ALL
                            notice = null
                        }) { Text("Close rule preview") }
                }
            }
        }
    }
    notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (blocked && canWatch && outcome != LocalCompletionWatches.Outcome.WATCHING) {
        val host = LocalContext.current
        OutlinedButton(modifier = Modifier.heightIn(min = 48.dp), onClick = {
            val channel = runCatching {
                val manager = host.getSystemService(NotificationManager::class.java)
                LocalNoticeChannel.of(onError).takeIf { manager.areNotificationsEnabled() && !LocalNoticeChannel.canPost(manager, it) }?.id
            }.getOrNull()
            notice = openNotificationSettings(host, channel) ?: "Review this download again after checking Android settings."
        }) { Text("Open completion notification settings") }
    }
}

internal val LocalCompletionWatches.Outcome.description get() = when (this) {
    LocalCompletionWatches.Outcome.COLLECTION_UNCONFIRMED -> "Notice submitted. Collection membership unconfirmed. Check Details before making changes."
    LocalCompletionWatches.Outcome.COLLECTION_CONFIRMED -> "Notice submitted. Collection membership verified."
    LocalCompletionWatches.Outcome.COLLECTION_SKIPPED -> "Notice submitted. Collection change skipped."
    LocalCompletionWatches.Outcome.FAILURE_UNVERIFIED -> "The engine error could not be confirmed."
    LocalCompletionWatches.Outcome.FAILURE_DELIVERED -> "Download error notice submitted to Android."
    LocalCompletionWatches.Outcome.FAILURE_DELIVERY_BLOCKED -> "The download error notice could not be posted."
    LocalCompletionWatches.Outcome.FAILURE_CONDITION_UNMET -> "Engine error confirmed. Device conditions were unmet or unavailable."
    LocalCompletionWatches.Outcome.FINISHED_WITHOUT_FAILURE -> "The download finished without a watched error."
    LocalCompletionWatches.Outcome.WATCHING -> "Waiting for the selected files to finish."
    LocalCompletionWatches.Outcome.HANDOFF_REVOKED -> "Notice submitted. App handoff revoked."
    LocalCompletionWatches.Outcome.HANDOFF_UNCERTAIN -> "Notice submitted. App handoff uncertain. No retry."
    LocalCompletionWatches.Outcome.HANDOFF_SUBMITTED -> "Notice and app handoff submitted to Android. Receipt by the app is unconfirmed."
    LocalCompletionWatches.Outcome.HANDOFF_BLOCKED -> "Notice submitted. App handoff was blocked before submission."
    LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN -> "Webhook delivery uncertain. No retry."
    LocalCompletionWatches.Outcome.WEBHOOK_ACKNOWLEDGED -> "Webhook acknowledged over HTTPS. Receiver action is unverified."
    LocalCompletionWatches.Outcome.WEBHOOK_UNACKNOWLEDGED -> "Webhook returned without acknowledging delivery. No retry."
    LocalCompletionWatches.Outcome.WEBHOOK_BLOCKED -> "Webhook stopped before submission."
    LocalCompletionWatches.Outcome.WEBHOOK_REVOKED -> "Webhook offer revoked."
    LocalCompletionWatches.Outcome.DELIVERED -> "Completion notice submitted to Android."
    LocalCompletionWatches.Outcome.DELIVERY_BLOCKED -> "Download finished. The completion notice could not be posted."
    LocalCompletionWatches.Outcome.CONDITION_UNMET -> "Download finished. The selected device condition group was unmet or unavailable."
    LocalCompletionWatches.Outcome.FILES_CHANGED -> "The selected files changed. Review the download before watching again."
    LocalCompletionWatches.Outcome.FILES_UNVERIFIED -> "The current file selection could not be verified."
    LocalCompletionWatches.Outcome.STOPPED -> "The download stopped before completing."
    LocalCompletionWatches.Outcome.TARGET_LOST -> "The watched download is no longer in this engine session."
    LocalCompletionWatches.Outcome.CANCELLED -> "The download rule was turned off."
}
