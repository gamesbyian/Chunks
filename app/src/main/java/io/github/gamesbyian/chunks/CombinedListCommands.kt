package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.ui.semantics.selected
import io.github.gamesbyian.chunks.combined.CombinedBatchIdentity
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.LocalStoppedCheckpointBudget
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * What the person was looking at when an action was offered. An action runs, and its answer is shown, only while that
 * is still what they are looking at. Each check reads the present state, so it may be asked from a worker long after
 * the screen was drawn.
 */
internal class CombinedReviewedView(
    private val identity: CombinedBatchIdentity, private val latest: State<CombinedBatchIdentity>,
    private val policyRevision: Int, private val lifecycleRevision: Int, private val visibilityRevision: Int
) {
    /** The same accounts, sign-in and roster. Enough to record the result of a command that was already sent. */
    fun sameOwner() = latest.value == identity

    /** Also nothing was locked, and no lock setting changed: a new command may be sent. */
    fun mayAct() = sameOwner() && TransferPrivacyPolicyStore.revision == policyRevision &&
        TransferPrivacyRuntime.lifecycleRevision == lifecycleRevision

    /** Also what may be seen did not change: private content may be shown. */
    fun mayShow() = mayAct() && TransferPrivacyRuntime.visibilityRevision == visibilityRevision
}

/** The accounts and rows a command is decided from, captured together when its control was drawn. */
internal class CombinedListScope(
    val sources: List<EnvironmentTransferSnapshot>, val server: CombinedServerSource?, val serverId: EnvironmentId?,
    val labels: Map<EnvironmentId, String>, val rowLabels: Map<EnvironmentId, String>, val aliasScopes: Map<EnvironmentId, String>,
    val profiles: List<CombinedReadOnlyProtocolProfile>, val allowed: Set<EnvironmentId>,
    val protocolSources: CombinedProtocolSources, val ownerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean
) {
    fun typedProfiles(environments: Set<EnvironmentId>) =
        typedLifecycleProfiles(profiles, allowed, environments, protocolSources.registration)
    fun reload(profiles: List<CombinedReadOnlyProtocolProfile>) = profiles.forEach { protocolSources.reload(it.environment) }
}

/**
 * Start, Stop, Remove and file checks of the all-clients list, for one card and for a selection. Both use the same path:
 * exact keys, a gate per client, a readback and no blind retry. It owns which command is running and what it reported;
 * a completion that arrives after the accounts changed is evidence about the earlier owner only and changes nothing here.
 */
internal class CombinedListCommands(
    private val context: Context, private val coroutines: CoroutineScope, private val controls: CombinedBatchViewControls,
    private val capacity: LocalCapacityDialog, private val view: CombinedReviewedView, private val scope: CombinedListScope,
    private val liveServer: () -> CombinedServerSource?
) {
    fun startOrStop(key: UnifiedTransferKey, start: Boolean) {
        val typed = scope.typedProfiles(setOf(key.environment))
        controls.quickRunning = key
        controls.quickResults = controls.quickResults - key
        launch(typed, finished = { controls.quickRunning = null }) {
            val report = lifecycle(setOf(key), start, typed, { scope.rowLabels[it] ?: scope.labels[it] ?: it.value }) {}
            if (view.sameOwner()) controls.quickResults = controls.quickResults + (key to report)
        }
    }

    fun startOrStopSelected(start: Boolean, chosen: Set<UnifiedTransferKey> = controls.selected) {
        if (!controls.idle || !view.mayAct() || controls.selected != chosen || chosen.isEmpty()) return
        val typed = scope.typedProfiles(chosen.mapTo(mutableSetOf()) { it.environment })
        beginBatch()
        launch(typed, finished = ::finishBatch) {
            var unconfirmedLocalStops = 0
            val report = lifecycle(chosen, start, typed, { scope.labels[it] ?: it.value }) { unconfirmedLocalStops++ }
            val warning = LocalStoppedCheckpointBudget.warning(unconfirmedLocalStops).trim()
            if (view.sameOwner()) controls.batchResult = report + listOfNotNull(warning.takeIf { it.isNotEmpty() })
        }
    }

    fun removeSelected(reviewed: List<UnifiedTransferObservation>) {
        val typed = scope.typedProfiles(reviewed.mapTo(mutableSetOf()) { it.key.environment })
        val targets = typedRemoveTargets(typed, scope.labels, scope.ownerCurrent, scope.protocolSources.registration) +
            localRemoveTarget(context) + rtorrentRemoveTarget(liveServer, scope.serverId, "rTorrent")
        beginBatch()
        launch(typed, finished = ::finishBatch) {
            val lines = removeSelectedJobs(context, reviewed, targets, view::sameOwner)
            if (view.sameOwner()) controls.batchResult = lines
        }
    }

    /**
     * Checks one transfer's files from its card. On this device that is the check Details runs, with its shared result; on
     * a remote client it is the batch file check for this one transfer. One request, never repeated.
     */
    fun recheck(row: UnifiedTransferObservation) {
        ProtocolOperationReceipts.install(context)
        if (!controls.idle || !view.mayAct()) return
        if (row.key.environment == EnvironmentSnapshots.LOCAL) {
            val engine = LocalEngineHolder.current() ?: return
            localRecheckOwner(row)?.let { owner ->
                LocalDetailsRuns.recheck(owner) { if (LocalEngineHolder.current() !== engine) null else engine.recheckDetail(row) }
            }
            return
        }
        val connections = (availableMoveTargets(scope.profiles, scope.allowed, scope.aliasScopes, scope.ownerCurrent) +
            listOfNotNull(rTorrentConnection(scope.server, scope.serverId, scope.aliasScopes))).associateBy { it.id }
        controls.quickRunning = row.key
        controls.quickRecheck = true
        controls.quickResults = controls.quickResults - row.key
        coroutines.launch {
            try {
                val lines = BatchRequests.checkOne(row, connections, view::mayAct)
                if (view.mayAct()) controls.quickResults = controls.quickResults + (row.key to lines)
            } finally {
                controls.quickRunning = null
                controls.quickRecheck = false
                if (row.key.environment == scope.serverId) scope.server?.refresh?.invoke()
                else scope.protocolSources.reload(row.key.environment)
            }
        }
    }

    private fun beginBatch() {
        controls.batchRunning = true
        controls.batchResult = emptyList()
    }

    private fun finishBatch() {
        controls.selected = emptySet()
        controls.batchRunning = false
    }

    private fun launch(typed: List<CombinedReadOnlyProtocolProfile>, finished: () -> Unit, run: suspend () -> Unit) {
        ProtocolOperationReceipts.install(context)
        coroutines.launch {
            // Dispatch may be queued behind a server or account switch.
            if (!view.sameOwner()) return@launch
            try { run() } finally {
                if (view.sameOwner()) {
                    finished()
                    scope.reload(typed)
                }
            }
        }
    }

    private suspend fun lifecycle(chosen: Set<UnifiedTransferKey>, start: Boolean, typed: List<CombinedReadOnlyProtocolProfile>,
                                  label: (EnvironmentId) -> String, localStopUnconfirmed: () -> Unit): List<String> {
        val queueResults = mutableListOf<String>()
        val report = describeCombinedBatchSafely(label) {
            runCombinedLifecycle(chosen, start, scope.sources, scope.server?.lifecycle, scope.serverId,
                serverSource = scope.server,
                localStart = capacity.startHandler(context, chosen, queueResults, view::sameOwner),
                reviewStillCurrent = view::sameOwner,
                onLocalStopCheckpointUnconfirmed = { localStopUnconfirmed() },
                typed = combinedTypedLifecycle(typed, scope.sources, ProtocolOperationReceipts.owner,
                    { view.sameOwner() && scope.ownerCurrent(it) }, scope.protocolSources.registration))
        }
        return report + queueResults
    }
}

/** The signed-in rTorrent as a connection, only while it is the account this list shows. */
internal fun rTorrentConnection(server: CombinedServerSource?, serverId: EnvironmentId?, aliasScopes: Map<EnvironmentId, String>):
    ProtocolMoveTarget? {
    val remote = (server?.authenticatedSession as? RTorrentRemote)?.takeIf { it.addAccountScope() == server.aliasScope }
    return if (remote == null || serverId == null) null else ProtocolMoveTarget(serverId.value, "rTorrent", aliasScopes[serverId],
        connectionWitness = remote) {
        io.github.gamesbyian.chunks.rpc.ClientOperations(io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(remote))
    }
}
