package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.github.gamesbyian.chunks.l10n.tr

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
        } catch (failure: Exception) {
            BackgroundFaults.note(context, BackgroundFaults.Step.LOCAL_NOTICES, failure)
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
            AppNoticeChannel.canPostLocalEvent(manager, error?.let(AppNoticeChannel::localEvent))
    } catch (_: RuntimeException) {
        false
    }

    fun activityVisible(context: Context): Boolean = try {
        TransferPrivacyPolicyStore(context).mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER
    } catch (_: RuntimeException) {
        false
    }

    /** Its own notice, so it neither replaces nor is replaced by a chosen download's. Unread counts add up. */
    private fun postEvery(context: Context, notices: StandingDownloadRule, added: Int, current: () -> Boolean): Boolean {
        val error = notices === StandingErrorNotices
        if (!allowed(context, error)) return false
        return try {
            val manager = context.getSystemService(NotificationManager::class.java)
            val unread = manager.activeNotifications.firstOrNull { it.id == notices.noticeId }
                ?.notification?.extras?.getInt(EVERY_COUNT, 0) ?: 0
            val count = unread + added
            val notification = Notification.Builder(context, AppNoticeChannel.localEvent(error).id)
                .setContentTitle(if (error) tr("local_completion_notices.chunks_transfer_errors", "Chunks transfer errors") else tr("local_completion_notices.chunks_downloads_finished",
                    "Chunks downloads finished"))
                .setContentText(if (error) {
                    if (count == 1) tr("local_completion_notices.1_transfer_on_this_device_reported_an",
                        "1 transfer on this device reported an error.") else tr("local_completion_notices.transfer_errors_on_this_device",
                        "{count} transfer errors on this device.",
                        count)
                } else if (count == 1) tr("local_completion_notices.1_download_finished_on_this_device",
                    "1 download finished on this device.") else tr("local_completion_notices.downloads_finished_on_this_device",
                    "{count} downloads finished on this device.",
                    count))
                .addExtras(android.os.Bundle().apply { putInt(EVERY_COUNT, count) })
                .setSmallIcon(if (error) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setContentIntent(PendingIntent.getActivity(context, 0,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .setAutoCancel(true).build()
            postCurrent(context, manager, notices.noticeId, notification, current)
        } catch (_: RuntimeException) { false }
    }

    private fun postCurrent(
        context: Context, manager: NotificationManager, id: Int, notification: Notification, current: () -> Boolean
    ): Boolean {
        var submitted = false
        TransferPrivacyPolicyStore(context).postIfLocalVisible {
            if (current()) {
                manager.notify(id, notification)
                submitted = true
            }
        }
        return submitted
    }

    fun observe(
        context: Context,
        rows: List<LocalTransferStatus>,
        readFailure: (LocalCompletionWatches.Key) -> LocalCompletionObservation? = { null },
        engineCurrent: () -> Boolean = { true },
        readCompletion: (LocalCompletionWatches.Key) -> LocalCompletionObservation?
    ) {
        fun post(count: Int, failure: Boolean, files: Boolean = false): Boolean {
            if (!engineCurrent() || !allowed(context, failure)) return false
            return try {
                val open = PendingIntent.getActivity(context, 0,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                val notification = Notification.Builder(context, AppNoticeChannel.localEvent(failure).id)
                        .setContentTitle(if (files) tr("local_completion_notices.chunks_file_milestone", "Chunks file milestone") else if (failure) tr("local_completion_notices.chunks_download_error",
                            "Chunks download error") else tr("local_completion_notices.chunks_download_finished",
                            "Chunks download finished"))
                        .setContentText(if (files) tr("local_completion_notices.the_selected_file_count_reached_its_verification",
                            "The selected file count reached its verification target.") else if (failure) {
                            if (count == 1) tr("local_completion_notices.a_watched_download_reported_an_engine_error",
                                "A watched download reported an engine error.")
                            else tr("local_completion_notices.watched_downloads_reported_engine_errors",
                                "{count} watched downloads reported engine errors.",
                                count)
                        } else if (count == 1) tr("local_completion_notices.the_selected_files_finished_downloading",
                            "The selected files finished downloading.")
                            else tr("local_completion_notices.watched_downloads_finished", "{count} watched downloads finished.", count))
                        .setSmallIcon(if (failure) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
                        .setVisibility(Notification.VISIBILITY_SECRET)
                        .setContentIntent(open).setAutoCancel(true).build()
                val id = if (files) FILE_NOTICE_ID else if (failure) ERROR_NOTICE_ID else NOTICE_ID
                postCurrent(context, context.getSystemService(NotificationManager::class.java), id, notification, engineCurrent)
            } catch (_: RuntimeException) { false }
        }
        try {
            val now = android.os.SystemClock.elapsedRealtime()
            val partial = now >= nextPartialCheck
            if (partial) nextPartialCheck = now + 15_000L
            DurableDownloadNotices.observe(context, rows, engineCurrent, readCompletion, readFailure,
                watches::offerPostedCompletion, samplePartial = partial, postFiles = { post(1, false, true) }) { count, error -> post(count, error) }
        } catch (failure: Exception) {
            BackgroundFaults.note(context, BackgroundFaults.Step.LOCAL_NOTICES, failure)
            // A failed read cannot consume a waiting event. A claimed event never dispatches twice.
        }
        try { StandingDownloadNotices.observe(context, rows, engineCurrent, readCompletion) { postEvery(context, StandingDownloadNotices, it, engineCurrent) } }
        catch (failure: Exception) { BackgroundFaults.note(context, BackgroundFaults.Step.LOCAL_NOTICES, failure) /* As above. This rule cannot hold back the others. */ }
        try { StandingErrorNotices.observe(context, rows, engineCurrent, readFailure) { postEvery(context, StandingErrorNotices, it, engineCurrent) } }
        catch (failure: Exception) { BackgroundFaults.note(context, BackgroundFaults.Step.LOCAL_NOTICES, failure) /* As above. */ }
        val placements = mutableListOf<LocalCompletionWatches.Placement>()
        val webhooks = mutableListOf<LocalCompletionWatches.WebhookDelivery>()
        watches.observe(rows, readCompletion, queuePlacement = { placements.add(it) }, queueWebhook = { webhooks.add(it) },
            readConditions = { DeviceTransferConditions.read(context) },
            readFailure = readFailure, deliverFailure = { post(it, true) }) { post(it, false) }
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
                    val byHash by lazy(LazyThreadSafetyMode.NONE) { rows.associateBy { it.infoHash } }
                    CompletionHandoff.runner(context).tickDevice({ rows.map {
                        CompletionHandoff.Runner.DeviceTransfer(it.infoHash, LocalCompletionWatches.completed(it), LocalCompletionWatches.canWatch(it), it.wantedBytes,
                            LocalCompletionWatches.nativeFailure(it), it.name, localTransferKey(it)?.storedIdentity() ?: it.infoHash)
                    } }, { engineCurrent() && activityVisible(context) }, failed = { row ->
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
                } catch (failure: Exception) {
                    BackgroundFaults.note(context, BackgroundFaults.Step.LOCAL_NOTICES, failure)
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
