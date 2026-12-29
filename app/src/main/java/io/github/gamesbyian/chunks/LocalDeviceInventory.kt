package io.github.gamesbyian.chunks

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.LocalInventoryFrame
import io.github.gamesbyian.chunks.model.LocalInventoryFreshness
import io.github.gamesbyian.chunks.model.LocalProgressHistory

private data class LocalScreenReadout(
    val transfers: List<LocalTransferStatus>?,
    val filesHash: String?,
    val files: List<LocalTransferFile>?,
    val restoreNotice: String?,
    val revision: Long
)

/**
 * One screen observation lane per process, not per navigation instance.
 * If a libtorrent JNI call never returns, leaving and reopening the screen
 * cannot create a second blocked worker or a growing backlog of reads.
 */
private object LocalScreenReader {
    // Fixed phase only; no paths, transfer identity or native exception text.
    val diagnosticPhase = java.util.concurrent.atomic.AtomicReference("not-observed")
    val pump = LocalScreenObservationPump<LocalScreenReadout>(
        java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "chunks-local-screen-status").apply { isDaemon = true }
        }
    )
}

/** Read-only first-failure evidence; never starts, retries or consumes a poll. */
internal fun localInventoryObservationDiagnostic(): String {
    val age = LocalScreenReader.pump.inFlightMillis()
    val phase = LocalScreenReader.diagnosticPhase.get()
    val flight = when {
        age == null -> "idle"
        age >= 15_000 -> "overdue"
        else -> "active"
    }
    return "local_poll=$flight local_poll_phase=$phase"
}

/** Owns read models for a mounted Device route. Its worker survives navigation. */
internal class LocalDeviceInventory {
    private val fence = LocalMutationFence.revision
    private val progressHistory = LocalProgressHistory()

    var frame by mutableStateOf(LocalInventoryFrame<LocalTransferStatus>(emptyList(), stale = fence.blocksMutations()))
        private set
    var confirmed by mutableStateOf(false)
        private set
    var acceptedAt by mutableStateOf(0L)
        private set
    var restoreNotice by mutableStateOf<String?>(null)
        private set
    var observedDeltas by mutableStateOf<Map<String, LocalProgressHistory.ObservedDelta>>(emptyMap())
        private set
    var filesFor by mutableStateOf<String?>(null)
    var files by mutableStateOf<List<LocalTransferFile>?>(null)

    fun markStale() {
        frame = LocalInventoryFreshness.advance(frame, null)
    }

    fun invalidateForMutation() {
        clearProgress()
        markStale()
    }

    private fun clearProgress() {
        progressHistory.clear()
        observedDeltas = emptyMap()
    }

    suspend fun observe(context: Context) {
        var tick = 0
        val appContext = context.applicationContext
        LocalScreenReader.pump.observe(
            consume = { outcome ->
                when (outcome) {
                    is LocalScreenPollOutcome.Fresh -> accept(context, outcome.value)
                    LocalScreenPollOutcome.Unavailable -> {
                        LocalScreenReader.diagnosticPhase.set("worker-unavailable")
                        invalidateForMutation()
                    }
                }
            },
            overdue = ::invalidateForMutation,
            prepareRead = {
                val chosenFilesHash = filesFor
                val sampleRevision = fence.snapshot()
                val saveDue = ++tick % 30 == 0
                { readLocalScreen(appContext, chosenFilesHash, sampleRevision, saveDue) }
            }
        )
    }

    private suspend fun accept(context: Context, observed: LocalScreenReadout) {
        val transfers = observed.transfers
        // A pre-command read cannot clear the process-wide readback latch.
        if (!fence.acceptObservation(observed.revision, transfers)) return
        LocalScreenReader.diagnosticPhase.set(if (transfers == null) "accepted-unavailable" else "accepted-inventory")
        if (transfers != null) {
            confirmed = true
            acceptedAt = System.currentTimeMillis()
        }
        frame = LocalInventoryFreshness.advance(frame, transfers)
        if (transfers == null) clearProgress()
        else observedDeltas = progressHistory.observe(transfers, SystemClock.elapsedRealtime())
        restoreNotice = observed.restoreNotice
        if (transfers != null && observed.filesHash != null && observed.filesHash == filesFor) files = observed.files
        transfers?.let { TransferProgressChunks.observeLocal(context, it) }
    }
}

private fun readLocalScreen(
    context: Context,
    chosenFilesHash: String?,
    sampleRevision: Long,
    saveDue: Boolean
): LocalScreenReadout {
    return try {
        LocalScreenReader.diagnosticPhase.set("restore-check")
        val engine = LocalEngineHolder.current() ?: LocalEngineHolder.restoreIfSaved(context)
        LocalScreenReader.diagnosticPhase.set(if (engine == null) "cold-inventory" else "native-list")
        val problems = engine?.restoreProblems.orEmpty()
        val notice = if (problems.isEmpty()) null
            else problems.size.toString() + " saved transfer record(s) could not be restored and were left untouched."
        // A failed list is unknown, not an authoritative empty queue.
        val observed = try { engine?.list().orEmpty() } catch (_: Exception) { null }
        val observedFiles = chosenFilesHash?.let { hash ->
            try { engine?.files(hash) } catch (_: Exception) { null }
        }
        // Persist periodically off the screen coroutine. A blocked
        // native save occupies this same bounded observation slot.
        if (saveDue) try { engine?.saveResumeData() } catch (_: Exception) { }
        LocalScreenReader.diagnosticPhase.set(if (observed == null) "list-unavailable" else "read-complete")
        LocalScreenReadout(observed, chosenFilesHash, observedFiles, notice, sampleRevision)
    } catch (_: Exception) {
        LocalScreenReader.diagnosticPhase.set("restore-or-read-exception")
        LocalScreenReadout(null, chosenFilesHash, null, "Saved transfers could not be restored.", sampleRevision)
    }
}
