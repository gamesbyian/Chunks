package io.github.gamesbyian.chunks

import android.app.Notification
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
import io.github.gamesbyian.chunks.l10n.tr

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

        private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        /** Immediately remove any old unredacted/status-action notification
         * on enabling privacy, rather than waiting for the next poll tick. */
        fun redactActiveNotification(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: return
            val active = try {
                manager.activeNotifications.any { it.id == NOTIFICATION_ID }
            } catch (_: Exception) { false }
            if (!active) return
            try {
                val hidden = LocalServicePrivacyPolicy.notificationText(TransferLockMode.ONCE_PER_PROCESS, "")
                manager.notify(NOTIFICATION_ID, statusNotification(context, hidden, openAppIntent(context), null))
            } catch (_: RuntimeException) {
                // The policy remains enabled; future service ticks also redact.
                // Never let an OEM notification failure reopen transfer content.
            }
        }

        private fun statusNotification(
            context: Context, text: String, openApp: PendingIntent, stopAll: PendingIntent?
        ): Notification {
            val builder = Notification.Builder(context, AppNoticeChannel.STATUS.id)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(tr("local_engine_service.chunks_on_this_device", "Chunks on this device"))
                .setContentText(text)
                .setVisibility(if (stopAll == null) Notification.VISIBILITY_SECRET else Notification.VISIBILITY_PRIVATE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openApp)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
                builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            if (stopAll != null) builder.addAction(Notification.Action.Builder(null, tr("local_engine_service.stop_all", "Stop all"), stopAll).build())
            return builder.build()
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
    private val openApp by lazy { openAppIntent(this) }
    private val stopAll by lazy {
        PendingIntent.getForegroundService(this, 1,
            Intent(this, LocalEngineService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
    private val privacyPolicy by lazy { TransferPrivacyPolicyStore(this) }
    private val watchdogStore by lazy { LocalWatchdogStore(this) }
    private val spaceGuardStore by lazy { LocalSpaceGuardStore(this) }
    private val dataBudgetStore by lazy { LocalDataBudgetStore(this) }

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
                publishStatus(tr("local_engine_service.status_check_delayed_transfer_activity_unverified",
                    "Status check delayed; transfer activity unverified"))
            }
            if (!stopping) handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    override fun onCreate() {
        super.onCreate()
        AppNoticeChannel.STATUS.register(notifications)
        AppNoticeChannel.ensureLocalEvents(notifications)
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
        publishStatus(tr("local_engine_service.checking_transfers", "Checking transfers…"), promote = true)
        if (intent?.action == ACTION_STOP_ALL) {
            // A forged/replayed PendingIntent cannot bypass a locally enabled
            // privacy gate. Android's mandatory onTimeout is intentionally
            // separate and must still be allowed to stop the engine.
            if (!LocalServicePrivacyPolicy.mayStopFromNotification(privacyMode())) {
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

    /** Each step of a poll stands alone, so a failed one is only noted for the diagnostic summary. */
    private fun noteFault(step: BackgroundFaults.Step, failure: Exception) = BackgroundFaults.note(this, step, failure)

    private fun refresh(generation: Long) {
        if (stopping) return
        val speedConfirmed = try { LocalEngineHolder.refreshSpeedCalendar(this) }
        catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_SPEED_CALENDAR, failure); false }
        // A failed inventory read does not prove that all transfers stopped.
        // Shutting down the foreground service on a transient engine exception
        // could interrupt an active download without warning.
        val liveEngine = LocalEngineHolder.current()
        fun observationCurrent() = !stopping && liveEngine === LocalEngineHolder.current()
        val observed = try {
            liveEngine?.baseInventory().orEmpty()
        } catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_INVENTORY, failure); null }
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
                try { LocalFolderDeliveryRunner.observe(this, engine, observed, ::observationCurrent) } catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_DELIVERY, failure) }
                try { TransferActionLog.by(TransferActionOrigin.ORDER) { FinishInOrderController.tick(this, engine, observed) } }
                catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_ORDER, failure) }
            }
            // Smart Seeding: snapshots for transfers added after it was first
            // enabled; verified caps and pauses only, never removal.
            try { liveEngine?.takeIf { observationCurrent() }?.let { TransferActionLog.by(TransferActionOrigin.SEEDING) {
                // The native service poll is a synchronous executor. The shared policy port also serves
                // coroutine-owned remote clients, so bridge only at this local executor boundary.
                kotlinx.coroutines.runBlocking {
                    io.github.gamesbyian.chunks.seeding.LocalSeeding.tick(this@LocalEngineService, it, observed, ::observationCurrent)
                } } } }
            catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_SEEDING, failure) }
            // Low-storage hold (opt-in): one journaled Pause per incomplete download, never a resume.
            try {
                liveEngine?.takeIf { observationCurrent() }?.let { engine ->
                    val store = spaceGuardStore
                    val limits = storageLimits.read(this, engine, store.read(), observed)
                    val held = TransferActionLog.by(TransferActionOrigin.STORAGE) { LocalSpaceGuard.tick(store, LocalSpaceGuard.Port { reviewed ->
                        engine.pauseIfMatching(reviewed, readbackTimeoutMs = 2_000L) { latest ->
                            !stopping && LocalEngineHolder.current() === engine && LocalSpaceGuard.mayPause(store, latest,
                                overLimit = { storageLimits.over(this, it) })
                        }.outcome
                    }, observed, limits) }
                    if (held.newlyHeld > 0) postSpaceHoldNotice(held)
                }
            } catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_STORAGE, failure) }
            // F04.11: drop expired exact-address blocks from the engine's filter; nothing is added here.
            try { liveEngine?.takeIf { observationCurrent() }?.let { LocalPeerBlocks.refresh(it, peerBlocks, System.currentTimeMillis()) } }
            catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_PEER_BLOCKS, failure) }
            val metered by lazy(LazyThreadSafetyMode.NONE) { LocalDataBudget.metered(this) }
            val payload by lazy(LazyThreadSafetyMode.NONE) { LocalDataBudgetPolicy.PayloadObservation.read(observed) }
            if (liveEngine != null && observationCurrent()) try {
                LocalRollingBudget.tick(this, System.currentTimeMillis(), { payload }) { metered }
            }
            catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_DATA_WARNING, failure) /* An unavailable warning never prevents monthly enforcement. */ }
            // Monthly data limit (opt-in): counted from payload counters; one journaled Pause, never a resume.
            try {
                liveEngine?.takeIf { observationCurrent() }?.let { engine ->
                    val store = dataBudgetStore
                    val result = TransferActionLog.by(TransferActionOrigin.DATA_LIMIT) { LocalDataBudget.tick(store, LocalDataBudget.Port { reviewed ->
                        engine.pauseIfMatching(reviewed, readbackTimeoutMs = 2_000L) { latest ->
                            !stopping && LocalEngineHolder.current() === engine &&
                                LocalDataBudget.mayPause(store, latest, System.currentTimeMillis(), LocalDataBudget.metered(this))
                        }.outcome
                    }, observed, System.currentTimeMillis(), { metered }, payload = { payload }) }
                    if (result.newlyHeld > 0) postDataLimitNotice(result)
                }
            } catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_DATA_LIMIT, failure) }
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
        } catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_CONDITIONS, failure) }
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
                val result = LocalWatchdog.tick(watchdogStore, LocalWatchdog.Port { reviewed, networkPermits ->
                    TransferActionLog.by(TransferActionOrigin.RETRY) { engine.resumeAfterWatchdogError(reviewed, readbackTimeoutMs = 2_000L) {
                        !stopping && LocalEngineHolder.current() === engine && LocalWatchdog.online(this) &&
                            localConditionsPermitActivity(this) == true && networkPermits()
                    } }?.outcome
                }, observed, System.currentTimeMillis(),
                    online = { LocalWatchdog.online(this) && localConditionsPermitActivity(this) == true }) {
                    LocalWatchdog.unmetered(this)
                }
                retriesWaiting = result.waiting
                if (result.started > 0) {
                    // The pre-retry inventory showed the target stopped. Use a new read to decide service lifetime.
                    inventoryForService = runCatching { engine.takeIf { observationCurrent() }?.baseInventory() }.getOrNull()
                }
                if (result.endedWithNotice > 0) postWatchdogNotice()
            }
        } catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_RETRY, failure) }
        val poll = LocalServicePoll.classify(inventoryForService, retriesWaiting) { settled ->
            LocalFolderDeliveryRunner.hasPending(this, settled)
        }
        // Earlier policy actions may have paused the last running job. Never renew from
        // their input inventory or from the time a delayed main-thread callback arrives.
        val deadline = android.os.SystemClock.elapsedRealtime() + 3 * TICK_MS
        val stillActive = poll is LocalServicePoll.Active && !stopping && try {
            liveEngine?.hasRunningOrQueuedTransfers() == true
        } catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_INVENTORY, failure); false }
        handler.post {
            if (stopping || generation != requests.generation || liveEngine !== LocalEngineHolder.current()) return@post
            if (stillActive && liveEngine != null && android.os.SystemClock.elapsedRealtime() < deadline) {
                val lease = activeLease?.takeIf { it.current() } ?: ActiveLease(liveEngine)
                lease.deadline = deadline
                activeLease = lease
            } else activeLease = null
            val statusText = when (poll) {
                LocalServicePoll.Idle -> {
                    stopping = true
                    finish()
                    return@post
                }
                is LocalServicePoll.Waiting -> tr("local_engine_service.waiting_to_retry_transfer_after_an_error",
                    "Waiting to retry {pollCount}{pollCount, plural, one { transfer} other { transfers}} after an error",
                    poll.count)
                LocalServicePoll.Delivering -> tr("local_engine_service.delivering_finished_files", "Delivering finished files")
                LocalServicePoll.Unavailable -> tr("local_engine_service.transfer_status_unavailable_checking_again",
                    "Transfer status unavailable; checking again")
                is LocalServicePoll.Active -> tr("local_engine_service.running_average",
                    "{pollCount} running · {averagePercent}% average",
                    poll.count.toString() +
                    (if (poll.count == 1) tr("common.transfer_2", " transfer") else tr("common.transfers_4", " transfers")), poll.averagePercent)
            }
            publishStatus(statusText)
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
            try { retiring?.takeIf { it === LocalEngineHolder.current() }?.saveResumeData() } catch (failure: Exception) { noteFault(BackgroundFaults.Step.LOCAL_SAVE, failure) }
        }
        workLanes.shutdown()
        super.onDestroy()
    }

    /** A dismissible notice that outlives the ongoing notification removed by finish(). */
    private fun postTimeoutNotice(summary: LocalServiceTimeoutNotice.PauseSummary) {
        val policy = privacyMode()
        postNotice(LocalServiceTimeoutNotice.NOTIFICATION_ID, LocalServiceTimeoutNotice.TITLE,
            LocalServiceTimeoutNotice.text(summary, policy), visibility = visibility(policy),
            icon = android.R.drawable.stat_sys_download_done)
    }

    /** Counts and sizes only: no transfer names, whatever the privacy mode. */
    private fun postSpaceHoldNotice(result: LocalSpaceGuard.TickResult) {
        postNotice(LocalSpaceGuardText.NOTIFICATION_ID, LocalSpaceGuardText.TITLE,
            LocalSpaceGuardText.notice(result.newlyHeld, result.freeBytes, result.limitHeld))
    }

    private fun postDataLimitNotice(result: LocalDataBudget.TickResult) {
        postNotice(LocalDataBudgetText.NOTIFICATION_ID, LocalDataBudgetText.TITLE,
            LocalDataBudgetText.notice(result.newlyHeld, result.usage?.usedBytes, result.limitBytes))
    }

    private fun postConditionsNotice(outcome: LocalConditionPauses.Receipt) {
        val mode = privacyMode()
        val text = when {
            mode != TransferLockMode.NEVER -> tr("local_engine_service.unlock_chunks_to_see_transfer_activity",
                "Unlock Chunks to see transfer activity.")
            outcome.uncertain > 0 -> tr("local_engine_service.a_pause_could_not_be_confirmed_check",
                "A pause could not be confirmed. Check Transfers on this device.")
            else -> tr("local_engine_service.transfer_conditions_paused_activity_check_transfers_to",
                "Transfer conditions paused activity. Check Transfers to resume when ready.")
        }
        postNotice(CONDITIONS_NOTICE_ID, tr("local_engine_service.local_transfer_conditions", "Local transfer conditions"), text, channel = AppNoticeChannel.STATUS,
            visibility = visibility(mode), expanded = false, onlyAlertOnce = true)
    }

    private fun postWatchdogNotice() {
        if (stopping || privacyMode() != TransferLockMode.NEVER || !notifications.areNotificationsEnabled() ||
            !AppNoticeChannel.canPostLocalEvent(notifications, AppNoticeChannel.PROBLEMS)) return
        postNotice(WATCHDOG_NOTICE_ID, tr("local_engine_service.chunks_stopped_retrying", "Chunks stopped retrying"), tr("local_engine_service.open_transfers_on_this_device_for_the",
            "Open Transfers on this device for the reason."),
            visibility = Notification.VISIBILITY_SECRET, expanded = false)
    }

    private fun postNotice(
        id: Int, title: String, text: String, channel: AppNoticeChannel = AppNoticeChannel.PROBLEMS,
        visibility: Int = Notification.VISIBILITY_PRIVATE, icon: Int = android.R.drawable.stat_sys_warning,
        expanded: Boolean = true, onlyAlertOnce: Boolean = false
    ) {
        try {
            val notice = Notification.Builder(this, channel.id)
                .setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(text)
                .setVisibility(visibility)
                .setAutoCancel(true)
                .setOnlyAlertOnce(onlyAlertOnce)
                .setContentIntent(openApp)
            if (expanded) notice.setStyle(Notification.BigTextStyle().bigText(text))
            notifications.notify(id, notice.build())
        } catch (_: RuntimeException) {
            // A platform notification error cannot undo an already-settled operation.
        }
    }

    private fun visibility(mode: TransferLockMode): Int =
        if (mode == TransferLockMode.NEVER) Notification.VISIBILITY_PRIVATE else Notification.VISIBILITY_SECRET

    private fun privacyMode(): TransferLockMode = try {
        privacyPolicy.mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
    } catch (_: Exception) {
        // An unreadable persisted policy must never be a user-action bypass.
        TransferLockMode.ONCE_PER_PROCESS
    }

    private data class PublishedStatus(val text: String, val stopAllowed: Boolean, val privacyRevision: Int)

    private var publishedStatus: PublishedStatus? = null

    internal fun publishStatus(text: String, promote: Boolean = false) {
        // An immediate privacy redaction can replace the system notification between two polls.
        val revision = TransferPrivacyPolicyStore.revision
        val policy = privacyMode()
        val next = PublishedStatus(LocalServicePrivacyPolicy.notificationText(policy, text),
            LocalServicePrivacyPolicy.mayStopFromNotification(policy), revision)
        if (!promote && next == publishedStatus) return
        val notice = statusNotification(this, next.text, openApp, if (next.stopAllowed) stopAll else null)
        if (promote) startForeground(NOTIFICATION_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else notifications.notify(NOTIFICATION_ID, notice)
        publishedStatus = next
    }
}
