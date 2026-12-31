package io.github.gamesbyian.chunks

import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicReference
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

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
    private val completion = Channel<Unit>(Channel.CONFLATED)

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
                    completion.trySend(Unit)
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

    /** Schedule at most one attempt per second, and deliver without polling between attempts. */
    suspend fun observe(
        consume: suspend (LocalScreenPollOutcome<T>) -> Unit,
        overdue: suspend () -> Unit,
        prepareRead: () -> (() -> T)?
    ) {
        var nextRead = System.nanoTime() / 1_000_000
        while (currentCoroutineContext().isActive) {
            takeCompleted()?.let { consume(it) }
            if ((inFlightMillis() ?: 0L) >= 15_000L) overdue()
            val now = System.nanoTime() / 1_000_000
            if (nextRead <= now) {
                prepareRead()?.let(::tryObserve)
                nextRead = now + 1_000
            }
            withTimeoutOrNull((nextRead - System.nanoTime() / 1_000_000).coerceAtLeast(1)) {
                completion.receive()
            }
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
    private var freshObservation: CompletableDeferred<Unit>? = null
    /** Compose-observable mirror of [blocksMutations], so controls re-enable when it clears. */
    private val blocking = androidx.compose.runtime.mutableStateOf(false)

    private fun publish() { blocking.value = commandPending || awaitingReadback }

    @Synchronized fun beginMutation(): Boolean {
        if (commandPending || awaitingReadback) return false
        commandPending = true
        awaitingReadback = true
        freshObservation = CompletableDeferred()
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
        if (list != null) {
            awaitingReadback = false
            val accepted = freshObservation
            freshObservation = null
            publish()
            accepted?.complete(Unit)
        }
        return true
    }

    /** Wait for an accepted post-command inventory. A cancelled waiter leaves the fence intact. */
    suspend fun awaitFresh(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
        var observation = synchronized(this@LocalScreenObservationRevision) { freshObservation }
        while (observation != null) {
            observation.await()
            observation = synchronized(this@LocalScreenObservationRevision) { freshObservation }
        }
        true
    } == true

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

    suspend fun awaitInventory(clientId: String): Boolean =
        clientId != EnvironmentSnapshots.LOCAL.value || revision.awaitFresh(20_000L)
}
