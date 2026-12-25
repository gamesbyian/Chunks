package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.util.concurrent.Executors

/**
 * Process-scoped copies of finished files to Downloads, one at a time, per exact registration. They continue when the
 * person leaves the screen: [LocalEngineService] stays while one runs or waits. Nothing resumes after the process ends;
 * the journals in [LocalMultiLibraryMediaStoreCopy] and [LocalSingleLibraryMediaStoreCopy] then say what was made.
 */
internal object LocalDownloadsCopyRuns {
    data class Run(val doing: String, val begun: Boolean = false, val stopping: Boolean = false)
    data class Outcome(val single: LocalSingleLibraryMediaStoreCopy.Result? = null,
                       val batch: LocalMultiLibraryMediaStoreCopy.Result? = null)
    private class Ticket(val stopped: Outcome) { @Volatile var stop = false }

    val running = mutableStateMapOf<String, Run>()
    val outcomes = mutableStateMapOf<String, Outcome>()
    private val tickets = HashMap<String, Ticket>()
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "downloads-copy").apply { isDaemon = true } }

    val active: Int @Synchronized get() = tickets.size

    fun key(transfer: LocalTransferStatus) = listOf(transfer.infoHash, transfer.nativeReviewToken, transfer.savePath).joinToString("\u0000")

    /** Only while a click is being handled, when Android allows the service to start. */
    fun begin(context: Context, key: String, doing: String, stopped: Outcome, failed: Outcome,
              service: (Context) -> Unit = LocalEngineService::start,
              work: (progress: (String) -> Unit, cancelled: () -> Boolean) -> Outcome): Boolean {
        val ticket = Ticket(stopped)
        synchronized(this) {
            if (key in tickets) return false
            running[key] = Run(if (tickets.isEmpty()) doing else "Waiting for another copy")
            tickets[key] = ticket
            outcomes.remove(key)
        }
        executor.execute {
            fun show(text: String) = synchronized(this) {
                if (tickets[key] === ticket) running[key] = Run(text, begun = true, stopping = ticket.stop)
            }
            if (synchronized(this) { tickets[key] !== ticket }) return@execute
            show(doing)
            settle(key, ticket, try { work(::show) { ticket.stop } } catch (_: Exception) { failed })
        }
        // Without the service the copy still runs while Chunks stays open.
        try { service(context.applicationContext) } catch (_: Exception) { }
        return true
    }

    @Synchronized private fun settle(key: String, ticket: Ticket, outcome: Outcome) {
        if (tickets[key] !== ticket) return
        tickets.remove(key)
        outcomes[key] = outcome
        running.remove(key)
    }

    /** A waiting copy ends at once. The one being made ends after its current step has recorded what it did. */
    @Synchronized fun stop(key: String) {
        val ticket = tickets[key] ?: return
        val run = running[key] ?: return
        ticket.stop = true
        if (run.begun) running[key] = run.copy(stopping = true) else settle(key, ticket, ticket.stopped)
    }

    fun stopAll() = synchronized(this) { tickets.keys.toList() }.forEach(::stop)

    /** The person has seen the result and left. A copy that is still running keeps its place. */
    @Synchronized fun forget(key: String) { if (key !in tickets) outcomes.remove(key) }
}
