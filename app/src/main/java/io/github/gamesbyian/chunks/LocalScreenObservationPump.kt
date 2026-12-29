package io.github.gamesbyian.chunks

import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicReference

/**
 * Screen-side single-flight adapter for potentially blocking JNI observations.
 *
 * Kotlin coroutine cancellation cannot be relied on to interrupt a native
 * call. Never await the call on the UI's refresh coroutine: a stuck worker
 * owns its one admission slot instead of creating unbounded blocked threads.
 */
internal sealed interface LocalScreenPollOutcome<out T> {
    data class Fresh<T>(val value: T) : LocalScreenPollOutcome<T>
    data object Unavailable : LocalScreenPollOutcome<Nothing>
}

internal class LocalScreenObservationPump<T>(
    private val executor: ExecutorService
) {
    private val admission = LocalServicePollGate()
    private val latest = AtomicReference<LocalScreenPollOutcome<T>?>(null)

    /** At most one queued or running native observation, including when JNI hangs. */
    fun tryObserve(read: () -> T): Boolean {
        if (!admission.tryBegin()) return false
        return try {
            executor.execute {
                try {
                    latest.set(LocalScreenPollOutcome.Fresh(read()))
                } catch (_: Exception) {
                    latest.set(LocalScreenPollOutcome.Unavailable)
                } finally {
                    admission.finish()
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            admission.finish()
            false
        }
    }

    /** A completed read is consumed once; a missing result is not an empty inventory. */
    fun takeCompleted(): LocalScreenPollOutcome<T>? = latest.getAndSet(null)

    fun hasCompleted(): Boolean = latest.get() != null

    /** Drive a mounted screen's observations without awaiting its native worker. */
    suspend fun observe(
        consume: suspend (LocalScreenPollOutcome<T>) -> Unit,
        overdue: () -> Unit,
        prepareRead: () -> () -> T
    ) {
        val pace = LocalScreenReadPace()
        while (true) {
            takeCompleted()?.let { consume(it) }
            if ((inFlightMillis() ?: 0L) >= 15_000L) overdue()
            if (pace.begin()) tryObserve(prepareRead())
            pace.rest(::hasCompleted)
        }
    }

    /** Monotonic age; null when no JNI observation is outstanding. */
    fun inFlightMillis(nowNanos: Long = System.nanoTime()): Long? =
        admission.inFlightMillis(nowNanos)

    fun shutdown() {
        executor.shutdown()
    }
}

/**
 * One native read a second, whose result is shown as soon as it is ready rather than at the next read.
 * Counts its own waits, so it never depends on which clock drives the screen.
 */
internal class LocalScreenReadPace(private val periodMillis: Long = 1_000L) {
    private var waited = periodMillis

    /** True when the next read may start; starts its period. */
    fun begin(): Boolean = (waited >= periodMillis).also { if (it) waited = 0L }

    suspend fun rest(ready: () -> Boolean) {
        do {
            kotlinx.coroutines.delay(STEP_MILLIS)
            waited += STEP_MILLIS
        } while (waited < periodMillis && !ready())
    }

    private companion object { const val STEP_MILLIS = 50L }
}

/**
 * A JNI read started before OR during a command is not its post-command
 * readback. The next command stays blocked until a successful, subsequent
 * list observation is accepted. This state survives screen navigation.
 *
 * All UI calls are serialized on the Compose dispatcher, with synchronized
 * methods also protecting the snapshot read from future worker-side callers.
 */
internal class LocalScreenObservationRevision {
    private var revision = 0L
    private var commandPending = false
    private var awaitingReadback = false
    /** Compose-observable mirror of [blocksMutations], so controls re-enable when it clears. */
    private val blocking = androidx.compose.runtime.mutableStateOf(false)

    private fun publish() { blocking.value = commandPending || awaitingReadback }

    @Synchronized fun beginMutation(): Boolean {
        if (commandPending || awaitingReadback) return false
        commandPending = true
        awaitingReadback = true
        ++revision
        publish()
        return true
    }

    @Synchronized fun settledMutation() {
        if (commandPending) {
            commandPending = false
            ++revision
            publish()
        }
    }

    @Synchronized fun snapshot(): Long = revision

    /** Null means the list read failed, not an authoritative empty inventory. */
    @Synchronized fun <T> acceptObservation(sampleRevision: Long, list: List<T>?): Boolean {
        if (commandPending || sampleRevision != revision) return false
        if (list != null) awaitingReadback = false
        publish()
        return true
    }

    @Synchronized fun blocksMutations(): Boolean = commandPending || awaitingReadback

    /**
     * Read-only: a sample taken at [sampleRevision] is still current (no
     * command is pending and none began or settled since). Unlike
     * [acceptObservation] this never releases the mutation readback latch.
     */
    @Synchronized fun isCurrent(sampleRevision: Long): Boolean =
        !commandPending && sampleRevision == revision

    /** Read in composition: recomposes when the lock is taken or released. */
    val blockingState: androidx.compose.runtime.State<Boolean> get() = blocking
}

/**
 * The one process-wide local mutation fence. Every surface that can change
 * local transfers (the local device screen and the combined view) takes and settles
 * this same latch, so neither can act on a list read from before the other's
 * command.
 */
internal object LocalMutationFence {
    val revision = LocalScreenObservationRevision()
}
