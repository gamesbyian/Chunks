package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.Executors
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.LocalServicePrivacyPolicy
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus

/**
 * Keeps the in-process local engine alive while the user has transfers running,
 * shown as an ongoing notification with a Stop all action. It never starts a
 * transfer itself, stops when nothing is running, and on Android's dataSync
 * time limit (Android 15+) requests a pause and ends its foreground lifetime
 * within a bounded deadline, reporting any unconfirmed native outcome.
 * This is not a promise of unlimited background seeding.
 */
class LocalEngineService : Service() {
    companion object {
        const val CHANNEL_ID = "local-engine"
        const val NOTIFICATION_ID = 4101
        const val ACTION_STOP_ALL = "io.github.gamesbyian.chunks.action.STOP_LOCAL_TRANSFERS"
        private const val TICK_MS = 2_000L
        private const val CONDITIONS_NOTICE_ID = 4107
        private const val WATCHDOG_NOTICE_ID = 4108
        // A lease is renewed only after a successful active inventory. A stalled poll expires it.
        internal class ActiveLease(private val engine: LocalTorrentEngine) {
            @Volatile var deadline = 0L
            fun current() = activeLease === this && LocalEngineHolder.current() === engine &&
                android.os.SystemClock.elapsedRealtime() < deadline
        }
        @Volatile internal var activeLease: ActiveLease? = null
            private set
        private val conditionsPauses = LocalConditionPauses()

        fun start(context: Context) {
            context.startForegroundService(Intent(context, LocalEngineService::class.java))
        }

        /** Immediately remove any old unredacted/status-action notification
         * on enabling privacy, rather than waiting for the next poll tick. */
        fun redactActiveNotification(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: return
            val active = try {
                manager.activeNotifications.any { it.id == NOTIFICATION_ID }
            } catch (_: Exception) { false }
            if (!active) return
            val open = PendingIntent.getActivity(context, 0,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            try {
                manager.notify(NOTIFICATION_ID, Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("Chunks on this device")
                    .setContentText("Transfer activity hidden by Chunks privacy lock.")
                    .setVisibility(Notification.VISIBILITY_SECRET)
                    .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
                    .build())
            } catch (_: RuntimeException) {
                // The policy remains enabled; future service ticks also redact.
                // Never let an OEM notification failure reopen transfer content.
            }
        }

        /**
         * Pause every running transfer and persist state. Safe to call without
         * the service. Reports how many pauses a readback confirmed.
         */
        internal fun pauseAll(
            requestedEngine: LocalTorrentEngine?,
            timedOut: Boolean = false
        ): LocalServiceTimeoutNotice.PauseSummary {
            // Android gives a time-limited dataSync service only a short grace
            // period to stop after onTimeout. Spend at most one SHARED
            // readback budget across all transfers, but still issue every Stop.
            val timeoutBudget = if (timedOut) LocalServicePauseBudget() else null
            val engine = requestedEngine?.takeIf { it === LocalEngineHolder.current() }
                // A missing or inaccessible engine is not evidence that zero
                // torrents were running. Preserve uncertainty in the timeout
                // notice rather than promising an empty, successfully stopped
                // local when the process/engine could not be inspected.
                ?: return LocalServiceTimeoutNotice.PauseSummary(listed = null, confirmed = 0)
            val inventory = try { engine.serviceStopInventory() }
                catch (_: Exception) { return LocalServiceTimeoutNotice.PauseSummary(listed = null, confirmed = 0) }
            return stopObserved(engine, inventory, timeoutBudget)
        }

        internal fun stopObserved(engine: LocalTorrentEngine, inventory: List<LocalTransferStatus?>,
                                  timeoutBudget: LocalServicePauseBudget?): LocalServiceTimeoutNotice.PauseSummary {
            val active = inventory.filterNotNull().filter { !it.stopped }
            val confirmedStops = ArrayList<LocalTransferStatus>()
            for (transfer in active) {
                try {
                    val waitMs = timeoutBudget?.nextReadbackTimeoutMs() ?: 2_000L
                    // Stop is session-wide. Metadata may finish on this registration during the
                    // pass, but a new registration at its locator must never inherit the command.
                    val result = TransferActionLog.by(TransferActionOrigin.SERVICE) { engine.pauseIfMatching(transfer, waitMs) { true } }
                    val stopped = result.status
                    if (result.outcome == LocalCommandOutcome.VERIFIED && stopped != null && stopped.stopped &&
                        stopped.nativeReviewToken == transfer.nativeReviewToken)
                        confirmedStops += stopped
                } catch (_: Exception) {
                    // An uncertain outcome must be observed afresh, not retried.
                }
            }
            if (timeoutBudget == null) {
                val budget = io.github.gamesbyian.chunks.model.LocalStoppedCheckpointBudget()
                for (row in confirmedStops) {
                    budget.confirm(row.infoHash) { _, remaining -> engine.saveReviewedStop(row, remaining) }
                }
            }
            // Best effort for unknown Stop outcomes and unrelated jobs, too.
            // A bulk save does not certify an exact post-Stop generation.
            try {
                engine.saveResumeData(timeoutMs = 1_000L)
            } catch (_: Exception) { }
            val count = active.size.takeUnless { inventory.contains(null) }
            return LocalServiceTimeoutNotice.PauseSummary(count, confirmedStops.size)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    // Native status observation and user/OS stop commands MUST use independent
    // lanes. Otherwise a hung status() call strands Stop all and FGS timeout
    // handling behind the very read that is failing.
    private val workLanes = LocalServiceWorkLanes(
        pollExecutor = Executors.newSingleThreadExecutor(),
        controlExecutor = Executors.newSingleThreadExecutor()
    )
    // Tick runs on the main thread; a stalled read is never retried, and one
    // warning is shown until the next genuinely admitted observation.
    private val stallNotice = LocalServiceStallNotice()
    @Volatile private var stopping = false
    private var finished = false
    private val requests = LocalServiceStartGate.Requests()
    private val timeoutStop = LocalServiceTimeoutStop(
        postDelayed = { runnable, delay -> handler.postDelayed(runnable, delay) },
        removeCallbacks = handler::removeCallbacks,
        onFinished = { summary ->
            // Satisfy Android's stop deadline before preparing a notice, which
            // may need to read persisted privacy settings. Unknown is never a
            // claim that native transfers actually stopped.
            finish()
            postTimeoutNotice(summary)
        }
    )
    private val tick = object : Runnable {
        override fun run() {
            if (stopping) return
            // A single admitted poll prevents a backlog of stale native reads.
            // A blocked poll never occupies the separate stop-command lane.
            val generation = requests.generation
            if (workLanes.submitPoll { refresh(generation) }) stallNotice.newPollAdmitted()
            if (stallNotice.shouldWarn(workLanes.inFlightPollMillis())) {
                getSystemService(NotificationManager::class.java).notify(
                    NOTIFICATION_ID,
                    notification("Status check delayed; transfer activity unverified")
                )
            }
            if (!stopping) handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Downloads on this device", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Chunks is downloading or sharing on this device"
            })
        LocalNoticeChannel.ensure(manager)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The Android 15+ dataSync timeout is a terminal lifetime transition.
        // A second onStartCommand can arrive between onTimeout and finish:
        // attempting startForeground again could re-promote an exhausted
        // service. The existing timeout watchdog still owns stopSelf/notice.
        when (LocalServiceStartGate.decide(
            finished = finished, timedOut = timeoutStop.requested
        )) {
            LocalServiceStartGate.Decision.RETIRE_FINISHED -> {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            LocalServiceStartGate.Decision.IGNORE_WHILE_TIMING_OUT ->
                return START_NOT_STICKY
            LocalServiceStartGate.Decision.PROMOTE -> Unit
        }
        // Must be called promptly for every admitted startForegroundService request.
        startForeground(NOTIFICATION_ID, notification("Checking transfers…"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (intent?.action == ACTION_STOP_ALL) {
            // A forged/replayed PendingIntent cannot bypass a locally enabled
            // privacy gate. Android's mandatory onTimeout is intentionally
            // separate and must still be allowed to stop the engine.
            if (!LocalServicePrivacyPolicy.allowUserStopCommand(privacyMode())) {
                handler.removeCallbacks(tick)
                handler.post(tick)
                return START_NOT_STICKY
            }
            val stop = requests.stop() ?: return START_NOT_STICKY
            activeLease = null
            stopping = true
            LocalDownloadsCopyRuns.stopAll()
            io.github.gamesbyian.chunks.create.RemoteCreateSeedRuns.stopUpload()
            requestStopAll(stop)
            return START_NOT_STICKY
        }
        requests.started()
        // A queued user Stop owns its native pass. Its callback schedules a fresh
        // observation if this foreground request arrived before it settled.
        if (!stopping) {
            handler.removeCallbacks(tick)
            handler.post(tick)
        }
        // Not sticky: after process death transfers are restored stopped, never auto-restarted.
        return START_NOT_STICKY
    }

    /** Android 15+ dataSync limit reached: stop honestly instead of being killed. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        activeLease = null
        stopping = true
        LocalDownloadsCopyRuns.stopAll()
        io.github.gamesbyian.chunks.create.RemoteCreateSeedRuns.stopUpload()
        // Schedule on the main Handler BEFORE queuing native work. The shared
        // readback budget cannot bound JNI, engine locks, or a queued Stop.
        if (timeoutStop.begin()) requestStopAll(null)
    }

    /**
     * Do not enqueue a user Stop all or Android timeout behind native polling.
     * A separate worker removes that executor-order dependency; it cannot
     * guarantee JNI itself will return or bypass libtorrent's internal locks.
     */
    private fun requestStopAll(userStop: Long?) {
        val requestedEngine = LocalEngineHolder.current()
        fun settled(summary: LocalServiceTimeoutNotice.PauseSummary) {
            if (userStop == null) {
                timeoutStop.complete(summary)
                return
            }
            if (finished || timeoutStop.requested) return
            when (requests.settle(userStop)) {
                LocalServiceStartGate.Requests.Settlement.FINISH -> finish()
                LocalServiceStartGate.Requests.Settlement.SUPERSEDED -> Unit
                LocalServiceStartGate.Requests.Settlement.POLL_AGAIN -> {
                    stopping = false
                    handler.removeCallbacks(tick)
                    handler.post(tick)
                }
            }
        }
        if (!workLanes.submitControl {
                var summary = LocalServiceTimeoutNotice.PauseSummary(listed = null, confirmed = 0)
                try {
                    summary = pauseAll(requestedEngine, timedOut = userStop == null)
                } finally {
                    handler.post { settled(summary) }
                }
            }) {
            settled(LocalServiceTimeoutNotice.PauseSummary(listed = null, confirmed = 0))
        }
    }

    private val storageLimits = LocalStorageLimits.Survey()
    private val peerBlocks by lazy { LocalPeerBlockStore(this) }

    private fun refresh(generation: Long) {
        if (stopping) return
        val speedConfirmed = try { LocalEngineHolder.refreshSpeedCalendar(this) }
        catch (_: Exception) { false }
        // A failed inventory read does not prove that all transfers stopped.
        // Shutting down the foreground service on a transient engine exception
        // could interrupt an active download without warning.
        val liveEngine = LocalEngineHolder.current()
        fun observationCurrent() = !stopping && liveEngine === LocalEngineHolder.current()
        val observed = try {
            liveEngine?.baseInventory().orEmpty()
        } catch (_: Exception) { null }
        // Finish in Order advances on this same single poll lane, throttled
        // per transfer; it never starts an engine or blocks the stop lane.
        if (observed != null && observationCurrent()) {
            LocalCompletionNotices.observe(this, observed,
                readFailure = { liveEngine?.observeDownloadFailure(it.hash, it.generation) },
                engineCurrent = ::observationCurrent) { key ->
                liveEngine?.observeCompletion(key.hash, key.generation)
            }
            liveEngine?.takeIf { observationCurrent() }?.let { engine ->
                LocalArchiveAutomaticRunner.observe(this, engine, observed, ::observationCurrent)
                try { LocalFolderDeliveryRunner.observe(this, engine, observed, ::observationCurrent) } catch (_: Exception) {}
                try { TransferActionLog.by(TransferActionOrigin.ORDER) { FinishInOrderController.tick(this, engine, observed) } }
                catch (_: Exception) {}
            }
            // Smart Seeding: snapshots for transfers added after it was first
            // enabled; verified caps and pauses only, never removal.
            try { liveEngine?.takeIf { observationCurrent() }?.let { TransferActionLog.by(TransferActionOrigin.SEEDING) {
                // The native service poll is a synchronous executor. The shared policy port also serves
                // coroutine-owned remote clients, so bridge only at this local executor boundary.
                kotlinx.coroutines.runBlocking { io.github.gamesbyian.chunks.seeding.LocalSeeding.tick(this@LocalEngineService, it) } } } }
            catch (_: Exception) {}
            // Low-storage hold (opt-in): one journaled Pause per incomplete download, never a resume.
            try {
                liveEngine?.takeIf { observationCurrent() }?.let { engine ->
                    val store = LocalSpaceGuardStore(this)
                    val limits = storageLimits.read(this, engine, store.read(), observed)
                    val held = TransferActionLog.by(TransferActionOrigin.STORAGE) { LocalSpaceGuard.tick(store, LocalSpaceGuard.Port { reviewed ->
                        engine.pauseIfMatching(reviewed, readbackTimeoutMs = 2_000L) { latest ->
                            !stopping && LocalEngineHolder.current() === engine && LocalSpaceGuard.mayPause(store, latest,
                                overLimit = { storageLimits.over(this, it) })
                        }.outcome
                    }, observed, limits) }
                    if (held.newlyHeld > 0) postSpaceHoldNotice(held)
                }
            } catch (_: Exception) {}
            // F04.11: drop expired exact-address blocks from the engine's filter; nothing is added here.
            try { liveEngine?.takeIf { observationCurrent() }?.let { LocalPeerBlocks.refresh(it, peerBlocks, System.currentTimeMillis()) } }
            catch (_: Exception) {}
            if (liveEngine != null && observationCurrent()) try { LocalRollingBudget.tick(this, observed, System.currentTimeMillis()) }
            catch (_: Exception) { /* An unavailable warning never prevents monthly enforcement. */ }
            // Monthly data limit (opt-in): counted from payload counters; one journaled Pause, never a resume.
            try {
                liveEngine?.takeIf { observationCurrent() }?.let { engine ->
                    val store = LocalDataBudgetStore(this)
                    val result = TransferActionLog.by(TransferActionOrigin.DATA_LIMIT) { LocalDataBudget.tick(store, LocalDataBudget.Port { reviewed ->
                        engine.pauseIfMatching(reviewed, readbackTimeoutMs = 2_000L) { latest ->
                            !stopping && LocalEngineHolder.current() === engine &&
                                LocalDataBudget.mayPause(store, latest, System.currentTimeMillis(), LocalDataBudget.metered(this))
                        }.outcome
                    }, observed, System.currentTimeMillis(), LocalDataBudget.metered(this)) }
                    if (result.newlyHeld > 0) postDataLimitNotice(result)
                }
            } catch (_: Exception) {}
        }
        if (observed != null && liveEngine != null && observationCurrent()) try {
            val outcome = conditionsPauses.observe(
                observed = observed,
                mayRun = { if (stopping) null else localConditionsPermitActivity(this) },
                fresh = liveEngine::status,
                pause = { current ->
                    runCatching {
                        TransferActionLog.by(TransferActionOrigin.CONDITIONS) {
                            liveEngine.pauseIfMatching(current, readbackTimeoutMs = 500L) { latest ->
                                latest.canPauseForConditions() && observationCurrent() && localConditionsPermitActivity(this) == false
                            }.outcome
                        }
                    }.getOrDefault(LocalCommandOutcome.UNCERTAIN)
                }
            )
            if (outcome.confirmed > 0 || outcome.uncertain > 0) postConditionsNotice(outcome)
        } catch (_: Exception) {}
        if (observationCurrent()) {
            LocalStallRecovery.session.poll(liveEngine, observed, android.os.SystemClock.elapsedRealtime()) {
                speedConfirmed && observationCurrent() && !LocalMutationFence.revision.blocksMutations() &&
                    LocalWatchdog.validated(this) && localConditionsPermitActivity(this) == true
            }
        }
        // F12.11 (opt-in per transfer): an ordinary, journaled Start after a verified engine or disk error.
        var retriesWaiting = 0
        var inventoryForService = observed
        if (observed != null && speedConfirmed && observationCurrent()) try {
            liveEngine?.let { engine ->
                val result = LocalWatchdog.tick(LocalWatchdogStore(this), LocalWatchdog.Port { reviewed, networkPermits ->
                    TransferActionLog.by(TransferActionOrigin.RETRY) { engine.resumeAfterWatchdogError(reviewed, readbackTimeoutMs = 2_000L) {
                        !stopping && LocalEngineHolder.current() === engine && LocalWatchdog.online(this) &&
                            localConditionsPermitActivity(this) == true && networkPermits()
                    } }?.outcome
                }, observed, System.currentTimeMillis(),
                    LocalWatchdog.online(this) && localConditionsPermitActivity(this) == true) {
                    LocalWatchdog.unmetered(this)
                }
                retriesWaiting = result.waiting
                if (result.started > 0) {
                    // The pre-retry inventory showed the target stopped. Use a new read to decide service lifetime.
                    inventoryForService = runCatching { engine.takeIf { observationCurrent() }?.baseInventory() }.getOrNull()
                }
                if (result.endedWithNotice > 0) postWatchdogNotice()
            }
        } catch (_: Exception) {}
        val poll = LocalServicePoll.classify(inventoryForService, retriesWaiting,
            LocalFolderDeliveryRunner.pending(this, inventoryForService.orEmpty()))
        // Earlier policy actions may have paused the last running job. Never renew from
        // their input inventory or from the time a delayed main-thread callback arrives.
        val deadline = android.os.SystemClock.elapsedRealtime() + 3 * TICK_MS
        val stillActive = poll is LocalServicePoll.Active && !stopping && try {
            liveEngine?.hasRunningOrQueuedTransfers() == true
        } catch (_: Exception) { false }
        handler.post {
            if (stopping || generation != requests.generation || liveEngine !== LocalEngineHolder.current()) return@post
            if (stillActive && liveEngine != null && android.os.SystemClock.elapsedRealtime() < deadline) {
                val lease = activeLease?.takeIf { it.current() } ?: ActiveLease(liveEngine)
                lease.deadline = deadline
                activeLease = lease
            } else activeLease = null
            when (poll) {
                LocalServicePoll.Idle -> {
                    stopping = true
                    finish()
                }
                is LocalServicePoll.Waiting -> getSystemService(NotificationManager::class.java).notify(
                    NOTIFICATION_ID, notification("Waiting to retry " + poll.count +
                        (if (poll.count == 1) " transfer" else " transfers") + " after an error"))
                LocalServicePoll.Delivering -> getSystemService(NotificationManager::class.java).notify(
                    NOTIFICATION_ID, notification("Delivering finished files"))
                LocalServicePoll.Unavailable ->
                    getSystemService(NotificationManager::class.java).notify(
                        NOTIFICATION_ID, notification("Transfer status unavailable; checking again")
                    )
                is LocalServicePoll.Active -> {
                    val text = poll.count.toString() +
                        (if (poll.count == 1) " transfer" else " transfers") +
                        " running · " + poll.averagePercent + "% average"
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
                }
            }
        }
    }

    private fun finish() {
        if (finished) return
        finished = true
        timeoutStop.abandon()
        handler.removeCallbacks(tick)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        activeLease = null
        stopping = true
        finished = true
        timeoutStop.abandon()
        handler.removeCallbacks(tick)
        // Resume persistence must likewise be independent of a stuck poll.
        val retiring = LocalEngineHolder.current()
        workLanes.submitControl {
            try { retiring?.takeIf { it === LocalEngineHolder.current() }?.saveResumeData() } catch (_: Exception) { }
        }
        workLanes.shutdown()
        super.onDestroy()
    }

    /** A dismissible notice that outlives the ongoing notification removed by finish(). */
    private fun postTimeoutNotice(summary: LocalServiceTimeoutNotice.PauseSummary) {
        val policy = privacyMode()
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = LocalServiceTimeoutNotice.text(summary, policy)
        try {
            getSystemService(NotificationManager::class.java).notify(LocalServiceTimeoutNotice.NOTIFICATION_ID,
                Notification.Builder(this, LocalNoticeChannel.PROBLEMS.id)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(LocalServiceTimeoutNotice.TITLE)
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setVisibility(if (policy == TransferLockMode.NEVER)
                        Notification.VISIBILITY_PRIVATE else Notification.VISIBILITY_SECRET)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build())
        } catch (_: RuntimeException) {
            // Transfers are already paused; a notification failure must not undo that.
        }
    }

    /** Counts and sizes only: no transfer names, whatever the privacy mode. */
    private fun postSpaceHoldNotice(result: LocalSpaceGuard.TickResult) {
        val text = LocalSpaceGuardText.notice(result.newlyHeld, result.freeBytes, result.limitHeld)
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        try {
            getSystemService(NotificationManager::class.java).notify(LocalSpaceGuardText.NOTIFICATION_ID,
                Notification.Builder(this, LocalNoticeChannel.PROBLEMS.id)
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle(LocalSpaceGuardText.TITLE)
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build())
        } catch (_: RuntimeException) {
            // The hold itself is already recorded and shown in Options.
        }
    }

    private fun postDataLimitNotice(result: LocalDataBudget.TickResult) {
        val text = LocalDataBudgetText.notice(result.newlyHeld, result.usage?.usedBytes, result.limitBytes)
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        try {
            getSystemService(NotificationManager::class.java).notify(LocalDataBudgetText.NOTIFICATION_ID,
                Notification.Builder(this, LocalNoticeChannel.PROBLEMS.id)
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle(LocalDataBudgetText.TITLE)
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build())
        } catch (_: RuntimeException) {
            // The hold itself is already recorded and shown in Options.
        }
    }

    private fun postConditionsNotice(outcome: LocalConditionPauses.Receipt) {
        val mode = privacyMode()
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = when {
            mode != TransferLockMode.NEVER -> "Unlock Chunks to see transfer activity."
            outcome.uncertain > 0 -> "A pause could not be confirmed. Check Transfers on this device."
            else -> "Transfer conditions paused activity. Check Transfers to resume when ready."
        }
        getSystemService(NotificationManager::class.java).notify(CONDITIONS_NOTICE_ID,
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("Local transfer conditions")
                .setContentText(text)
                .setVisibility(if (mode == TransferLockMode.NEVER) Notification.VISIBILITY_PRIVATE else Notification.VISIBILITY_SECRET)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .build())
    }

    private fun postWatchdogNotice() {
        val manager = getSystemService(NotificationManager::class.java)
        if (stopping || privacyMode() != TransferLockMode.NEVER || !manager.areNotificationsEnabled() ||
            !LocalNoticeChannel.open(manager, LocalNoticeChannel.PROBLEMS)) return
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(WATCHDOG_NOTICE_ID, Notification.Builder(this, LocalNoticeChannel.PROBLEMS.id)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Chunks stopped retrying")
            .setContentText("Open Transfers on this device for the reason.")
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build())
    }

    private fun privacyMode(): TransferLockMode = try {
        TransferPrivacyPolicyStore(this).mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
    } catch (_: Exception) {
        // An unreadable persisted policy must never be a user-action bypass.
        TransferLockMode.ONCE_PER_PROCESS
    }

    private fun notification(text: String): Notification {
        val policy = privacyMode()
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Chunks on this device")
            .setContentText(LocalServicePrivacyPolicy.notificationText(policy, text))
            .setVisibility(if (policy == TransferLockMode.NEVER)
                Notification.VISIBILITY_PRIVATE else Notification.VISIBILITY_SECRET)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        // API 31+ only. minSdk is 29: calling it on Android 10/11 throws
        // NoSuchMethodError and takes the download service down with it.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (LocalServicePrivacyPolicy.allowStopAllNotificationAction(policy)) {
            val stopAll = PendingIntent.getForegroundService(this, 1,
                Intent(this, LocalEngineService::class.java).setAction(ACTION_STOP_ALL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(Notification.Action.Builder(null, "Stop all", stopAll).build())
        }
        return builder.build()
    }
}
