package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.tr
import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalInventoryDetailDemand
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import io.github.gamesbyian.chunks.engine.LocalSavingProblem
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.job

internal data class LocalScreenInventory(
    val enginePresent: Boolean,
    val transfers: List<LocalTransferStatus>?,
    val restoreNotice: String? = null,
    val checkedForSavedTransfers: Boolean = true,
    val savingProblem: LocalSavingProblem? = null,
    val detailsRequested: LocalInventoryDetailDemand = LocalInventoryDetailDemand()
)

internal sealed interface LocalInventoryUpdate {
    data class Observed(
        val inventory: LocalScreenInventory,
        val revision: Long,
        val observedAt: Long
    ) : LocalInventoryUpdate

    data object Unavailable : LocalInventoryUpdate
}

internal class LocalScreenInventoryProducer(
    scope: CoroutineScope,
    private val pump: LocalScreenObservationPump<Read>,
    private val fence: LocalScreenObservationRevision,
    private val read: (Context, () -> Boolean, LocalInventoryDetailDemand) -> LocalScreenInventory
) {
    private class Subscriber(
        val context: Context,
        val job: Job,
        val mayRestore: () -> Boolean,
        val details: () -> LocalInventoryDetailDemand
    )
    internal data class Read(val session: Any, val sample: LocalInventoryUpdate.Observed)

    private val subscribers = mutableSetOf<Subscriber>()
    private val updates = flow {
        // Navigation or backgrounding can leave one JNI call in flight.
        // Its result belongs only to the sharing interval which scheduled it.
        val session = Any()
        suspend fun unavailable() = emit(LocalInventoryUpdate.Unavailable)
        pump.observe(
            consume = { outcome ->
                when (outcome) {
                    is LocalScreenPollOutcome.Fresh -> if (outcome.value.session === session) emit(outcome.value.sample)
                    LocalScreenPollOutcome.Unavailable -> unavailable()
                }
            },
            overdue = ::unavailable,
            prepareRead = {
                val mounted = synchronized(subscribers) { subscribers.filter { it.job.isActive } }
                mounted.firstOrNull()?.let { subscriber ->
                    val details = mounted.fold(LocalInventoryDetailDemand()) { combined, consumer ->
                        combined.merge(consumer.details())
                    }
                    val revision = fence.snapshot()
                    val attempt = {
                        val inventory = read(subscriber.context, ::hasRestoreAuthority, details)
                        Read(session, LocalInventoryUpdate.Observed(inventory, revision, System.currentTimeMillis()))
                    }
                    attempt
                }
            }
        )
    }.buffer(1, BufferOverflow.DROP_OLDEST).shareIn(scope, SharingStarted.WhileSubscribed())

    private fun hasRestoreAuthority(): Boolean {
        val mounted = synchronized(subscribers) { subscribers.toList() }
        return mounted.any { it.job.isActive && it.mayRestore() }
    }

    suspend fun observe(
        context: Context,
        mayRestore: () -> Boolean,
        details: () -> LocalInventoryDetailDemand = { LocalInventoryDetailDemand() },
        consume: suspend (LocalInventoryUpdate) -> Unit
    ) {
        val subscriber = Subscriber(context.applicationContext, currentCoroutineContext().job, mayRestore, details)
        synchronized(subscribers) { subscribers.add(subscriber) }
        try {
            updates.collect(consume)
        } finally {
            synchronized(subscribers) { subscribers.remove(subscriber) }
        }
    }
}

internal object LocalScreenInventoryReader {
    private val phase = AtomicReference("not-observed")
    private val pump = LocalScreenObservationPump<LocalScreenInventoryProducer.Read>(
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "chunks-local-screen-status").apply { isDaemon = true }
        }
    )

    val producer = LocalScreenInventoryProducer(
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), pump, LocalMutationFence.revision, ::read
    )

    private fun read(
        context: Context,
        mayRestore: () -> Boolean,
        details: LocalInventoryDetailDemand
    ): LocalScreenInventory {
        val engine = try {
            phase.set("restore-check")
            LocalEngineHolder.current() ?: run {
                if (!mayRestore()) {
                    phase.set("restore-not-authorized")
                    return LocalScreenInventory(false, emptyList(), checkedForSavedTransfers = false)
                }
                LocalEngineHolder.restoreIfSaved(context)
            }
        } catch (_: Exception) {
            phase.set("restore-exception")
            return LocalScreenInventory(false, null, tr("local_screen_inventory_producer.saved_transfers_could_not_be_restored",
                "Saved transfers could not be restored."))
        }
        if (engine == null) {
            phase.set("cold-inventory")
            return LocalScreenInventory(false, emptyList())
        }
        phase.set("native-list")
        val problems = engine.restoreProblems
        val notice = if (problems.isEmpty()) null
            else tr("local_screen_inventory_producer.saved_transfer_records_could_not_be_restored",
                "{count} saved transfer record(s) could not be restored and were left untouched.", problems.size)
        val transfers = try { engine.screenInventory(details) } catch (_: Exception) { null }
        phase.set(if (transfers == null) "list-unavailable" else "read-complete")
        return LocalScreenInventory(true, transfers, notice, savingProblem = engine.savingProblem,
            detailsRequested = details)
    }

    /** Read-only first-failure evidence. */
    fun diagnostic(): String {
        val age = pump.inFlightMillis()
        val flight = when {
            age == null -> "idle"
            age >= 15_000 -> "overdue"
            else -> "active"
        }
        return "local_poll=$flight local_poll_phase=${phase.get()}"
    }
}

internal fun localInventoryObservationDiagnostic(): String = LocalScreenInventoryReader.diagnostic()
