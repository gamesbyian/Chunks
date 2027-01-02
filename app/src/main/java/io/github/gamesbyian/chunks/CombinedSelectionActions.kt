package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.selected
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteTransfer

/** Selection is a view action. Replace with the current shown keys so hidden rows cannot be included by this tap. */
@Composable
internal fun SelectVisibleTransfers(
    controls: CombinedBatchViewControls,
    visible: List<UnifiedTransferObservation>,
    mayShow: () -> Boolean
) {
    val shown = visible.mapTo(linkedSetOf()) { it.key }
    ResponsiveActionGroup(maxColumns = 2) { cell ->
        OutlinedButton(onClick = {
            if (mayShow() && controls.idle && controls.selecting) controls.selected = shown
        }, enabled = shown.isNotEmpty() && controls.selected != shown && controls.idle, modifier = cell.heightIn(min = 48.dp)) {
            Text(tr("combined_selection_actions.select_all_shown", "Select all shown ({count})", shown.size))
        }
        OutlinedButton(onClick = {
            if (controls.idle) controls.toggleSelecting()
        }, enabled = controls.idle, modifier = cell.heightIn(min = 48.dp)) {
            Text(tr("combined_selection_actions.finish_selecting", "Done selecting"))
        }
    }
}

/** What a selection offers, docked under the list so that choosing a card never moves the cards. */
@Composable
internal fun CombinedSelectionActions(
    controls: CombinedBatchViewControls, commands: CombinedListCommands, scope: CombinedListScope, view: CombinedReviewedView,
    visible: List<UnifiedTransferObservation>, clientMove: ClientBatchMoveState, recovery: MutableState<StripItem?>,
    sourcesByEnvironment: Map<EnvironmentId, EnvironmentTransferSnapshot>, serverShown: Boolean, localUsable: Boolean,
    coroutines: kotlinx.coroutines.CoroutineScope, live: () -> CombinedDetailActionScope
) {
    var more by rememberSaveable { mutableStateOf(false) }
    if (controls.selecting) CombinedBatchSection(
        selected = controls.selected,
        more = more, onMore = { more = !more },
        visible = visible.map { it.key }.toSet(),
        labels = scope.labels,
        running = !controls.idle,
        result = controls.batchResult,
        rows = { scope.sources.flatMap { it.transfers } },
        onRemove = commands::removeSelected,
        onClear = { controls.selected = emptySet() },
        onRun = commands::startOrStopSelected
    )
    if (more && controls.selecting && controls.selected.isNotEmpty()) {
        CombinedBatchCollections(controls, scope, view, coroutines)
    }
    if (more && serverShown) CombinedSelectionRecoveryAction(
        scope.server, scope.serverId, controls.selected, visible, !controls.batchRunning, recovery.value, { recovery.value = it }
    ) { expectedServer ->
        val now = live()
        view.sameOwner() && now.serverMayShow && verifiedCombinedLifecycleOwner(now.server, now.serverId) === expectedServer
    }
    if (more && controls.selected.size in 2..8) CombinedTransmissionSelectionRecovery(
        scope.profiles, scope.allowed, sourcesByEnvironment, controls.selected, visible,
        !controls.batchRunning, recovery.value, { recovery.value = it }, onChanged = { scope.protocolSources.reload(it) }
    ) { profile -> view.sameOwner() && scope.ownerCurrent(profile) }
    if ((more && controls.selected.isNotEmpty()) || clientMove.working)
        CombinedClientBatchTools(scope.protocolSources, clientMove, controls, scope.sources, scope.profiles, scope.allowed,
            scope.aliasScopes, scope.ownerCurrent, scope.server.takeIf { serverShown && it?.stale == false }, scope.serverId,
            localUsable, scope.labels, coroutines, onChanged = { touched ->
                scope.reload(scope.profiles.filter { it.id in touched })
                if (scope.serverId?.value in touched) scope.server?.refresh?.invoke()
            }, current = view::mayShow)
}

@Composable
private fun CombinedSelectionRecoveryAction(
    source: CombinedServerSource?,
    environment: EnvironmentId?,
    selection: Set<UnifiedTransferKey>,
    visible: List<UnifiedTransferObservation>,
    enabled: Boolean,
    activity: StripItem?,
    publish: (StripItem?) -> Unit,
    current: (RTorrentRemote) -> Boolean
) {
    if (selection.size !in 2..8 || source == null || environment == null || !source.fullView) return
    val owner = verifiedCombinedLifecycleOwner(source, environment) ?: return
    val lease = source.lifecycle ?: return
    val eligible = visible.asSequence().filter { it.key.environment == environment && it.key in selection }
        .mapNotNull { authenticatedExactRemovalRow(it.key, source, environment) }
        .filter { !it.started && it.metadataPending != true }.sortedBy { it.hash }.toList()
    SelectedRemoteRecovery(owner, eligible, selection, environment.value, lease, enabled && !source.stale,
        activity, publish) { current(owner) }
}

@Composable
private fun CombinedTransmissionSelectionRecovery(
    profiles: List<CombinedReadOnlyProtocolProfile>, allowed: Set<EnvironmentId>,
    sources: Map<EnvironmentId, EnvironmentTransferSnapshot>, selection: Set<UnifiedTransferKey>,
    visible: List<UnifiedTransferObservation>, enabled: Boolean, activity: StripItem?, publish: (StripItem?) -> Unit,
    onChanged: (EnvironmentId) -> Unit, ownerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean
) {
    val environment = selection.first().environment
    if (environment !in allowed || selection.any { it.environment != environment }) return
    val profile = profiles.singleOrNull {
        it.environment == environment && it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.TRANSMISSION &&
            it.operations != null
    } ?: return
    val rows = visible.mapNotNull { observation ->
        val key = observation.key
        if (key !in selection || key.identity.v2 != null || !key.infoHash.matches(V1_TRANSFER_HASH) ||
            observation.started != false || observation.metadataPending == true) return@mapNotNull null
        val path = observation.reportedSaveFolder ?: return@mapNotNull null
        val bytes = observation.sizeBytes ?: return@mapNotNull null
        RemoteTransfer(key.infoHash, observation.originalName, bytes, observation.completedPayloadBytes ?: 0L, false, path)
    }.sortedBy { it.hash }
    SelectedTransmissionRecovery(profile, rows, selection,
        enabled && sources[environment]?.canClaimCompleteLiveInventory == true && ownerCurrent(profile),
        activity, publish, { onChanged(environment) }) { ownerCurrent(profile) }
}

/** Queue priority for the selected jobs, one reviewed change per client. */
@Composable
private fun CombinedBatchQueueControls(
    controls: CombinedBatchViewControls, sources: List<EnvironmentTransferSnapshot>,
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>, protocolAllowed: Set<EnvironmentId>,
    protocolSources: CombinedProtocolSources, protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    localUsable: Boolean, labels: Map<EnvironmentId, String>, scope: kotlinx.coroutines.CoroutineScope,
    current: () -> Boolean
) {
    if (!controls.selecting) return
    val context = LocalContext.current.applicationContext
    CombinedBatchQueuePriority(sources.flatMap { it.transfers }.filter { it.key in controls.selected },
        enabled = !controls.batchRunning && controls.quickRunning == null,
        targets = {
            ProtocolOperationReceipts.install(context)
            batchQueueTargets(protocolProfiles, protocolAllowed, labels, protocolSources.registration, protocolOwnerCurrent,
                if (localUsable) LocalTorrentClient.forApp(context) else null)
        }, labels = labels, scope = scope, current = current, onRunning = { controls.batchRunning = it },
        onDone = { lines, touched ->
            controls.batchResult = lines
            protocolProfiles.filter { it.environment in touched }.forEach { protocolSources.reload(it.environment) }
        })
}

/** What a selection offers besides Start, Stop and Remove, in one place so the screen itself stays small. */
@Composable
private fun CombinedClientBatchTools(
    protocolSources: CombinedProtocolSources,
    state: ClientBatchMoveState, controls: CombinedBatchViewControls, sources: List<EnvironmentTransferSnapshot>,
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>, protocolAllowed: Set<EnvironmentId>,
    aliasScopes: Map<EnvironmentId, String>, protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    server: CombinedServerSource?, serverId: EnvironmentId?, localUsable: Boolean,
    labels: Map<EnvironmentId, String>, scope: kotlinx.coroutines.CoroutineScope,
    onChanged: (Set<String>) -> Unit, current: () -> Boolean
) {
    CombinedBatchQueueControls(controls, sources, protocolProfiles, protocolAllowed, protocolSources,
        protocolOwnerCurrent, localUsable && LocalEngineHolder.current() != null, labels, scope, current)
    CombinedClientBatchMove(state, controls, sources, protocolProfiles, protocolAllowed, aliasScopes,
        protocolOwnerCurrent, server, serverId, localUsable, labels, scope, onChanged, current)
}

/** Batch Copy/Move over every connected client that Details could use for one job. */
@Composable
private fun CombinedClientBatchMove(
    state: ClientBatchMoveState, controls: CombinedBatchViewControls, sources: List<EnvironmentTransferSnapshot>,
    protocolProfiles: List<CombinedReadOnlyProtocolProfile>, protocolAllowed: Set<EnvironmentId>,
    aliasScopes: Map<EnvironmentId, String>, protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    server: CombinedServerSource?, serverId: EnvironmentId?, localUsable: Boolean,
    labels: Map<EnvironmentId, String>, scope: kotlinx.coroutines.CoroutineScope,
    onChanged: (Set<String>) -> Unit, current: () -> Boolean
) {
    val context = LocalContext.current.applicationContext
    val connections = availableMoveTargets(protocolProfiles, protocolAllowed, aliasScopes, protocolOwnerCurrent) +
        addOnlyMoveTargets(protocolProfiles, protocolAllowed, aliasScopes, protocolOwnerCurrent) + listOfNotNull(
        rTorrentConnection(server, serverId, aliasScopes),
        if (!localUsable) null else ProtocolMoveTarget(EnvironmentSnapshots.LOCAL.value, tr("common.this_device_2", "This device"),
            aliasScopes[EnvironmentSnapshots.LOCAL]) {
            io.github.gamesbyian.chunks.rpc.ClientOperations(LocalTorrentClient.forApp(context, startForExplicitUse = true))
        })
    // The same names as the rest of the list, which tell two accounts with one label apart.
        .map { it.copy(label = labels[EnvironmentId(it.id)]?.withoutRemotePrefix() ?: it.label) }
    // Like Start and Stop, the whole selection counts, including rows the current view hides.
    val jobs = if (!controls.selecting) emptyList() else sources.flatMap { it.transfers }.filter { it.key in controls.selected }
        .map { ClientBatchJob(it.key, it.displayName, it.started == true) }
    ClientBatchMovePanel(state, jobs, connections, enabled = !controls.batchRunning && controls.quickRunning == null,
        current = current, scope = scope, onRunning = { controls.batchRunning = it }, onChanged = onChanged, read = {
            if (it.id != EnvironmentSnapshots.LOCAL.value) it.createOperations()
            else io.github.gamesbyian.chunks.rpc.ClientOperations(LocalTorrentClient.forApp(context))
        })
    val remotes = connections.filter { it.id != EnvironmentSnapshots.LOCAL.value && !it.addOnly }
    val chosen = if (!controls.selecting) emptyList() else sources.flatMap { it.transfers }.filter { it.key in controls.selected }
    val places = chosen.mapTo(mutableSetOf()) { it.key.environment }
    if (remotes.any { EnvironmentId(it.id) in places }) CombinedBatchRequests(
        chosen.filter { row -> remotes.any { it.id == row.key.environment.value } },
        enabled = !controls.batchRunning && controls.quickRunning == null, connections = { remotes }, scope = scope,
        current = current, onRunning = { controls.batchRunning = it }, onDone = { lines, touched ->
            controls.batchResult = lines
            onChanged(touched)
        })
    if (remotes.any { EnvironmentId(it.id) in places }) CombinedBatchLabels(chosen,
        known = sources.filter { it.environment in places }.flatMap { it.transfers }.flatMap { it.clientLabels.orEmpty() }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key },
        offersCategory = protocolProfiles.any {
            it.environment in places && it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT
        }, enabled = !controls.batchRunning && controls.quickRunning == null, connections = { remotes }, scope = scope,
        current = current, onRunning = { controls.batchRunning = it }, onDone = { lines, touched ->
            controls.batchResult = lines
            onChanged(touched)
        })
}
