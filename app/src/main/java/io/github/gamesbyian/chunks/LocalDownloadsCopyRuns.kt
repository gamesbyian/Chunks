package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.util.concurrent.Executors
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Process-scoped copies of finished files to Downloads, one at a time, per exact registration. They continue when the
 * person leaves the screen: [LocalEngineService] stays while one runs or waits. Nothing resumes after the process ends;
 * the journals in [LocalMultiLibraryMediaStoreCopy] and [LocalSingleLibraryMediaStoreCopy] then say what was made.
 */
internal object LocalDownloadsCopyRuns {
    data class Run(val doing: String, val begun: Boolean = false, val stopping: Boolean = false)
    data class Outcome(val single: LocalSingleLibraryMediaStoreCopy.Result? = null,
                       val batch: LocalMultiLibraryMediaStoreCopy.Result? = null)
    private class Ticket(
        val key: String, val doing: String, val stopped: Outcome, val failed: Outcome,
        val work: (progress: (String) -> Unit, cancelled: () -> Boolean) -> Outcome
    ) {
        @Volatile var stop = false
    }

    val running = mutableStateMapOf<String, Run>()
    val outcomes = mutableStateMapOf<String, Outcome>()
    // The roster is the queue. A stopped waiting ticket can release its captured work immediately.
    private val tickets = LinkedHashMap<String, Ticket>()
    private var draining = false
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "downloads-copy").apply { isDaemon = true } }

    val active: Int @Synchronized get() = tickets.size

    fun key(transfer: LocalTransferStatus) = listOf(transfer.infoHash, transfer.nativeReviewToken, transfer.savePath).joinToString("\u0000")

    /** Only while a click is being handled, when Android allows the service to start. */
    fun begin(context: Context, key: String, doing: String, stopped: Outcome, failed: Outcome,
              service: (Context) -> Unit = LocalEngineService::start,
              work: (progress: (String) -> Unit, cancelled: () -> Boolean) -> Outcome): Boolean {
        synchronized(this) {
            if (key in tickets) return false
            running[key] = Run(if (tickets.isEmpty()) doing else tr("local_downloads_copy_runs.waiting_for_another_copy",
                "Waiting for another copy"))
            tickets[key] = Ticket(key, doing, stopped, failed, work)
            outcomes.remove(key)
            if (!draining) {
                draining = true
                executor.execute(::drain)
            }
        }
        // Without the service the copy still runs while Chunks stays open.
        try { service(context.applicationContext) } catch (_: Exception) { }
        return true
    }

    private fun drain() {
        while (true) {
            val ticket = synchronized(this) {
                val next = tickets.values.firstOrNull()
                if (next == null) {
                    draining = false
                    return
                }
                running[next.key] = Run(next.doing, begun = true)
                next
            }
            fun show(text: String) = synchronized(this) {
                if (tickets[ticket.key] === ticket) running[ticket.key] = Run(text, begun = true, stopping = ticket.stop)
            }
            settle(ticket, try { ticket.work(::show) { ticket.stop } } catch (_: Exception) { ticket.failed })
        }
    }

    @Synchronized private fun settle(ticket: Ticket, outcome: Outcome) {
        if (tickets[ticket.key] !== ticket) return
        tickets.remove(ticket.key)
        outcomes[ticket.key] = outcome
        running.remove(ticket.key)
    }

    /** A waiting copy ends at once. The one being made ends after its current step has recorded what it did. */
    @Synchronized fun stop(key: String) {
        val ticket = tickets[key] ?: return
        val run = running[key] ?: return
        ticket.stop = true
        if (run.begun) running[key] = run.copy(stopping = true) else settle(ticket, ticket.stopped)
    }

    @Synchronized fun stopAll() = tickets.keys.toList().forEach(::stop)

    /** The person has seen the result and left. A copy that is still running keeps its place. */
    @Synchronized fun forget(key: String) { if (key !in tickets) outcomes.remove(key) }
}
