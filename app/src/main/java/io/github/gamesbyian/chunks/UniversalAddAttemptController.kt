package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateMapOf
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UniversalAddCoordinator
import io.github.gamesbyian.chunks.model.UniversalAddExecutor
import io.github.gamesbyian.chunks.model.UniversalAddLifecycle
import io.github.gamesbyian.chunks.model.UniversalAddObserver
import io.github.gamesbyian.chunks.model.UniversalAddRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * The app-owned owner of every in-flight Universal Add write and read-only
 * recheck, for Local, rTorrent and the Transmission/qBittorrent/Deluge clients.
 *
 * It holds no source, credential or private path. It owns:
 * - the coroutine lifetime: the Activity-retained [scope], never a
 *   disposable Add route;
 * - one in-flight write per exact client;
 * - one in-flight read-only recheck per exact client;
 * - the observable "submitting" fact for that client.
 *
 * The shared [UniversalAddLifecycle] settles each ticket. Process death loses
 * an in-flight entry. It is never persisted or automatically resubmitted.
 */
internal class UniversalAddAttemptController(
    /** One Add is about to be sent. */
    private val onSent: (UniversalAddCoordinator, UniversalAddCoordinator.Ticket) -> Unit = { _, _ -> },
    /** An Add settled, or a read-only check of it ended. The coordinator holds what is known. */
    private val onObserved: (UniversalAddCoordinator) -> Unit = {},
    private val scope: () -> CoroutineScope
) {
    private val writing = mutableStateMapOf<EnvironmentId, UniversalAddCoordinator.Ticket>()
    private enum class Check { MANUAL, FOLLOW_UP }
    private val checking = mutableStateMapOf<EnvironmentId, Check>()
    // Compose-observable count of read-only observations applied per client, so
    // any screen showing a receipt recomposes when retained evidence changes.
    private val observations = mutableStateMapOf<EnvironmentId, Int>()
    private class FollowUp { var job: Job? = null }
    private val following = mutableMapOf<EnvironmentId, FollowUp>()
    // A person's explicit recheck that arrived while a background follow-up check was in flight
    // (#2138): queued, at most one per client, and started as soon as that follow-up check ends.
    private class QueuedRecheck(
        val coordinator: UniversalAddCoordinator,
        val ticket: UniversalAddCoordinator.Ticket,
        val observer: UniversalAddObserver,
        val onResult: (UniversalAddCoordinator.Readback?) -> Unit
    )
    private fun note(event: String) = noteEvent(event)
    private val queuedRechecks = mutableMapOf<EnvironmentId, QueuedRecheck>()

    /** A write for this exact client is between admission and settlement. */
    fun isSubmitting(environment: EnvironmentId): Boolean = writing.containsKey(environment)
    fun isChecking(environment: EnvironmentId): Boolean = checking.containsKey(environment)
    /** Changes whenever a read-only observation for this client was applied. */
    fun observationRevision(environment: EnvironmentId): Int = observations[environment] ?: 0
    /** A bounded app-owned read-only follow-up is scheduled for this client. */
    internal fun isFollowingUp(environment: EnvironmentId): Boolean = following.containsKey(environment)

    /**
     * Execute [ticket] once in the app-owned scope. A second ticket for a
     * client that already has a write in flight is refused before any write
     * (its own ticket is disarmed) and returns false.
     *
     * [onSettled] runs in the same retained coroutine after the coordinator
     * has been settled (post-processing such as notices, aliases or source
     * handling). [onInterrupted] runs if the coroutine is cancelled first;
     * the coordinator has already kept or released the fence correctly.
     */
    fun <R : Any> launch(
        coordinator: UniversalAddCoordinator,
        ticket: UniversalAddCoordinator.Ticket,
        executor: UniversalAddExecutor<R>,
        onInterrupted: (writeMayHaveHappened: Boolean) -> Unit = {},
        /** Always runs last, after settlement or interruption (e.g. releasing a screen gate). */
        onFinished: () -> Unit = {},
        /**
         * Optional read-only observer. When the ticket is still unresolved after
         * settlement, the app-owned scope keeps observing it on a bounded
         * schedule ([followUp]); never a write.
         */
        followUp: UniversalAddObserver? = null,
        followUpSchedule: List<Long> = REMOTE_FOLLOW_UP_MILLIS,
        onSettled: suspend (UniversalAddRun<R>) -> Unit = {}
    ): Boolean {
        val environment = ticket.intent.target.environment
        if (!claim(environment, coordinator, ticket)) return false
        // UNDISPATCHED: the try/finally is entered even if the scope is cancelled before
        // dispatch, so the in-flight claim and the coordinator fence always settle.
        scope().launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val run = try {
                    UniversalAddLifecycle.run(coordinator, ticket, executor)
                } catch (cancel: CancellationException) {
                    onInterrupted(coordinator.phase != UniversalAddCoordinator.Phase.REVIEWED)
                    throw cancel
                }
                try {
                    onSettled(run)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Post-processing must not crash the app-owned scope. The
                    // coordinator was already settled from engine evidence.
                }
            } finally {
                release(environment, ticket)
                onFinished()
                onObserved(coordinator)
            }
            if (followUp != null) followUp(coordinator, followUp, followUpSchedule)
        }
        return true
    }

    /**
     * The same lifecycle inside a caller's own retained coroutine (Local's
     * native mutation lane already runs in the app-owned scope and holds the
     * process-wide native gate). Returns null when another write for the same
     * client was in flight; that ticket was disarmed without a write.
     */
    suspend fun <R : Any> run(
        coordinator: UniversalAddCoordinator,
        ticket: UniversalAddCoordinator.Ticket,
        executor: UniversalAddExecutor<R>,
        /** As for [launch]: bounded read-only observation of an unresolved settlement. */
        followUp: UniversalAddObserver? = null,
        followUpSchedule: List<Long> = LOCAL_FOLLOW_UP_MILLIS
    ): UniversalAddRun<R>? {
        val environment = ticket.intent.target.environment
        if (!claim(environment, coordinator, ticket)) return null
        val run = try {
            UniversalAddLifecycle.run(coordinator, ticket, executor)
        } finally {
            release(environment, ticket)
            onObserved(coordinator)
        }
        if (followUp != null) followUp(coordinator, followUp, followUpSchedule)
        return run
    }

    /**
     * Keep observing the client's retained, unresolved ticket from the
     * app-owned scope: one read-only [UniversalAddLifecycle.recheck] after each
     * delay in [schedule], until the ticket is resolved, replaced, or the
     * schedule ends. It survives leaving Add and Activity recreation (not
     * process death). It never overlaps a write or a manual recheck for the
     * same client, and never writes. A newer follow-up for the same client
     * replaces an older one. Returns false when nothing is unresolved.
     */
    fun followUp(
        coordinator: UniversalAddCoordinator,
        observer: UniversalAddObserver,
        schedule: List<Long> = REMOTE_FOLLOW_UP_MILLIS,
        onResult: (UniversalAddCoordinator.Readback?) -> Unit = {}
    ): Boolean {
        val ticket = coordinator.retainedTicket ?: return false
        if (coordinator.phase !in UniversalAddLifecycle.UNRESOLVED) return false
        val environment = ticket.intent.target.environment
        val owner = FollowUp()
        following.put(environment, owner)?.job?.cancel()
        owner.job = scope().launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                for (wait in schedule) {
                    delay(wait)
                    currentCoroutineContext().ensureActive()
                    if (following[environment] !== owner || coordinator.retainedTicket !== ticket ||
                        coordinator.phase !in UniversalAddLifecycle.UNRESOLVED) break
                    // Never alongside a write or a person's own Check status.
                    if (writing.containsKey(environment) || isChecking(environment)) continue
                    checking[environment] = Check.FOLLOW_UP
                    val readback = try {
                        UniversalAddLifecycle.recheck(coordinator, observer)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) { null } finally {
                        checking.remove(environment)
                        startQueuedRecheck(environment)
                    }
                    note("follow-up:" + (readback?.name ?: "none"))
                    if (readback != null) observations[environment] = observationRevision(environment) + 1
                    onResult(readback)
                    onObserved(coordinator)
                }
            } finally {
                if (following[environment] === owner) following.remove(environment)
            }
        }
        return true
    }

    /**
     * One read-only exact-hash recheck of the client's retained ticket. False
     * when a write or another recheck for this client is in flight, or no
     * unresolved ticket exists. [onResult] receives the coordinator's readback
     * (null if no proof was obtained).
     */
    fun recheck(
        coordinator: UniversalAddCoordinator,
        observer: UniversalAddObserver,
        onResult: (UniversalAddCoordinator.Readback?) -> Unit = {}
    ): Boolean {
        val ticket = coordinator.retainedTicket ?: return false.also { note("manual-refused:no-ticket") }
        val environment = ticket.intent.target.environment
        if (writing.containsKey(environment)) return false.also { note("manual-refused:writing") }
        if (coordinator.phase !in UniversalAddLifecycle.UNRESOLVED &&
            coordinator.phase != UniversalAddCoordinator.Phase.SESSION_CONFIRMED)
            return false.also { note("manual-refused:" + coordinator.phase.name) }
        if (isChecking(environment)) {
            // A background follow-up must not swallow the person's own check: run it right after.
            // Another manual check in flight still refuses (single-flight), as does a second queue.
            if (checking[environment] != Check.FOLLOW_UP || environment in queuedRechecks)
                return false.also { note("manual-refused:in-flight") }
            queuedRechecks[environment] = QueuedRecheck(coordinator, ticket, observer, onResult)
            note("manual-queued")
            return true
        }
        checking[environment] = Check.MANUAL
        // Enter the cleanup even if the retained scope was cancelled before the observer starts.
        scope().launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                currentCoroutineContext().ensureActive()
                if (coordinator.retainedTicket !== ticket) return@launch
                val readback = try {
                    UniversalAddLifecycle.recheck(coordinator, observer)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) { null }
                note("manual:" + (readback?.name ?: "none"))
                if (readback != null) observations[environment] = observationRevision(environment) + 1
                onResult(readback)
                onObserved(coordinator)
            } finally {
                checking.remove(environment)
            }
        }
        return true
    }

    /**
     * Start the person's queued recheck once the follow-up check that delayed it has ended. It is
     * admitted again from scratch (no write in flight, still unresolved). If it may no longer run,
     * nothing is reported, exactly like any refused recheck: the follow-up's own readback has
     * already been applied, and a null result would read as a failed check on an attempt that the
     * follow-up may just have verified.
     */
    private fun startQueuedRecheck(environment: EnvironmentId) {
        val queued = queuedRechecks.remove(environment) ?: return
        if (queued.coordinator.retainedTicket !== queued.ticket) return
        recheck(queued.coordinator, queued.observer, queued.onResult)
    }

    private fun claim(
        environment: EnvironmentId,
        coordinator: UniversalAddCoordinator,
        ticket: UniversalAddCoordinator.Ticket
    ): Boolean {
        if (writing.containsKey(environment)) {
            // Never two writes for one client: this ticket never reached a write.
            coordinator.refusedBeforeAnyWrite(ticket)
            return false
        }
        writing[environment] = ticket
        onSent(coordinator, ticket)
        return true
    }

    private fun release(environment: EnvironmentId, ticket: UniversalAddCoordinator.Ticket) {
        if (writing[environment] === ticket) writing.remove(environment)
    }

    companion object {
        // Bounded, value-free, process-wide event history for diagnostics (#2138): event kinds and
        // Readback/phase enum names only (no hashes, paths or endpoints). Tests clear and read it.
        private val history = ArrayDeque<String>()
        @Synchronized internal fun noteEvent(event: String) {
            if (history.size >= 16) history.removeFirst()
            history.addLast(event)
        }
        @Synchronized internal fun recentEvents(): List<String> = history.toList()
        @Synchronized internal fun clearEvents() = history.clear()

        /**
         * Local: a cheap native list. Every second at first, then every 5 s for
         * about ten minutes, so a magnet whose metadata arrives later can still
         * prove its deferred payload Start without the Add screen being shown.
         */
        val LOCAL_FOLLOW_UP_MILLIS: List<Long> = List(10) { 1_000L } + List(118) { 5_000L }
        /** Remote: one exact-hash getter at a modest, bounded cadence (about two minutes). */
        val REMOTE_FOLLOW_UP_MILLIS: List<Long> = listOf(2_000L, 3_000L, 5_000L, 10_000L) + List(10) { 10_000L }
    }
}
