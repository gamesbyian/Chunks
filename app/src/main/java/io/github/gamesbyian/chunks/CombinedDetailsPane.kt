package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.combined.CombinedAccess
import io.github.gamesbyian.chunks.combined.CombinedCommandGate
import io.github.gamesbyian.chunks.combined.CombinedPrivacy
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.EnvironmentCapabilities
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.permitsRunControl
import io.github.gamesbyian.chunks.rpc.permitsSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The screen as it was just drawn, for the open transfer. Details reads the same lists, locks and command rules as the
 * rows, so that both always agree on what a client offers.
 */
internal class CombinedDetailsFrame(
    val server: CombinedServerSource?,
    val savedProfiles: List<CombinedSavedProfile>,
    val protocolProfiles: List<CombinedReadOnlyProtocolProfile>,
    val protocolOwnerCurrent: (CombinedReadOnlyProtocolProfile) -> Boolean,
    access: CombinedAccess,
    privacy: CombinedPrivacy,
    val protocolSources: CombinedProtocolSources,
    val sources: List<EnvironmentTransferSnapshot>,
    val sourcesByEnvironment: Map<EnvironmentId, EnvironmentTransferSnapshot>,
    val commands: CombinedCommandGate,
    presentation: CombinedEnvironmentPresentation,
    val inventory: CombinedLocalInventory,
    val batchControls: CombinedBatchViewControls,
    val disclosures: CombinedBrowseDisclosures,
    val removalHost: RemovalHost,
    val detailProbes: CombinedDetailProbeOwner,
    val probeBinding: CombinedDetailProbeOwner.Binding?,
    /** The latest drawn scope, for callbacks that outlive this frame. */
    val latestDetailScope: State<CombinedDetailActionScope>,
    val activityItems: List<StripItem>,
    val openFor: (UnifiedTransferKey) -> (() -> Unit)?,
    val quickStartStop: @Composable (UnifiedTransferObservation, Modifier, Boolean) -> Unit
) {
    val serverId = access.serverId
    val aliasScopes = access.aliasScopes
    val localPrivacy = privacy.local
    val serverPrivacy = privacy.server
    val protocolAllowed = privacy.protocolAllowed
    val serverPrivacyScope = privacy.serverScope
    val protocolPrivacyScopes = privacy.protocolScopes
    val privacyEvidence = privacy.evidence
    val policyRevision = privacy.policyRevision
    val labels = presentation.labels
    val rowLabels = presentation.rowLabels
    val hueFor = presentation.hueFor
}

/** One transfer of any client in full. Nothing here chooses a client: [focusedKey] names it exactly. */
@Composable
internal fun CombinedDetailsFrame.CombinedDetailsPane(
    focusedKey: UnifiedTransferKey,
    detailTarget: CombinedDetailTarget,
    onOpenLocal: () -> Unit,
    onAddToLocal: (() -> Unit)?,
    onConnections: (() -> Unit)?,
    showNavigationFooter: Boolean,
    onRecovery: (StripItem?) -> Unit,
    onOperation: (StripItem?) -> Unit,
    onClientLimitSettings: ((NativeClientSettingsTarget) -> Unit)? = null,
    onSeedingRules: (() -> Unit)? = null,
    showActivityStrip: Boolean = true
) {
    val context = LocalContext.current
    val latestProtocolListings = rememberUpdatedState(protocolSources.listings)
    // The same observed source collection is the only detail authority.
    // Saved servers remain read-only here, even when credentials enabled a
    // manual listing. Never switch sign-in context or reuse a matching hash.
    val details = UnifiedTransferDetails.resolve(
        focusedKey, sources,
        if (focusedKey.environment == EnvironmentSnapshots.LOCAL)
            EnvironmentCapabilities.local() else detailProbes.capabilitySnapshot,
        System.currentTimeMillis()
    )
    val shortClientLabel = when (focusedKey.environment) {
        EnvironmentSnapshots.LOCAL -> tr("common.this_device_2", "This device")
        else -> savedProfiles.firstOrNull { it.id == focusedKey.environment.value }?.shortLabel
            ?: rowLabels[focusedKey.environment]?.withoutRemotePrefix() ?: tr("common.remote_client", "Remote client")
    }
    val verifiedOwner = verifiedCombinedLifecycleOwner(server, serverId)
    val limitSettingsTarget = when {
        focusedKey.environment == serverId && verifiedOwner != null -> NativeClientSettingsTarget.RTorrent(verifiedOwner)
        protocolProfiles.any { it.environment == focusedKey.environment && it.environment in protocolAllowed } ->
            NativeClientSettingsTarget.Saved(focusedKey.environment.value)
        else -> null
    }
    // An Android picker temporarily backgrounds this Activity. The privacy
    // read deliberately hides Details controls while its new epoch loads.
    // Keep the in-flight chooser at the exact route above those controls.
    val mappingProfile = protocolProfiles.singleOrNull {
        it.environment == focusedKey.environment && it.operations != null &&
            it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT
    }
    val mappingOwner: Any? = mappingProfile?.identityWitness
        ?: verifiedOwner.takeIf { focusedKey.environment == serverId }
    val mappingFolderPicker = mappingOwner?.let { owner ->
        val admitted = privacyEvidence?.let {
            if (mappingProfile != null) focusedKey.environment in protocolAllowed else serverPrivacy?.mayShow == true
        }
        key(focusedKey, owner, policyRevision) { rememberRemotePathFolderPicker(admitted) }
    }
    val runDocumentPicker = if (mappingProfile != null && focusedKey.identity.v2 != null)
        key(focusedKey, mappingProfile.identityWitness, policyRevision) {
            rememberRunDocumentPicker(privacyEvidence?.let { focusedKey.environment in protocolAllowed })
        } else null
    val readOnlyProbe = server?.lifecycle?.probe?.takeIf {
        focusedKey.environment == serverId &&
            verifiedOwner != null &&
            serverPrivacy?.mayShow == true &&
            details.readState == TransferDetailReadState.CURRENT
    }
    val stallProbe = server?.lifecycle?.inspectStall?.takeIf {
        focusedKey.environment == serverId &&
            verifiedOwner != null &&
            serverPrivacy?.mayShow == true && !server.stale &&
            details.readState == TransferDetailReadState.CURRENT
    }
    // Reuse the existing exact-account rTorrent Remove control inside
    // canonical Details. It owns separate destructive approval, session
    // readback, uncertain-write latch and non-force ruTorrent data cleanup.
    // This only moves presentation: no new mutation/executor/RPC authority.
    val activeRemoteForRemoval = server?.authenticatedSession as? RTorrentRemote
    val exactRemoteRow = authenticatedExactRemovalRow(focusedKey, server, serverId)
    val canShowExactRemoval = exactRemoteRow != null &&
        serverPrivacy?.mayShow == true && verifiedOwner != null
    val localSource = remember(inventory.localRunning) { LocalEngineHolder.current() }
    val localMoveSession = localSource != null && localPrivacy.mayShow
    val localMoveReadable = localMoveSession &&
        sourcesByEnvironment[EnvironmentSnapshots.LOCAL]?.canClaimCompleteLiveInventory == true
    val localQueueRegistration = if (localMoveSession && focusedKey.environment == EnvironmentSnapshots.LOCAL) {
        inventory.localFrame.entries.singleOrNull {
            it.infoHash.equals(focusedKey.identity.legacyLocator(), ignoreCase = true) &&
                it.verifiedV2Identity == focusedKey.identity.takeIf { id -> id.v2 != null }
        }
            ?.takeIf { it.metadataKnown && !it.identityUnresolved && it.nativeReviewToken.isNotBlank() }?.nativeReviewToken
    } else null
    val serverMoveSession = focusedKey.environment == serverId && verifiedOwner != null && serverPrivacy?.mayShow == true
    val serverMoveReadable = serverMoveSession &&
        sourcesByEnvironment[focusedKey.environment]?.canClaimCompleteLiveInventory == true
    val moveReceipt = if (focusedKey.infoHash.matches(V1_TRANSFER_HASH))
        ProtocolOperationReceipts.owner.receipt(
            ProtocolOperationReceiptOwner.Key(focusedKey.environment.value, focusedKey.infoHash.lowercase(java.util.Locale.ROOT))
        ) else null
    val renameScope = aliasScopes[focusedKey.environment]?.takeUnless { details.observation?.localIdentityUnresolved == true }
    // Copy/Move uses the shared job-only port, including the device's own
    // engine. The explicit Copy action checks the destination independently.
    val localClientOperations: () -> io.github.gamesbyian.chunks.rpc.ClientOperations = remember(context) {
        { io.github.gamesbyian.chunks.rpc.ClientOperations(LocalTorrentClient.forApp(context)) }
    }
    // As a Move TARGET the device may start its engine: tapping "Copy job to
    // This device" is as explicit as Add. A running engine's list must be live.
    val localTargetOperations: () -> io.github.gamesbyian.chunks.rpc.ClientOperations = remember(context) {
        { io.github.gamesbyian.chunks.rpc.ClientOperations(
            LocalTorrentClient.forApp(context, startForExplicitUse = true)) }
    }
    val localMoveConnection = if (localPrivacy.mayShow)
        ProtocolMoveTarget(EnvironmentSnapshots.LOCAL.value, tr("common.this_device_2", "This device"),
            aliasScopes[EnvironmentSnapshots.LOCAL], ownerCurrent = { latestDetailScope.value.localMayShow },
            createOperations = localTargetOperations) else null
    val localMoveTarget = localMoveConnection?.takeUnless { inventory.localRunning && inventory.localFrame.stale }
    val rtorrentMoveConnection = (server?.authenticatedSession as? RTorrentRemote)?.takeIf {
        serverId != null && serverPrivacy?.mayShow == true && it.addAccountScope() == server?.aliasScope
    }?.let { remote ->
        ProtocolMoveTarget(requireNotNull(serverId).value,
            labels[serverId]?.withoutRemotePrefix() ?: "rTorrent", aliasScopes[serverId],
            connectionWitness = remote, ownerCurrent = {
                latestDetailScope.value.server?.authenticatedSession === remote &&
                    latestDetailScope.value.serverId == serverId && latestDetailScope.value.serverMayShow
            }) {
            io.github.gamesbyian.chunks.rpc.ClientOperations(
                io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(remote))
        }
    }
    val rtorrentMoveTarget = rtorrentMoveConnection?.takeIf { server?.stale == false }
    // Metadata-late Smart Routing Ask: an advisory Move suggestion once the
    // job's real name is known. Read-only; never moves anything by itself.
    val routingPolicy by androidx.compose.runtime.produceState<
        io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore.Policy?>(null, context) {
        value = withContext(Dispatchers.IO) {
            (runCatching { io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore(context).read() }.getOrNull()
                as? io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore.Read.Ready)?.policy
        }
    }
    // A Transfers filter does not change which destination was authenticated.
    val routingSnapshots = sources.associateBy { it.environment }
    fun moveSuggestionFor(targets: List<ProtocolMoveTarget>, fileNames: List<String> = emptyList()): Pair<String, String>? =
        io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion.moveSuggestion(
            routingPolicy, details.observation?.originalName, details.observation?.metadataPending,
            focusedKey.environment.value,
            targets.map { target ->
                // Catalog snapshots already fence old reads by exact profile,
                // authenticated identity, privacy and freshness.
                io.github.gamesbyian.chunks.model.SmartRoutingPreview.Destination(
                    target.id, label = target.label,
                    live = routingSnapshots[EnvironmentId(target.id)]
                        ?.canClaimCompleteLiveInventory == true,
                    acceptsAdd = true, placeKnown = true
                )
            },
            fileNames, sizeBytes = details.observation?.sizeBytes
        )?.let { it.environmentId to it.basis }
    val protocolMoveTargets = availableMoveTargets(protocolProfiles, protocolAllowed, aliasScopes, protocolOwnerCurrent)
    val addOnlyTargets = addOnlyMoveTargets(protocolProfiles, protocolAllowed, aliasScopes, protocolOwnerCurrent)
    val moveConnections = (protocolMoveTargets + addOnlyTargets + listOfNotNull(localMoveConnection, rtorrentMoveConnection))
        .associate { it.id to it.connectionWitness }
    // Transmission / qBittorrent / Deluge: the exact typed profile's own
    // write-capable session, through the ONE shared operation workflow.
    val focusedProtocol = protocolProfiles.firstOrNull { it.environment == focusedKey.environment }
        ?.takeIf { it.operations != null && it.environment in protocolAllowed }
    val copyOwner = combinedDetailCopyOwner(details, latestDetailScope, localSource,
        verifiedOwner.takeIf { focusedKey.environment == serverId }, focusedProtocol,
        focusedProtocol?.let { protocolPrivacyScopes[it.environment] }
            ?: serverPrivacyScope.takeIf { focusedKey.environment == serverId },
        protocolOwnerCurrent)
    val focusedProtocolListing = focusedProtocol?.let { profile ->
        protocolSources.listings[profile.environment]?.takeIf { it.witness == profile.identityWitness }
    }
    val biglyRead = protocolProfiles.singleOrNull { it.environment == focusedKey.environment &&
        it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.BIGLYBT &&
        it.environment in protocolAllowed && protocolOwnerCurrent(it) }
    val protocolOperations: (@Composable () -> Unit)? = if (biglyRead != null) ({
        val listing = protocolSources.listings[biglyRead.environment]
        val reports = listing?.biglyReports
        val biglyTargets = (protocolMoveTargets + addOnlyTargets).filter { it.id != biglyRead.id } +
            listOfNotNull(rtorrentMoveTarget, localMoveTarget)
        if (reports != null && listing.witness == biglyRead.identityWitness) {
            val fresh = !listing.loading && !listing.failed && details.readState == TransferDetailReadState.CURRENT
            val job = reports.snapshot.jobs.singleOrNull { it.catalogIdentity?.v1 == focusedKey.infoHash }
            if (job?.reportedDirectory != null && fresh) InSection(DetailsSection.DIAGNOSTICS) { BiglyRegistrationReports(reports, job, biglyRead.aliasScope) {
                protocolOwnerCurrent(biglyRead)
            } }
            if (job?.catalogIdentity?.v1 != null && job.reportedDirectory != null && reports.snapshot.instance != null) InSection(DetailsSection.COPY) {
                BiglyToLocalCopyControl(focusedKey.infoHash, biglyRead, details, { BiglyBtLifecycleClient(reports, job) }) {
                    protocolOwnerCurrent(biglyRead)
                }
            }
            if (job != null && (reports.snapshot.permitsRunControl(job) || reports.snapshot.permitsSelection(job))) {
                var reviewed by remember(biglyRead.identityWitness, reports.snapshot.instance, job.nativeId,
                    job.registeredAt, focusedKey, job.reportedDirectory, TransferPrivacyPolicyStore.revision,
                    TransferPrivacyRuntime.lifecycleRevision) { mutableStateOf(false) }
                if (!reviewed) OnDetailsDashboard {
                    Text(tr("combined_transfers_screen.biglybt_read_only_transfer_start_can_allocate",
                        "BiglyBT · Read-only transfer. Start can allocate files and contact peers. Stop can leave partial files."))
                    OutlinedButton(onClick = { reviewed = true }, enabled = fresh,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("combined_transfers_screen.review_biglybt_controls",
                            "Review BiglyBT controls")) }
                } else {
                    OnDetailsDashboard {
                        Text(tr("combined_transfers_screen.where_available_files_offers_priority_changes_and",
                            "Where available, Files offers priority changes and Skip for files without reported bytes while " +
                            "stopped. Start may allocate files and contact peers. A complete seed can upload to peers. BiglyBT " +
                            "may keep a started job waiting, and can start a waiting one when this one stops."))
                    }
                    val factory = remember(reports, job) {
                        { io.github.gamesbyian.chunks.rpc.ClientOperations(BiglyBtLifecycleClient(reports, job)) }
                    }
                    ProtocolClientOperationsPanel(hash = focusedKey.infoHash, clientLabel = biglyRead.label,
                        sourceClientId = biglyRead.id, sourceGeneration = biglyRead.identityWitness,
                        observedStarted = details.observation?.started, current = fresh,
                        createOperations = factory, onChanged = { protocolSources.reload(biglyRead.environment) },
                        moveTargets = biglyTargets, moveConnections = moveConnections,
                        sourceAliasScope = aliasScopes[focusedKey.environment],
                        isOwnerCurrent = { protocolOwnerCurrent(biglyRead) }, removeHosted = true,
                        onRefreshList = { protocolSources.reload(biglyRead.environment) },
                        listRefreshing = listing.loading, listRefreshFailed = listing.failed)
                }
            } else if (job?.catalogIdentity?.v1 != null && job.reportedDirectory != null && reports.snapshot.instance != null) {
                // Restart, file checks, trackers and stall watches do not depend on the rest of the queue.
                OnDetailsDashboard { Text(tr("combined_transfers_screen.biglybt_start_stop_and_file_changes_are",
                    "BiglyBT · Start, Stop and file changes are not available for this job while BiglyBT forces, checks or does " +
                    "not fully report it.")) }
                val factory = remember(reports, job) {
                    { io.github.gamesbyian.chunks.rpc.ClientOperations(BiglyBtLifecycleClient(reports, job)) }
                }
                ProtocolClientOperationsPanel(hash = focusedKey.infoHash, clientLabel = biglyRead.label,
                    sourceClientId = biglyRead.id, sourceGeneration = biglyRead.identityWitness,
                    observedStarted = details.observation?.started, current = fresh,
                    createOperations = factory, onChanged = { protocolSources.reload(biglyRead.environment) },
                    moveTargets = biglyTargets, moveConnections = moveConnections,
                    sourceAliasScope = aliasScopes[focusedKey.environment],
                    isOwnerCurrent = { protocolOwnerCurrent(biglyRead) }, removeHosted = true,
                    onRefreshList = { protocolSources.reload(biglyRead.environment) },
                    listRefreshing = listing.loading, listRefreshFailed = listing.failed)
            } else OnDetailsDashboard { Text(tr("combined_transfers_screen.biglybt_read_only_transfer_biglybt_did_not",
                "BiglyBT · Read-only transfer. BiglyBT did not fully report this job.")) }
        }
    }) else ariaDetailsControls(focusedKey,
        protocolProfiles, protocolAllowed, protocolSources, protocolOwnerCurrent,
        details.observation?.started, details.readState == TransferDetailReadState.CURRENT) ?: focusedProtocol?.let { profile ->
        controls@{
            val registration = details.observation?.qbittorrentRegistration
            if (focusedKey.identity.v2 != null && profile.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT) {
                if (registration != null && registration.identity == focusedKey.identity &&
                    details.readState == TransferDetailReadState.CURRENT &&
                    focusedProtocolListing?.snapshot?.canClaimCompleteLiveInventory == true) {
                    QBittorrentRegistrationPanel(profile, registration, details.observation?.started,
                        waiting = details.observation?.let { it.waitingToDownload || it.waitingToSeed } == true,
                        metadataPending = details.observation?.metadataPending == true,
                        documentPicker = runDocumentPicker,
                        lookupActive = details.observation?.qbittorrentLookupActive == true,
                        refresh = { protocolSources.reload(profile.environment) },
                        copyOwner = copyOwner, folderPicker = mappingFolderPicker,
                        others = protocolMoveTargets.filter { it.id != profile.id } + listOfNotNull(rtorrentMoveTarget)) {
                        latestDetailScope.value.focus == focusedKey && protocolOwnerCurrent(profile) &&
                            latestProtocolListings.value[profile.environment]?.let {
                                val snapshot = it.snapshot
                                it.witness == profile.identityWitness && !it.loading && !it.failed &&
                                    snapshot?.canClaimCompleteLiveInventory == true &&
                                    snapshot.transfers.singleOrNull { row -> row.key == focusedKey }
                                        ?.qbittorrentRegistration == registration
                            } == true
                    }
                    InSection(DetailsSection.COPY) {
                        FullIdentityJobMove(profile.id, profile.label, aliasScopes[profile.environment], registration.identity,
                            { profile.operations?.invoke()?.client as? io.github.gamesbyian.chunks.rpc.FullIdentityJobPort },
                            protocolMoveTargets + listOfNotNull(localMoveTarget), current = true,
                            onChanged = { protocolSources.reload(profile.environment) }) {
                            protocolOwnerCurrent(profile)
                        }
                    }
                    InSection(DetailsSection.SPEED) {
                        ProtocolSeedingExplanation(registration.identity.storedIdentity(), shortClientLabel, profile.id) {
                            val client = profile.operations?.invoke()?.client
                                as? io.github.gamesbyian.chunks.rpc.QBittorrentClient ?: return@ProtocolSeedingExplanation null
                            loadReportedSeedingFacts(context, profile.id, registration, client)
                        }
                    }
                    InSection(DetailsSection.FILES) {
                        FullIdentityFinishInOrder(profile.id, profile.label, registration,
                            { profile.operations?.invoke()?.client
                                as? io.github.gamesbyian.chunks.rpc.QBittorrentClient },
                            details.readState == TransferDetailReadState.CURRENT,
                            { protocolSources.reload(profile.environment) }) { protocolOwnerCurrent(profile) }
                    }
                    FullIdentityJobRemove(profile.id, profile.label, registration.identity,
                        { profile.operations?.invoke()?.client as? io.github.gamesbyian.chunks.rpc.FullIdentityJobPort },
                        current = true, onChanged = { protocolSources.reload(profile.environment) }, removeHosted = true) {
                        protocolOwnerCurrent(profile)
                    }
                }
                return@controls
            }
            // Read progress regardless of identity witness, so a read in
            // flight is never shown as an idle refresh control.
            val rawProtocolListing = protocolSources.listings[profile.environment]
            val protocolTargets = protocolMoveTargets.filter { it.id != profile.id } +
                listOfNotNull(rtorrentMoveTarget, localMoveTarget)
            ProtocolClientOperationsPanel(
                hash = focusedKey.infoHash,
                clientLabel = profile.label,
                removeHosted = true,
                sourceClientId = profile.id,
                transferName = details.observation?.originalName,
                observedStarted = details.observation?.started,
                waitingForDownload = details.observation?.waitingToDownload == true,
                waitingToSeed = details.observation?.waitingToSeed == true,
                unfinished = details.observation?.progressPpm?.let { it < 1_000_000 } == true,
                current = details.readState == TransferDetailReadState.CURRENT &&
                    focusedProtocolListing?.snapshot?.canClaimCompleteLiveInventory == true &&
                    focusedKey.infoHash.matches(V1_TRANSFER_HASH),
                createOperations = requireNotNull(profile.operations),
                onChanged = { protocolSources.reload(profile.environment) },
                // Only where a fresh list can make these controls current again:
                // an out-of-date, offline, failed or still-loading read. Never for
                // a job that a complete list no longer shows, a locked client or
                // an inventory the client cannot report completely.
                onRefreshList = if (focusedKey.infoHash.matches(V1_TRANSFER_HASH) &&
                    (details.readState == TransferDetailReadState.STALE ||
                        details.readState == TransferDetailReadState.OFFLINE ||
                        rawProtocolListing?.failed == true || rawProtocolListing?.loading == true))
                    ({ protocolSources.reload(profile.environment) }) else null,
                listRefreshing = rawProtocolListing?.loading == true,
                listRefreshFailed = rawProtocolListing?.failed == true,
                reviewedQueueReadPending = {
                    latestDetailScope.value.focus == focusedKey && protocolOwnerCurrent(profile) &&
                        CombinedProtocolRefreshPolicy.hasPendingReadOf(latestProtocolListings.value[profile.environment],
                            profile.identityWitness, focusedKey, System.currentTimeMillis())
                },
                moveTargets = protocolTargets + addOnlyTargets,
                moveConnections = moveConnections,
                suggestedTarget = moveSuggestionFor(protocolTargets),
                routingMetadataPending = details.observation?.metadataPending,
                suggestForFiles = { names -> moveSuggestionFor(protocolTargets, names) },
                sourceAliasScope = aliasScopes[focusedKey.environment],
                sourceGeneration = profile.identityWitness,
                canReconcile = focusedProtocolListing?.snapshot?.canClaimCompleteLiveInventory == true,
                observedDownloadDirectory = details.observation?.reportedSaveFolder,
                isOwnerCurrent = { protocolOwnerCurrent(profile) },
                remoteFolderPicker = mappingFolderPicker,
                copyOwner = copyOwner,
                recoveryActivity = onRecovery,
                operationActivity = onOperation
            )
            if (focusedKey.infoHash.matches(V1_TRANSFER_HASH)) {
                val createOperations = requireNotNull(profile.operations)
                InSection(DetailsSection.COPY) {
                    ClientToLocalCopyControl(focusedKey.infoHash, profile, details, { createOperations().client }) {
                        protocolOwnerCurrent(profile)
                    }
                    LocalToClientFillControl(focusedKey.infoHash, profile, details, { createOperations().client }) {
                        protocolOwnerCurrent(profile)
                    }
                    ServerToServerFillControl(focusedKey.identity, profile.label, profile.host, profile.identityWitness,
                        current = details.readState == TransferDetailReadState.CURRENT,
                        complete = details.observation?.progressPpm == 1_000_000,
                        others = protocolTargets.filter { it.id != EnvironmentSnapshots.LOCAL.value },
                        createClient = { createOperations().client }) { protocolOwnerCurrent(profile) }
                }
                InSection(DetailsSection.SPEED) {
                    ProtocolSeedingExplanation(focusedKey.infoHash, shortClientLabel, profile.id) {
                        loadProtocolSeedingFacts(context, profile.id, focusedKey.infoHash, createOperations().client)
                    }
                }
            }
        }
    }
    Column(Modifier.fillMaxSize().testTag("transfers-detail-pane")) {
    Box(Modifier.weight(1f)) {
    UnifiedTransferDetailPanel(
        detail = details,
        connection = (protocolMoveTargets + listOfNotNull(rtorrentMoveConnection)).firstOrNull { it.id == focusedKey.environment.value }
            ?: biglyRead?.let { profile -> biglyReadConnection(profile, protocolSources, focusedKey.infoHash) { protocolOwnerCurrent(profile) } },
        privateOwnerScope = renameScope,
        naming = if (renameScope == null || details.observation?.aliasOwner != focusedKey) null else ({ transfer ->
            val media by io.github.gamesbyian.chunks.media.rememberTransferMedia(
                io.github.gamesbyian.chunks.media.MediaTransferKey.of(transfer.key), transfer.originalName)
            TransferNaming(
                originalName = transfer.originalName, hash = rowKeyText(transfer.key),
                alias = transfer.displayName.takeIf { it != transfer.originalName },
                onSave = { value ->
                    // Chunks display alias for this exact owner scope + hash only.
                    runCatching { TransferAliasStore(context).save(renameScope, transfer.key.storedIdentity(), value) }
                        .getOrDefault(false)
                },
                identifiedSuggestions = identifiedMediaNameSuggestions(media.assignment, transfer.originalName))
        }),
        environmentLabel = shortClientLabel,
        limitOptions = {
            TransferLimitOptions(
                local = focusedKey.environment == EnvironmentSnapshots.LOCAL,
                clientLabel = shortClientLabel,
                onClientSettings = limitSettingsTarget?.let { target ->
                    onClientLimitSettings?.let { open -> { open(target) } }
                },
                onSeedingRules = onSeedingRules
            )
        },
        environmentHue = hueFor(focusedKey.environment),
        exactEnvironmentLabel = labels[focusedKey.environment]?.withoutRemotePrefix(),
        onBack = { detailTarget.close() },
        removal = { transfer, cell -> HostedRemoveControl(removalHost, transfer, cell, compact = true) },
        removing = removalChoosing(focusedKey, removalHost.asking(focusedKey)),
        // Local and rTorrent use the list's own command. Other clients bring theirs, with their queue review.
        startStop = if (focusedKey.environment == EnvironmentSnapshots.LOCAL || focusedKey.environment == serverId)
            ({ transfer, cell -> quickStartStop(transfer, cell, true) }) else null,
        startStopResult = listOfNotNull(details.observation?.takeIf { details.readState == TransferDetailReadState.CURRENT &&
            (focusedKey.environment == EnvironmentSnapshots.LOCAL || focusedKey.environment == serverId) }?.let(commands::blocked)) +
            batchControls.quickResults[focusedKey].orEmpty(),
        // A Remove's outcome is retained after its job leaves the list (incomplete or
        // uncertain deletions must stay visible), so Details keeps showing it.
        localOperations = if (focusedKey.environment == EnvironmentSnapshots.LOCAL &&
            localPrivacy?.mayShow != false &&
            (details.readState == TransferDetailReadState.CURRENT || (moveReceipt != null && localMoveSession) ||
                localQueueRegistration != null ||
                LocalDetailsRuns.outcomes[focusedKey.storedIdentity()] != null)) ({
            val current = details.readState == TransferDetailReadState.CURRENT
            DetailsColumn {
                if (focusedKey.identity.v2 != null && localSource != null && localQueueRegistration != null) {
                    InSection(DetailsSection.PRIORITY) {
                        LocalVerifiedQueueOrder(focusedKey, localQueueRegistration, localSource,
                            details.observation, copyOwner, current && !inventory.localFrame.stale && localMoveReadable)
                    }
                }
                if (localSource != null && copyOwner != null) {
                    LocalStartReceiptReview(focusedKey, details.observation?.localRegistration, localSource,
                        copyOwner, current && !inventory.localFrame.stale)
                }
                if (current && details.observation?.started == true && details.observation.metadataPending == false)
                    LocalRunningRecheck()
                if (current && !inventory.localFrame.stale && details.observation?.started == false && localSource != null) {
                    val row = requireNotNull(details.observation)
                    val token = row.localRegistration
                    val place = row.reportedSaveFolder
                    if (!token.isNullOrBlank() && !place.isNullOrBlank() && row.key == focusedKey) {
                        localRecheckOwner(row)?.let { recheckOwner ->
                            LocalStoppedRecheckControl(recheckOwner) {
                                if (LocalEngineHolder.current() !== localSource) null else localSource.recheckDetail(row)
                            }
                        }
                        val owner = io.github.gamesbyian.chunks.engine.LocalFolderOwner(focusedKey.identity, token, place)
                        val locator = focusedKey.identity.legacyLocator()
                        androidx.compose.runtime.key(localSource, focusedKey, token) {
                            val history = remember(context) {
                                io.github.gamesbyian.chunks.engine.LocalFolderHistory { context.noBackupFilesDir }
                            }
                            InSection(DetailsSection.STORAGE) {
                                SettingsCard {
                                LocalFolderHistoryReview(history, owner, localSource)
                                LocalPendingReattachmentRecovery(owner) {
                                    if (LocalEngineHolder.current() === localSource) EngineLocalDetailsPort(localSource) else null
                                }
                                LocalRenamedFileReview(locator, copyOwner, owner) {
                                    if (LocalEngineHolder.current() === localSource) EngineLocalDetailsPort(localSource) else null
                                }
                                LocalFileRename(locator, owner) {
                                    if (LocalEngineHolder.current() === localSource) EngineLocalDetailsPort(localSource) else null
                                }
                                LocalMovedFolderRecovery(locator, find = { roots, cancelled ->
                                    if (LocalEngineHolder.current() !== localSource) null
                                    else localSource.findFolder(locator, roots, cancelled, owner,
                                        localRecoveryClues(context.applicationContext, focusedKey, row.displayName, roots))
                                }, rebind = { candidate ->
                                    if (LocalEngineHolder.current() !== localSource) null
                                    else history.switch(candidate, copied = false) {
                                        localSource.rebindMovedFolder(locator, candidate)
                                    }
                                })
                                LocalPayloadRelocation(locator, copy = { to, cancelled, progress ->
                                    if (LocalEngineHolder.current() !== localSource) null
                                    else history.copy(owner, to) {
                                        localSource.copyReviewedPayload(locator, to, cancelled, progress, owner)
                                    }
                                }, switch = { made ->
                                    if (LocalEngineHolder.current() !== localSource) null
                                    else history.switch(made.candidate, copied = true) { localSource.switchToCopy(made) }
                                }, removeOriginals = { made ->
                                    if (LocalEngineHolder.current() !== localSource) null
                                    else history.remove(made) { localSource.removeOriginalFiles(made) }
                                })
                                }
                            }
                        }
                    }
                }
                if (current && !inventory.localFrame.stale && details.observation?.started == false) {
                    InSection(DetailsSection.STORAGE) {
                        LocalForeignPartialStartRecovery(focusedKey.identity.legacyLocator(), copyOwner, details.observation)
                    }
                }
                // Full Details parity with server jobs: files & priorities and Remove.
                LocalDetailsOperations(focusedKey.infoHash, current = current, stale = inventory.localFrame.stale,
                    outcomeKey = focusedKey.storedIdentity(), removeHosted = true,
                    copyOwner = copyOwner, reviewedRegistration = details.observation)
                // Job-only Copy/Move to another connected client through the same
                // shared receipt; Local lifecycle/files/Remove above stay authoritative.
                val outbound = protocolMoveTargets + listOfNotNull(rtorrentMoveTarget)
                // A queue command temporarily invalidates inventory. Keep its exact-session
                // host and registration-scoped result across that refresh, even after settlement.
                if (focusedKey.identity.v2 != null && localMoveSession) InSection(DetailsSection.COPY) { FullIdentityJobMove(
                    EnvironmentSnapshots.LOCAL.value, tr("common.this_device", "this device"),
                    aliasScopes[EnvironmentSnapshots.LOCAL], focusedKey.identity,
                    { localClientOperations().client as? io.github.gamesbyian.chunks.rpc.FullIdentityJobPort },
                    outbound, current = current && localMoveReadable, onChanged = {}) {
                    latestDetailScope.value.focus == focusedKey && latestDetailScope.value.localMayShow &&
                        LocalEngineHolder.current() === localSource
                } }
                val unfinishedMove = rememberUnfinishedClientMove(EnvironmentSnapshots.LOCAL.value, focusedKey.infoHash)
                val legacyQueueRegistration = localQueueRegistration.takeIf { focusedKey.identity.v2 == null }
                if (legacyQueueRegistration != null || (localMoveSession && moveReceipt != null) ||
                    (localMoveReadable && current && ((outbound + addOnlyTargets).isNotEmpty() || unfinishedMove))) {
                    ProtocolClientOperationsPanel(
                        hash = focusedKey.infoHash,
                        clientLabel = tr("common.this_device", "this device"),
                        sourceClientId = EnvironmentSnapshots.LOCAL.value,
                        observedStarted = details.observation?.started,
                        current = current && localMoveReadable && focusedKey.infoHash.matches(V1_TRANSFER_HASH),
                        createOperations = localClientOperations,
                        onChanged = {},
                        moveTargets = outbound + addOnlyTargets,
                        moveConnections = moveConnections,
                        moveOnly = true,
                        operationActivity = onOperation,
                        localQueueGeneration = legacyQueueRegistration,
                        routingRegistration = details.observation?.let { row ->
                            val token = row.localRegistration
                            val place = row.reportedSaveFolder
                            if (token != null && place != null && row.key == focusedKey && focusedKey.identity.v2 == null)
                                io.github.gamesbyian.chunks.rpc.LocalJobRegistration(token, place) else null
                        },
                        suggestedTarget = moveSuggestionFor(outbound),
                        routingMetadataPending = details.observation?.metadataPending,
                        suggestForFiles = { names -> moveSuggestionFor(outbound, names) },
                        sourceAliasScope = aliasScopes[focusedKey.environment],
                        sourceGeneration = EnvironmentSnapshots.LOCAL.value,
                        canReconcile = localMoveReadable,
                        isOwnerCurrent = {
                            latestDetailScope.value.focus == focusedKey && latestDetailScope.value.localMayShow &&
                                LocalEngineHolder.current() === localSource
                        }
                    )
                }
            }
        }) else null,
        exactServerOperations = if (canShowExactRemoval ||
            (serverMoveSession && moveReceipt != null)) ({
            val owner = requireNotNull(server)
            val mutation = requireNotNull(owner.lifecycle)
            val boundRemote = requireNotNull(activeRemoteForRemoval)
            val boundRow = exactRemoteRow
            val operationsStale = owner.stale ||
                details.readState != TransferDetailReadState.CURRENT ||
                sourcesByEnvironment[focusedKey.environment]
                    ?.canClaimCompleteLiveInventory != true
            DetailsColumn {
                if (canShowExactRemoval && boundRow != null) {
                    RemoteHashRecheckControl(
                        remote = boundRemote, transfer = boundRow,
                        aliasScope = owner.aliasScope,
                        snapshotStale = operationsStale, mainView = owner.fullView,
                        onMutationStarted = mutation.begin, onSettled = mutation.settled
                    )
                    // The SAME exact authenticated adapter and lease. File
                    // reads are explicit, bounded and privacy-gated; the
                    // already-reviewed existing priority/ordering components
                    // independently verify every consequential write.
                    CanonicalRemoteFilesControls(
                        remote = boundRemote, transfer = boundRow,
                        aliasScope = owner.aliasScope,
                        snapshotStale = operationsStale,
                        mainView = owner.fullView,
                        snapshotRevision = owner.snapshotRevision,
                        onMutationStarted = mutation.begin,
                        onSettled = mutation.settled,
                        recoveryActivity = onRecovery,
                        recoveryOwnerCurrent = {
                            val live = latestDetailScope.value
                            live.focus == focusedKey && live.serverMayShow && live.serverId == focusedKey.environment &&
                                verifiedCombinedLifecycleOwner(live.server, live.serverId) === boundRemote
                        },
                        retainDuringRefresh = details.readState == TransferDetailReadState.CURRENT ||
                            details.readState == TransferDetailReadState.STALE,
                        files = serverId?.let { RemoteFilesOwner(it.value,
                            labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent", copyOwner,
                            details.observation?.displayName) }
                    )
                    // F08.07: the same exact adapter and lease, one read-only peer read on request.
                    val peerClient = remember(boundRemote) {
                        io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(boundRemote)
                    }
                    InSection(DetailsSection.PEERS) {
                        RemotePeerChecks(boundRow.hash,
                            labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                            current = !operationsStale, client = peerClient, copyOwner = copyOwner)
                        RemoteDetailsPeers(boundRow.hash,
                            labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                            current = !operationsStale, client = peerClient)
                    }
                    InSection(DetailsSection.COPY) {
                        LocalToClientFillControl(boundRow.hash,
                            labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                            generation = boundRemote, current = !operationsStale,
                            complete = boundRow.completedBytes == boundRow.sizeBytes, createClient = { peerClient },
                            isOwnerCurrent = { copyOwner?.current() == true }) { boundRemote.peerSource(boundRow.hash) }
                        ServerToServerFillControl(focusedKey.identity,
                            labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent", host = null,
                            generation = boundRemote, current = !operationsStale,
                            complete = boundRow.completedBytes == boundRow.sizeBytes, others = protocolMoveTargets,
                            createClient = { peerClient }) { copyOwner?.current() == true }
                    }
                    InSection(DetailsSection.PEERS) {
                        // F08.12: the same adapter, one read-only tracker read on request.
                        RemoteTrackerStatusCheck(boundRow.hash,
                            labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                            current = !operationsStale, client = peerClient, copyOwner = copyOwner)
                    }
                    RemoteDetailsSources(boundRow.hash,
                        labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                        serverId?.value, current = !operationsStale, client = peerClient,
                        ownerCurrent = { copyOwner?.current() == true })
                    InSection(DetailsSection.PEERS) {
                        RemoteAnnounceControl(boundRow.hash,
                            labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                            focusedKey.environment.value, current = !operationsStale, client = peerClient,
                            ownerCurrent = { copyOwner?.current() == true })
                    }
                    InSection(DetailsSection.DIAGNOSTICS) {
                        RemoteStallControl(boundRow.hash,
                            labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                            focusedKey.environment.value, running = boundRow.started && boundRow.completedBytes < boundRow.sizeBytes,
                            current = !operationsStale, client = peerClient,
                            ownerCurrent = { copyOwner?.current() == true },
                            saved = { RTorrentStallClient.saved(it, focusedKey.environment.value) })
                    }
                    InSection(DetailsSection.PEERS) {
                        // F08.11: rTorrent's list read has no swarm counts; one read-only read on request.
                        RemoteSwarmHealthCheck(boundRow.hash,
                            labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                            current = !operationsStale, client = peerClient, copyOwner = copyOwner)
                    }
                    if (!operationsStale && copyOwner != null) {
                        RTorrentPieceMapPanel(boundRemote, boundRow.hash, boundRow.started) { copyOwner.current() }
                    }
                    InSection(DetailsSection.STORAGE) {
                        // F03.24: the same adapter; the original torrent only through the read-only ruTorrent source export.
                        RemoteFilesOnThisDevice(boundRow.hash,
                            labels[focusedKey.environment]?.withoutRemotePrefix() ?: "rTorrent",
                            clientId = requireNotNull(serverId).value, current = !operationsStale, client = peerClient,
                            metainfo = { boundRemote.readOriginalMetainfo(it) },
                            copyOwner = copyOwner, folderPicker = requireNotNull(mappingFolderPicker))
                    }
                    InSection(DetailsSection.SHARE) {
                        if (!operationsStale) key(serverId, boundRemote, boundRow.hash) {
                            MetainfoReviewSection(
                                infoHash = boundRow.hash, read = { boundRemote.readOriginalMetainfo(boundRow.hash) },
                                enabled = true, reviewTag = ChunksSemantics.DETAILS_RTORRENT_METAINFO_REVIEW,
                                shareTag = null, explainFailure = null, copyOwner = copyOwner,
                                unavailableMessage = tr("combined_transfers_screen.the_connected_rutorrent_source_plugin_did_not",
                                    "The connected ruTorrent Source plugin did not provide a complete .torrent definition for " +
                                    "this transfer.")
                            )
                        }
                        TransferMagnetShareSection(boundRow.hash, boundRow.name, isPrivate = null,
                            enabled = !operationsStale, tag = "chunks.details.rtorrent.share")
                    }
                }
                // Use the exact same Copy/Move receipt controller as the
                // other protocols. Existing rTorrent lifecycle/Remove/Files
                // controls remain authoritative and are never duplicated.
                val unfinishedMove = rememberUnfinishedClientMove(requireNotNull(serverId).value, focusedKey.infoHash)
                val connectedTargets = protocolMoveTargets.filter { it.id != requireNotNull(serverId).value } +
                    listOfNotNull(localMoveTarget)
                if ((((connectedTargets + addOnlyTargets).isNotEmpty() || unfinishedMove) && !operationsStale) ||
                    (moveReceipt != null && serverMoveSession)) {
                    ProtocolClientOperationsPanel(
                        hash = focusedKey.infoHash,
                        clientLabel = labels[requireNotNull(serverId)]?.withoutRemotePrefix() ?: "rTorrent",
                        sourceClientId = serverId.value,
                        observedStarted = details.observation?.started,
                        current = details.readState == TransferDetailReadState.CURRENT &&
                            !operationsStale && focusedKey.infoHash.matches(V1_TRANSFER_HASH),
                        // Stable per bound session: a new adapter per recomposition
                        // would re-read the server session on every list refresh.
                        createOperations = remember(boundRemote) {
                            {
                                io.github.gamesbyian.chunks.rpc.ClientOperations(
                                    io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(boundRemote))
                            }
                        },
                        onChanged = owner.refresh,
                        moveTargets = connectedTargets + addOnlyTargets,
                        moveConnections = moveConnections,
                        moveOnly = true,
                        operationActivity = onOperation,
                        suggestedTarget = moveSuggestionFor(connectedTargets),
                        routingMetadataPending = details.observation?.metadataPending,
                        suggestForFiles = { names -> moveSuggestionFor(connectedTargets, names) },
                        sourceAliasScope = aliasScopes[focusedKey.environment],
                        sourceGeneration = boundRemote.commandGeneration,
                        canReconcile = serverMoveReadable,
                        isOwnerCurrent = {
                            latestDetailScope.value.focus == focusedKey && latestDetailScope.value.serverId == serverId &&
                                latestDetailScope.value.serverMayShow &&
                                verifiedCombinedLifecycleOwner(latestDetailScope.value.server, serverId) === boundRemote
                        }
                    )
                }
                // rTorrent has no native seeding limits; its global throttles still cap uploads.
                val seedingEnvironment = io.github.gamesbyian.chunks.seeding.RemoteSeeding.environmentOf(boundRemote)
                if (seedingEnvironment != null && focusedKey.infoHash.matches(V1_TRANSFER_HASH)) {
                    InSection(DetailsSection.SPEED) {
                        ProtocolSeedingExplanation(focusedKey.infoHash,
                            shortClientLabel, seedingEnvironment) {
                            loadSeedingFacts(context, seedingEnvironment, focusedKey.infoHash,
                                io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(boundRemote), limitsSupported = false)
                        }
                    }
                }
            }
        }) else protocolOperations,
        onOpenOwningList = openFor(focusedKey),
        copyOwner = copyOwner,
        onCheckCapabilities = readOnlyProbe?.let { probe ->
            { detailProbes.requestCapabilities(probeBinding, probe) }
        },
        capabilityCheckInProgress = detailProbes.capabilityInProgress,
        capabilityCheckError = detailProbes.capabilityError,
        onInspectStall = stallProbe?.let { inspect ->
            { detailProbes.requestStall(probeBinding, inspect) }
        },
        stallCheckInProgress = detailProbes.stallInProgress,
        stallReport = detailProbes.stallReport,
        stallCheckError = detailProbes.stallError,
        similar = { transfer ->
            SimilarTransfersHost(transfer.key, { sources },
                environmentLabel = { labels[it] },
                environmentColor = { id -> hueFor(id)?.let { it.displayColor } ?: ChunksColors.Outline },
                onOpen = { key -> detailTarget.open(key) })
        }
    )
    }
    if (showActivityStrip) ActivityStrip(activityItems)
    if (showNavigationFooter) AuthenticatedTransfersFooter(
        optionsOpen = null,
        onTransfers = { detailTarget.close() },
        onAdd = onAddToLocal ?: onOpenLocal,
        onOptions = { detailTarget.close(); disclosures.showingViewOptions = true },
        onConnections = onConnections,
        activeDestination = FooterDestination.TRANSFERS
    )
    }
}
