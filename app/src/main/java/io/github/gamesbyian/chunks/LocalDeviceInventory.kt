package io.github.gamesbyian.chunks

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.gamesbyian.chunks.engine.LocalInventoryDetailDemand
import io.github.gamesbyian.chunks.engine.LocalSavingProblem
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.LocalInventoryFrame
import io.github.gamesbyian.chunks.model.LocalInventoryFreshness
import io.github.gamesbyian.chunks.model.LocalProgressHistory
import java.util.concurrent.Executors
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

private data class DeviceFileRead(
    val session: Any,
    val engine: LocalTorrentEngine,
    val revision: Long,
    val hash: String?,
    val files: List<LocalTransferFile>?
)

/** Device-only file details and resume checkpoints cannot delay delivery of a completed inventory. */
private val deviceExtras = LocalScreenObservationPump<DeviceFileRead>(
    Executors.newSingleThreadExecutor { task ->
        Thread(task, "chunks-local-screen-details").apply { isDaemon = true }
    }
)

@Composable
internal fun ObserveDeviceInventory(inventory: LocalDeviceInventory) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(inventory, context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            inventory.observe(context) { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
        }
    }
}

/** Owns read models for a mounted Device route. Its worker survives navigation. */
internal class LocalDeviceInventory {
    private val fence = LocalMutationFence.revision
    private val progressHistory = LocalProgressHistory()
    private val trackerRegistrations = mutableSetOf<Pair<String, String>>()

    @Composable
    fun RequestTrackers(transfer: LocalTransferStatus) {
        val registration = transfer.infoHash to transfer.nativeReviewToken
        DisposableEffect(registration) {
            trackerRegistrations.add(registration)
            onDispose { trackerRegistrations.remove(registration) }
        }
    }

    var frame by mutableStateOf(LocalInventoryFrame<LocalTransferStatus>(emptyList(), stale = fence.blocksMutations()))
        private set
    var confirmed by mutableStateOf(false)
        private set
    var acceptedAt by mutableStateOf(0L)
        private set
    var restoreNotice by mutableStateOf<String?>(null)
        private set
    var savingProblem by mutableStateOf<LocalSavingProblem?>(null)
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

    suspend fun observe(context: Context, mayRestore: () -> Boolean): Unit = coroutineScope {
        markStale()
        launch { observeExtras() }
        LocalScreenInventoryReader.producer.observe(context, mayRestore,
            details = { LocalInventoryDetailDemand(trackerRegistrations = trackerRegistrations.toSet()) }
        ) { update ->
            when (update) {
                is LocalInventoryUpdate.Observed -> accept(context, update)
                LocalInventoryUpdate.Unavailable -> invalidateForMutation()
            }
        }
    }

    private suspend fun accept(context: Context, observed: LocalInventoryUpdate.Observed) {
        // A Combined-only read without permission to check saved state cannot establish an empty Device inventory.
        if (!observed.inventory.checkedForSavedTransfers) return
        val transfers = observed.inventory.transfers
        // A pre-command read cannot clear the process-wide readback latch.
        if (!fence.acceptObservation(observed.revision, transfers)) return
        if (transfers != null) {
            confirmed = true
            acceptedAt = observed.observedAt
        }
        frame = LocalInventoryFreshness.advance(frame, transfers)
        if (transfers == null) clearProgress()
        else observedDeltas = progressHistory.observe(transfers, SystemClock.elapsedRealtime())
        restoreNotice = observed.inventory.restoreNotice
        savingProblem = observed.inventory.savingProblem
        transfers?.let { TransferProgressChunks.observeLocal(context, it) }
    }

    private suspend fun observeExtras() {
        val session = Any()
        val owner = currentCoroutineContext().job
        var tick = 0
        deviceExtras.observe(
            consume = { outcome ->
                val read = (outcome as? LocalScreenPollOutcome.Fresh)?.value
                if (read != null && read.session === session && read.hash != null &&
                    read.hash == filesFor && fence.isCurrent(read.revision) && LocalEngineHolder.current() === read.engine)
                    files = read.files
            },
            overdue = {},
            prepareRead = {
                val hash = filesFor
                val saveDue = ++tick % 30 == 0
                if (hash == null && !saveDue) null else {
                    val revision = fence.snapshot()
                    LocalEngineHolder.current()?.let { engine ->
                        { readDeviceExtras(session, engine, revision, hash, saveDue, owner) }
                    }
                }
            }
        )
    }
}

private fun readDeviceExtras(
    session: Any,
    engine: LocalTorrentEngine,
    revision: Long,
    hash: String?,
    saveDue: Boolean,
    owner: Job
): DeviceFileRead {
    val files = hash?.takeIf { owner.isActive }?.let {
        try { engine.files(it) } catch (_: Exception) { null }
    }
    if (saveDue && owner.isActive && LocalEngineHolder.current() === engine) {
        try { engine.saveResumeData() } catch (_: Exception) { }
    }
    return DeviceFileRead(session, engine, revision, hash, files)
}
