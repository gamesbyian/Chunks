package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.connections.ConnectionUiState
import io.github.gamesbyian.chunks.connections.RemoteConnectionEffects
import io.github.gamesbyian.chunks.connections.WantedAccount
import io.github.gamesbyian.chunks.connections.rememberRemoteConnection
import io.github.gamesbyian.chunks.remote.rememberRemoteListViewState
import io.github.gamesbyian.chunks.add.AddRoutingTarget
import io.github.gamesbyian.chunks.add.rememberAddRouting
import io.github.gamesbyian.chunks.add.AddWorkflow
import io.github.gamesbyian.chunks.shell.rememberAppNavigation
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferCatalog
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient
import io.github.gamesbyian.chunks.model.TorrentIdentityHandoff
import io.github.gamesbyian.chunks.model.CollectionMembershipFilter
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.model.ManualCollectionPager
import io.github.gamesbyian.chunks.model.TransferFilter
import io.github.gamesbyian.chunks.model.TransferOrder
import io.github.gamesbyian.chunks.model.TransferSortOrdering
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.PublicTrackerHandoff
import io.github.gamesbyian.chunks.engine.FinishInOrderRunner
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteSmartConnect
import io.github.gamesbyian.chunks.rpc.connectVerifiedRTorrent
import io.github.gamesbyian.chunks.rpc.verifiedLiveProgress
import io.github.gamesbyian.chunks.rpc.verifiedSavedProfileMainInventory
import io.github.gamesbyian.chunks.rpc.RemoteProviderCatalog
import io.github.gamesbyian.chunks.rpc.RemoteFile
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteQueueActivityContext
import io.github.gamesbyian.chunks.snapshots.SnapshotInventoryExportScreen
import io.github.gamesbyian.chunks.snapshots.SnapshotFilePriorities
import io.github.gamesbyian.chunks.snapshots.SnapshotSettingsCapture
import io.github.gamesbyian.chunks.snapshots.SnapshotRemotePriorityComparison
import io.github.gamesbyian.chunks.snapshots.AndroidSnapshotRestoreJournalStore
import io.github.gamesbyian.chunks.snapshots.SnapshotRemoteDefinitionRestore
import io.github.gamesbyian.chunks.snapshots.SnapshotRemoteBatchStoppedRestore
import io.github.gamesbyian.chunks.snapshots.SnapshotRemotePriorityApply
import io.github.gamesbyian.chunks.snapshots.applyRemoteSnapshotAlias
import io.github.gamesbyian.chunks.snapshots.SnapshotDocumentInspectScreen
import io.github.gamesbyian.chunks.snapshots.SnapshotRestorePreviewPanel
import io.github.gamesbyian.chunks.snapshots.SnapshotRestoreTarget
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.privacy.LocalTransferPrivacyGate
import io.github.gamesbyian.chunks.privacy.GatedProtocolAdd
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyGate
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

// Local aliases for the shared ChunksColors tokens (see ChunksTheme.kt).
// Panels filled with an accent always carry Ink (near-black) text.
internal val Ink get() = ChunksColors.OnAccent
internal val Cream get() = ChunksColors.Background
internal val Lilac get() = ChunksColors.Purple
internal val Lime get() = ChunksColors.Green
internal val Coral get() = ChunksColors.Orange
internal val Blue get() = ChunksColors.Cyan

internal const val SAVED_DOCUMENT_REVIEW = "chunks.add.document-review-present"
internal val INTERRUPTED_DOCUMENT_REVIEW: String get() =
    tr("main_activity.android_restarted_chunks_check_transfers_then_reopen",
        "Android restarted Chunks. Check Transfers, then reopen the .torrent to review it again.")

class MainActivity : ComponentActivity() {
    // Retained across Activity recreation, never persisted on process death.
    private val localAddAttemptOwner: LocalAddAttemptOwner by viewModels()
    private val remoteSessionOwner: RemoteSessionOwner by viewModels()
    private fun accept(intent: Intent?) {
        val create = io.github.gamesbyian.chunks.create.SharedCreateDocument.fromIntent(intent)
        if (create != null) {
            localAddAttemptOwner.offerCreate(create)
            return
        }
        val candidate = ExternalAddSource.fromIntent(intent)
        logIntake(intent, candidate)
        localAddAttemptOwner.offerAdd(candidate)
    }

    /**
     * #1786 diagnostics: `adb logcat -s ChunksIntake` separates a refused handoff from a
     * crash or lost task. Fixed action/MIME/scheme categories and outcome only,
     * never untrusted raw MIME or URI scheme, full URI, display name, magnet,
     * tracker or file content.
     */
    private fun logIntake(intent: Intent?, candidate: ExternalAddSource?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND) return
        val outcome = when (candidate) {
            null -> "refused"
            is ExternalAddSource.TorrentDocument -> "document"
            is ExternalAddSource.Magnet -> "magnet"
            is ExternalAddSource.TorrentLink -> "link"
        }
        runCatching {
            android.util.Log.i("ChunksIntake", "action=" + action.substringAfterLast('.') +
                " type=" + IntakeDiagnosticLabels.mime(intent.type) +
                " scheme=" + IntakeDiagnosticLabels.scheme(intent.data?.scheme) +
                " outcome=" + outcome + " task=" + taskId)
        }
    }

    private val intakeToken = Any()
    private val credentialActions = RemoteCredentialActionQueue()

    override fun onDestroy() {
        val finished = isFinishing && !isChangingConfigurations && credentialActions.isSettled() &&
            io.github.gamesbyian.chunks.discovery.IntakeEdits.settled()
        super.onDestroy()
        LocalIntakeContinuation.closed(applicationContext, intakeToken, finished)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LocalIntakeContinuation.opened(intakeToken)
        io.github.gamesbyian.chunks.exports.SaveFile.reattach(this, savedInstanceState != null)
        // A possible typed remote write that outlived the previous process stays unresolved.
        ProtocolOperationReceipts.install(applicationContext)
        // Read before the first frame so a saved light theme never flashes dark.
        AppearancePreferences.initialize(applicationContext)
        // An Android share is a one-shot event. After an Activity recreation,
        // the original launch Intent is still attached to this Activity, but
        // its source may already have been consumed or superseded. Replaying
        // it would re-open an old Add review and overwrite a newer draft.
        // Genuine new shares still enter through onNewIntent().
        if (savedInstanceState == null) {
            accept(intent)
        } else if (savedInstanceState.getBoolean(SAVED_DOCUMENT_REVIEW) &&
            !localAddAttemptOwner.hasDocumentReview()) {
            localAddAttemptOwner.sharedTorrentError.value = INTERRUPTED_DOCUMENT_REVIEW
        }
        setContent {
            ChunksTheme(AppThemePreference.current, window = window) {
                // One process-wide media controller for rows, details and settings alike.
                val mediaController = androidx.compose.runtime.remember {
                    io.github.gamesbyian.chunks.media.ChunksMedia.get(applicationContext).controller
                }
                androidx.compose.runtime.CompositionLocalProvider(
                    LocalRequestedClientSetting provides androidx.compose.runtime.remember { mutableStateOf<String?>(null) },
                    io.github.gamesbyian.chunks.media.LocalTransferMediaController provides mediaController,
                    // Staging alone is enough: the app opens the Local review for an unconsumed handoff.
                    LocalCopyToDevice provides { magnet, scope ->
                        localAddAttemptOwner.handoff.stage(magnet, privacyScope = scope)
                    }
                ) {
                // The full-inventory media witness lives for the whole activity content, so
                // Details, Options, Add and Connections no longer cancel offscreen lookups
                // (#1453). The canonical Transfers source feeds it; a privacy lifecycle or
                // policy generation change revokes it until the next fresh feed.
                io.github.gamesbyian.chunks.media.ProvideMediaInventoryHost(
                    // Snapshot-read inside the host's effect, never in this composition: a
                    // foreground/background or policy revision must not recompose the whole app.
                    privacyEpoch = {
                        "${TransferPrivacyRuntime.lifecycleRevision}/" +
                            "${io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision}"
                    }
                ) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ExploreChunksHost(incomingAdd = localAddAttemptOwner.incomingDelivery != null) {
                        InPlaceTextSelection { ChunksApp(localAddAttemptOwner, remoteSessionOwner, credentialActions) }
                    }
                }
                }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // A restored task may explain why its document review is missing. The
        // marker carries neither the source nor authority to reopen or submit it.
        if (localAddAttemptOwner.hasDocumentReview())
            outState.putBoolean(SAVED_DOCUMENT_REVIEW, true)
    }

    override fun onStart() {
        super.onStart()
        TransferPrivacyRuntime.onForeground()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                TransferObservationHistoryStore(applicationContext).pruneExpired()
            } catch (_: IllegalStateException) {
                android.util.Log.w("ChunksHistory", "Saved observation expiry could not be confirmed")
            }
            try {
                TransferSpeedHistoryStore(applicationContext).pruneExpired()
            } catch (_: IllegalStateException) {
                android.util.Log.w("ChunksHistory", "Saved speed sample expiry could not be confirmed")
            }
        }
    }

    override fun onStop() {
        TransferPrivacyRuntime.onBackground()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        accept(intent)
    }


}

internal data class VerifiedConnectionNotice(val label: String, val saved: Boolean?)

/**
 * #2302/#1786 handoff trace: fixed stage tokens only, never a URI, name, magnet or content. Separates
 * "never claimed", "claimed but held behind an occupied draft" and "read but not adopted".
 */
internal fun intakeTrace(stage: String) {
    runCatching { android.util.Log.i("ChunksIntake", "stage=$stage") }
}

internal data class SnapshotServerInventory(
    val account: RTorrentRemote,
    val revision: Long,
    val hashes: List<String>
)

// A cancelled composition cannot erase a document still owned by the
// configuration-retained source review. Only the live completed reader consumes it.
internal fun shouldConsumeReviewedSourceOnExit(
    isCurrentDocument: Boolean,
    lifecycleCancelled: Boolean
): Boolean = isCurrentDocument && !lifecycleCancelled

/** Generated exact-transfer lookups are temporary and stay in memory across recreation. */
internal class UniversalAddNavigationSearch {
    var exactHash by mutableStateOf<String?>(null)
        private set

    fun viewTransfer(hash: String) { exactHash = hash }
    fun clear() { exactHash = null }
    fun displayQuery(manualSearch: String): String = exactHash ?: manualSearch
}

/** "12 shown", or "3 of 12 shown" when a search or filter narrows the list (as on the local device). */
internal fun remoteShownCount(shown: Int, loaded: Int): String =
    if (shown == loaded) tr("main_activity.shown", "{shown} shown", shown) else tr("main_activity.of_shown", "{shown} of {loaded} shown", shown, loaded)

@Composable
internal fun ChunksApp(
    retainedAddOwner: LocalAddAttemptOwner,
    /** Retained by the Activity; tests and previews default to a remembered, non-retained owner. */
    remoteSession: RemoteSessionOwner = remember { RemoteSessionOwner() },
    credentialChanges: RemoteCredentialActionQueue = remember { RemoteCredentialActionQueue() }
) {
    val incomingDelivery = retainedAddOwner.incomingDelivery
    val incomingAdd = (incomingDelivery as? ExternalIntakeDelivery.Add)?.source
    val incomingTorrent = incomingAdd as? ExternalAddSource.TorrentDocument
    val incomingCreate = (incomingDelivery as? ExternalIntakeDelivery.Create)?.request
    val context = LocalContext.current
    val savedConnections = rememberSavedRemoteProfiles(credentialChanges) ?: return
    val remembered by savedConnections.remembered
    val savedProfiles by savedConnections.rTorrent
    val savedProtocolProfiles by savedConnections.protocols
    val credentialNotice by savedConnections.notice
    val setupImport = rememberSetupImportReview()
    val connectionUi = remember(retainedAddOwner, remoteSession) {
        ConnectionUiState(retainedAddOwner.savedAddReconnect)
    }
    // The verified typed (Transmission/qBittorrent/Deluge) connection is
    // retained with the rTorrent session through recreation (A2611-02).
    var verifiedReadOnlyProfileId by remoteSession.verifiedProtocolProfileId
    var transientReadOnlyProfile by remoteSession.transientProtocolProfile
    val combinedProtocolProfiles = remember(savedProtocolProfiles, transientReadOnlyProfile) {
        RemoteProtocolCombinedProfiles.roster(savedProtocolProfiles, transientReadOnlyProfile)
    }
    // Remembering is the default. Every user can opt out before Connect.
    val rememberLogin by savedConnections.remembering
    val reconnect = remoteSession.reconnect
    val savedLoginPresent by savedConnections.hasSaved
    val hasSavedRemoteForWelcome = savedLoginPresent || remembered != null ||
        savedProfiles.isNotEmpty() || savedProtocolProfiles.isNotEmpty()
    // A2611-02: the authenticated session, its inventory, fences and readback
    // gate are retained together through recreation (RemoteSessionOwner).
    val server by remoteSession.server
    val version by remoteSession.version
    val transfers by remoteSession.transfers
    // Wall-clock time of the last accepted server list, for honest freshness in combined views.
    val transfersObservedAt by remoteSession.transfersObservedAt
    // Advances ONLY when the server has delivered a fresh, accepted queue read.
    // The operation UI can then allow another separately confirmed lifecycle command.
    var snapshotRevision by remoteSession.snapshotRevision
    var stale by remoteSession.stale
    val currentView by remoteSession.currentView
    var requestedView by remoteSession.requestedView
    val navigation = rememberAppNavigation()
    var section by navigation::section
    val catalogUi = navigation.catalog
    var inventoryAccount by remember(section) { mutableStateOf<BiglyAccount?>(null) }
    val inventoryOwner = inventoryAccount
    val requestedClientSetting = LocalRequestedClientSetting.current
    // Keep the exact selection through configuration changes, without saving credentials
    // or letting a different authenticated session inherit the previous account's draft.
    var addDestination by retainedAddOwner.addDestination
    val addProtocolTargetId = (addDestination as? UniversalAddRouteTarget.Protocol)?.profileId
    val snapshotReview = remember { mutableStateOf(false) }
    val add = remember(retainedAddOwner, remoteSession, navigation) {
        AddWorkflow(retainedAddOwner, remoteSession, navigation, snapshotReview)
    }
    LaunchedEffect(section) {
        if (section != Section.SERVER) requestedClientSetting.value = null
    }
    LaunchedEffect(section) {
        if (section != Section.ADD_CHOOSE) add.endSnapshotReview()
    }
    val addDisclosures = retainedAddOwner.disclosures
    // The Transmission/qBittorrent/Deluge attempt lives in the same app-owned owner as
    // Local and rTorrent: its write already runs in that owner's scope, so the receipt,
    // busy state and one-Add claim must survive Activity recreation with it.
    val protocolAddAttempt = retainedAddOwner.protocolAttempt
    fun openTool(tool: Section, from: Section) = navigation.openTool(tool, from)
    fun leaveTool() = navigation.leaveTool()
    fun leaveClientScreen() = navigation.leaveClientScreen()
    fun leaveLocal() = navigation.leaveLocal()
    LaunchedEffect(section) { if (ScreenReturns.root(section)) navigation.forgetReturnTrail() }
    ScreenBack(section, navigation.screensBehind.lastOrNull(), navigation.localFromCombined, ::leaveTool, ::leaveLocal)
    // Secondary destinations appear only when requested on the ordinary list.
    // Navigation-only list state that survives moving between routes
    // (local ↔ All environments ↔ server ↔ settings) and rotation. It holds
    // no selection, confirmation or command state.
    val localNavigation = rememberLocalNavigationMemory()
    // The single Add source draft belongs to the app, never to the currently
    // displayed local/server Add form. Both adapters edit the same source;
    // neither browsing filters nor opening a screen silently authorizes Add.
    // Process memory only, never SavedState/preferences: links can hold passkeys.
    val addSourceDraft = retainedAddOwner.sourceDraft
    val addAliasDraft = retainedAddOwner.aliasDraft
    val verifiedAliasStore = remember(context) { TransferAliasStore(context) }
    val localAddPlace = rememberSaveable { mutableStateOf<String?>(null) }
    val localAddFolder = rememberSaveable { mutableStateOf("") }
    val localAddStart = rememberSaveable { mutableStateOf(true) }
    // A reviewed .torrent can include private tracker tokens. Keep its bytes above
    // the disposable local route for navigation only; never use SavedState/Bundle.
    val localReviewedTorrent = retainedAddOwner.reviewedTorrent
    val activeLocalAddAttempt = retainedAddOwner.session
    // A local opt-out must not silently become an opt-out on another server
    // (or the same server endpoint's different principal/numbered route).
    // No raw source, account identity or private tracker enters SavedState.
    val addArtworkChoices = retainedAddOwner.artworkChoices
    val combinedListState = rememberLazyListState()
    // Combined search text, like the local device's: navigation state, not a preference.
    val combinedSearch = rememberSaveable { mutableStateOf("") }
    val addTransferSearch = retainedAddOwner.transferSearch
    LaunchedEffect(section) {
        if (section == Section.ADD_CHOOSE) addTransferSearch.clear()
    }
    // Last read-only listings of other saved profiles survive navigation between
    // roots and app switches, but never a privacy lock or policy change.
    val combinedSavedListings = remember(TransferPrivacyPolicyStore.revision) {
        mutableStateOf<Map<io.github.gamesbyian.chunks.model.EnvironmentId, SavedServerListing>>(emptyMap())
    }
    LaunchedEffect(combinedSavedListings, TransferPrivacyRuntime.lifecycleRevision, TransferPrivacyRuntime.visibilityRevision) {
        combinedSavedListings.value = viewableSavedListings(combinedSavedListings.value) {
            TransferPrivacyRuntime.session.mayView(it)
        }
    }
    // Remote Add and local Add share the same editable source, but retain
    // independent capability/Place/Start checks until their submit coordinator
    // is consolidated. No second magnet string is allowed to diverge here.
    var magnet by addSourceDraft
    // Process-memory-only Android Share source awaiting an explicit exact destination.
    // A magnet can contain tracker passkeys: never save/log/render its raw value.
    var pendingSharedMagnet by retainedAddOwner.pendingSharedMagnet
    // Explicitly replace or retain an occupied source before reading a newly
    // shared document. Neither URI nor metainfo is serialized to SavedState.
    var pendingSharedDocument by retainedAddOwner.pendingSharedDocument
    val incomingDocumentRead by retainedAddOwner.readingSharedDocument
    // Shared content:// documents are never persisted or sent to a remote server
    // as a URI. A selected remote receives only locally validated metainfo bytes.
    val sharedTorrentReading = incomingDocumentRead != null
    val sharedTorrentError by retainedAddOwner.sharedTorrentError
    // A server job's magnet waiting for the Local review: retained, single-claim, never an overwrite.
    val localHandoff = retainedAddOwner.handoff.staged
    // A transfer opened from All environments: searched once on the local device list.
    var localSearchPrefill by remember { mutableStateOf<String?>(null) }
    // A local transfer's exported .torrent waiting for the server Add review.
    // Process memory only; consumed by that review, never auto-submitted.
    fun remoteHandoff() = retainedAddOwner.remoteHandoff
    // Account-scoped recovery outlives Add's composition, including privacy gates
    // and reconnects. Process memory only; Activity/process restoration is separate.
    val remoteAddSessions = retainedAddOwner.remoteSessions
    val scope = rememberCoroutineScope()
    val recentPlaceStore = remember(context) { RecentRemotePlaceStore(context) }
    var recentPlaceRevision by remember { mutableStateOf(0) }
    val aliasScope by remoteSession.aliasScope
    // Purely derive the configured identities during composition. SharedPreferences
    // writes must happen after composition, off the main thread, and only when
    // the identity set changes. A malformed legacy profile cannot block local.
    val paletteIdentities = remember(savedProfiles, savedProtocolProfiles,
        transientReadOnlyProfile, aliasScope) {
        configuredPaletteIdentities(aliasScope, savedProfiles, combinedProtocolProfiles)
    }
    LaunchedEffect(context, paletteIdentities) {
        try {
            withContext(Dispatchers.IO) {
                EnvironmentColourStore(context).ensure(paletteIdentities)
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // The combined view has its own read/repair path. A failed preference
            // write must never change server identity or block transfer controls.
        }
    }
    val remoteList = rememberRemoteListViewState(aliasScope)
    val mutationGate = remoteSession.mutationGate
    val connection = rememberRemoteConnection(savedConnections, credentialChanges, remoteSession, connectionUi,
        navigation, add, remoteList)
    val form = connection.form
    val endpoint by form.endpointState
    val rpcPath by form.rpcPathState
    val username by form.usernameState
    val connectionName by form.nameState
    val chosenBackend by form.backendState
    val secret = form.secret
    val loading by connection.loadingState
    val error by connection.errorState
    val refresh: () -> Unit = connection::refresh

    // Intake is shared across destinations. A held source may proceed after a
    // verified attempt settles only if there is no competing draft to replace.
    val heldRemoteAdd = add.selectedRemoteSession()
    val heldProtocolAdd = addProtocolTargetId?.takeIf { protocolAddAttempt.profileId == it }
    val heldLocalObservation = retainedAddOwner.attempts
        .observationRevision(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL)
    LaunchedEffect(
        incomingDelivery, pendingSharedDocument, pendingSharedMagnet,
        sharedTorrentReading, addDestination, aliasScope, localReviewedTorrent.value,
        heldLocalObservation, activeLocalAddAttempt.coordinator.phase,
        activeLocalAddAttempt.originalDocument.deletion,
        activeLocalAddAttempt.originalDocument.deleting,
        heldRemoteAdd?.coordinator?.phase, heldRemoteAdd?.verifiedHash, heldRemoteAdd?.submitting,
        heldRemoteAdd?.originalDocumentStatus?.deletion, heldRemoteAdd?.originalDocumentStatus?.deleting,
        heldProtocolAdd?.let { protocolAddAttempt.coordinator(it).phase }, protocolAddAttempt.busy,
        protocolAddAttempt.originalDocument.deletion, protocolAddAttempt.originalDocument.deleting
    ) { add.promoteWaitingSource() }

    // A server job's magnet is delivered to the Local review exactly once, never
    // replayed after the person leaves it, and never outlives its server session
    // or a privacy lock. The Local review itself refuses to replace an occupied source.
    LaunchedEffect(server, aliasScope) {
        retainedAddOwner.handoff.dropIfSessionChanged(server, aliasScope)
        if (server == null) retainedAddOwner.postAdd.clearRemote()
    }
    LaunchedEffect(TransferPrivacyRuntime.lifecycleRevision, TransferPrivacyPolicyStore.revision) {
        // Follow the privacy gate itself, not foreground/background counts: a rotation inside
        // an unlocked window keeps the handoff and the focus; a lock or expiry revokes them.
        val mayAct = { scope: String ->
            CombinedReadOnlyProtocolAdmission.handoffPrivacyScope(scope)
                ?.let { TransferPrivacyRuntime.session.mayAct(it) } == true
        }
        retainedAddOwner.handoff.revokeIfLocked(mayAct)
        retainedAddOwner.postAdd.revokeIfLocked(mayAct)
    }
    // The Local review is composed for Local, for Options, and for Add with Local selected.
    val localReviewVisible = section == Section.LOCAL || section == Section.OPTIONS ||
        (section == Section.ADD_CHOOSE && addDestination == UniversalAddRouteTarget.Local)
    LaunchedEffect(localHandoff, localReviewVisible) {
        if (retainedAddOwner.handoff.arbitrate(localReviewVisible) ==
            AddHandoffState.Arbitration.NAVIGATE_TO_LOCAL) {
            navigation.openLocal()
        }
    }

    var createRequest by retainedAddOwner.createReviewRequest
    // External intake adopts one exact delivery. Existing drafts still use
    // the occupied-source review before replacing a selected source.
    LaunchedEffect(incomingDelivery) {
        val delivery = incomingDelivery ?: return@LaunchedEffect
        if (!retainedAddOwner.claimIncoming(delivery)) return@LaunchedEffect
        when (delivery) {
            is ExternalIntakeDelivery.Create -> {
                createRequest = delivery
                navigation.forgetReturnTrail()
                section = Section.CREATE
            }
            is ExternalIntakeDelivery.Add -> add.acceptDelivery(delivery.source)
        }
    }
    LaunchedEffect(incomingDocumentRead) {
        add.reviewSharedDocument(context.contentResolver, combinedProtocolProfiles)
    }
    // A file shared to "Create torrent" opens the Create review; nothing is read yet.
    val seedingEnvironments = remember(savedProfiles, aliasScope, server, combinedProtocolProfiles) {
        eligibleSeedingEnvironments(savedProfiles, aliasScope, server != null, combinedProtocolProfiles)
    }
    // On Android Activity recreation SectionRestoreSaver intentionally restores
    // transient CREATE to the safe Transfers shell. An Activity-retained owner
    // can still hold the reviewed source/request: restore only that existing
    // read-only journey, without replaying the ACTION_SEND or creating a job.
    // This effect runs once per new composition, so later deliberate navigation
    // away from Create is not overridden by retained source memory.
    LaunchedEffect(retainedAddOwner) {
        if (NavigationRestorePolicy.resumeRetainedCreateReview(
                restoredSection = section.name,
                incomingCreateAlreadyDispatched = incomingCreate != null,
                retainedRequest = createRequest != null,
                retainedSource = retainedAddOwner.createSource.value != null
            )) section = Section.CREATE
    }

    val wanted = WantedAccount(addDestination, savedProfiles, remembered)
    RemoteConnectionEffects(connection, remoteSession, savedConnections, connectionUi, navigation, addDestination)
    connectionUi.verifiedConnectionNotice?.let { notice ->
        ReviewableAlertDialog(
            onDismissRequest = {
                connectionUi.verifiedConnectionNotice = null
                section = Section.SERVER
            },
            title = { Text(tr("main_activity.connection_verified", "Connection verified")) },
            text = {
                Text(when (notice.saved) {
                    true -> tr("main_activity.is_connected_and_saved_open_its_transfers",
                        "{noticeLabel} is connected and saved. Open its transfers from Connections.",
                        notice.label)
                    false -> tr("main_activity.is_connected_but_a_saved_profile_was",
                        "{noticeLabel} is connected, but a saved profile was not confirmed. Check the Remember setting before " +
                        "restarting.",
                        notice.label)
                    null -> tr("main_activity.is_connected_credential_storage_is_still_being",
                        "{noticeLabel} is connected. Credential storage is still being confirmed; you can continue to Connections.",
                        notice.label)
                })
            },
            confirmButton = {
                TextButton(onClick = {
                    connectionUi.verifiedConnectionNotice = null
                    section = Section.SERVER
                }) { Text(tr("main_activity.continue_to_connections", "Continue to Connections")) }
            }
        )
    }

    val addTargetIsAuthenticated = addDestination == UniversalAddRouteTarget.RTorrent(aliasScope) &&
        server != null && RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(aliasScope) != null
    val protocolAddProfile = addProtocolTargetId?.let { id ->
        combinedProtocolProfiles.firstOrNull { it.id == id && it.addOperations != null }
    }
    val addTargetUnavailable = when (addDestination) {
        UniversalAddRouteTarget.Local -> false
        is UniversalAddRouteTarget.RTorrent -> !addTargetIsAuthenticated
        is UniversalAddRouteTarget.Protocol -> protocolAddProfile == null
    }
    val remoteAddLocked = if (server != null && aliasScope.isNotBlank())
        remoteAddSessions.forAccount(aliasScope).alreadyAttempted else false
    val addChoicesEnabled = activeLocalAddAttempt.attemptedTicket == null && !remoteAddLocked
    val verifiedAddRemoteScope = aliasScope.takeIf {
        server != null && RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(it) != null
    }
    val savedAddTarget = savedProfiles.firstOrNull { profile ->
        eligibleUniversalAddRemote(verifiedAddRemoteScope,
            RemoteVerifiedUiIdentity.aliasScopeOf(profile.credentials))
    }
    val otherSavedAddTargets = otherSavedDestinations(savedProfiles, verifiedAddRemoteScope)
    val activeAddRemoteName = verifiedAddRemoteScope?.let {
        savedAddTarget?.label?.trim()?.takeIf(String::isNotBlank)
            ?: connectionName.trim().takeIf(String::isNotBlank)
            ?: "rTorrent"
    }
    // Use the same collision-safe short label in Add chips and the frozen
    // remote attempt's status. An alias never authorizes a server operation.
    val activeAddDisplayName = compactUniversalAddTargetLabels(
        activeAddRemoteName, otherSavedAddTargets).first
    val routing = rememberAddRouting(add, retainedAddOwner, remoteSession, navigation, combinedProtocolProfiles,
        AddRoutingTarget(
            isAuthenticatedRemote = addTargetIsAuthenticated, verifiedRemoteScope = verifiedAddRemoteScope,
            remoteName = activeAddRemoteName, unavailable = addTargetUnavailable, choicesEnabled = addChoicesEnabled),
        localPlace = localAddPlace.value, startNow = localAddStart.value)
    val addDestinationPicker: @Composable () -> Unit = {
        UniversalAddDestinationPicker(
            addingRemotely = addTargetIsAuthenticated,
            authenticatedRemoteLabel = activeAddRemoteName,
            savedOtherProfiles = otherSavedAddTargets,
            enabled = addChoicesEnabled && !sharedTorrentReading,
            incomingSourceWaiting = pendingSharedMagnet != null || pendingSharedDocument != null,
            canReplaceIncoming = !protocolAddAttempt.busy,
            importingSource = sharedTorrentReading,
            sourceError = sharedTorrentError,
            onAcceptIncoming = add::replaceDraftWithWaitingSource,
            onKeepDraft = add::keepDraft,
            onLocal = { routing.personChose(); add.chooseThisDevice() },
            onAuthenticatedRemote = { routing.personChose(); add.chooseSignedInClient() },
            protocolDestinations = protocolAddDestinations(combinedProtocolProfiles),
            routingSuggestion = routing.suggestion?.let { it.label to it.basis },
            routingSuggestionSelected = routing.suggestionIsSelected,
            onUseRoutingSuggestion = routing.useSuggestion,
            selectedProtocolId = addProtocolTargetId,
            chosenSavedId = wanted.addProfile?.id?.takeIf { !addTargetIsAuthenticated },
            localSelected = addDestination == UniversalAddRouteTarget.Local,
            showDraftOptions = !addTargetUnavailable,
            onProtocol = { id ->
                routing.personChose()
                if (!protocolAddAttempt.busy || protocolAddAttempt.profileId == id) {
                    add.chooseProtocolClient(id)
                }
            },
            onConnectSaved = { requested ->
                val profile = savedProfiles.firstOrNull { it.id == requested }
                if (profile != null && !loading) {
                    routing.personChose()
                    val requestedScope = RemoteVerifiedUiIdentity.aliasScopeOf(profile.credentials)
                    if (server != null && aliasScope == requestedScope) {
                        // The current authenticated profile already owns the
                        // target; never authenticate or switch it a second time.
                        connectionUi.addLogin.abandon()
                        add.chooseSignedInClient()
                    } else {
                        connection.connectSavedForAdd(profile)
                    }
                }
            }
        )
    }
    val smartRoutingTargets = remember(savedProfiles, combinedProtocolProfiles) {
        configuredRoutingTargets(savedProfiles, combinedProtocolProfiles)
    }
    val setupSignIn = remember(savedConnections) { SavedSetupSignIn(savedConnections, credentialChanges) }
    val portableClients = remember(savedProfiles, savedProtocolProfiles, smartRoutingTargets) {
        PortableClients(savedProfiles.map {
            SavedClientName(it.id, RemoteBackendKind.RTORRENT, it.label, PortableSetup.address(it.credentials.endpoint))
        } + savedProtocolProfiles.map {
            SavedClientName(it.id, it.backend, it.label, PortableSetup.address(it.credentials.endpoint))
        }, smartRoutingTargets, PortableSignIns { id ->
            savedProfiles.firstOrNull { it.id == id }?.credentials ?: savedProtocolProfiles.firstOrNull { it.id == id }?.credentials })
    }
    fun viewAddedTransfer(client: io.github.gamesbyian.chunks.model.EnvironmentId, hash: String) {
        addTransferSearch.viewTransfer(hash)
        navigation.showClientOfAddedTransfer(client)
    }
    fun returnFromAdd() {
        navigation.returnFromAdd()
        refresh()
    }
    LeaveAddWhenVerified(retainedAddOwner.reveal, section == Section.ADD_CHOOSE, section == Section.COMBINED,
        finished = retainedAddOwner::addFinished, toTransfers = ::returnFromAdd)
    val protocolAddContent: (@Composable () -> Unit)? = if (protocolAddProfile == null) null else {
        val profile = protocolAddProfile
        val savedOwner = savedConnections.protocolsById[profile.id]
        // The exact client principal's privacy scope; Add never composes for an
        // unverifiable identity, and a locked client asks for authentication first.
        val protocolPrivacyScope = CombinedReadOnlyProtocolAdmission.privacyScope(profile)
        val content: @Composable () -> Unit = {
          GatedProtocolAdd(privacyScope = protocolPrivacyScope,
              clientKind = RemoteProtocolLabels.kind(profile.backend), onBack = ::returnFromAdd) {
            ProtocolAddScreen(
                profileId = profile.id,
                clientLabel = profile.label,
                createOperations = requireNotNull(profile.addOperations),
                placeShortcutScope = protocolPrivacyScope?.takeIf { savedOwner != null },
                isSourceOwnerCurrent = {
                    section == Section.ADD_CHOOSE &&
                        addDestination == UniversalAddRouteTarget.Protocol(profile.id) &&
                        savedConnections.protocolsById[profile.id].let { current ->
                            if (savedOwner != null) current == savedOwner
                            else current == null && transientReadOnlyProfile === profile
                        }
                },
                destinationPicker = addDestinationPicker,
                sourceDraft = addSourceDraft,
                reviewedTorrent = localReviewedTorrent,
                startState = localAddStart,
                artworkState = addArtworkChoices.onProtocol(profile.id),
                attempt = protocolAddAttempt,
                attemptScope = retainedAddOwner.addAttemptScope,
                attemptController = retainedAddOwner.attempts,
                aliasState = addAliasDraft,
                disclosures = addDisclosures,
                onBack = ::returnFromAdd,
                onDiscover = { openTool(Section.DISCOVER, Section.ADD_CHOOSE) },
                externalSourceReading = sharedTorrentReading,
                onViewTransfer = { hash ->
                    viewAddedTransfer(io.github.gamesbyian.chunks.model.EnvironmentId(profile.id), hash)
                }
            )
          }
        }
        content
    }
    val operationActivity = rememberRootOperationActivity(server, aliasScope)
    val localContent: @Composable (LocalPane) -> Unit = { pane ->
        val connectedRemote = server
        val localRemoteScope = connectedRemote?.let {
            RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(aliasScope)
        }
        LocalTransferPrivacyGate(
            scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE,
            onBack = if (pane == LocalPane.ADD) ::returnFromAdd else ({ leaveLocal() }),
            controlsInContent = true
        ) {
            androidx.compose.runtime.CompositionLocalProvider(LocalPortableClients provides portableClients, LocalSetupSignIn provides setupSignIn) {
            LocalEngineScreen(
                pane = pane,
                showNavigationFooter = false,
                operationActivity = operationActivity.local,
                listScroll = when (pane) {
                    LocalPane.ADD -> localNavigation.localAddScroll
                    LocalPane.OPTIONS -> localNavigation.localOptionsScroll
                    else -> localNavigation.localListScroll
                }, searchState = localNavigation.localSearch, optionsSearchState = localNavigation.localOptionsSearch,
                optionsCategoryState = localNavigation.localOptionsCategory,
                optionsReturnQueryState = localNavigation.localOptionsReturnQuery,
                optionsIndexScrollState = localNavigation.localOptionsIndexScroll,
                magnetDraftState = addSourceDraft,
                addPlaceState = localAddPlace, addFolderState = localAddFolder, addStartState = localAddStart,
                addArtworkState = addArtworkChoices.onLocal(),
                addDestinationPicker = if (pane == LocalPane.ADD) addDestinationPicker else null,
                addDisclosures = addDisclosures,
                onLeaveAdd = ::returnFromAdd,
                addAliasState = addAliasDraft,
                externalSourceReading = sharedTorrentReading,
                pendingAddState = localReviewedTorrent,
                localAddAttemptSession = activeLocalAddAttempt,
                addAttemptScope = retainedAddOwner.addAttemptScope,
                addAttemptController = retainedAddOwner.attempts,
                onBack = { leaveLocal() },
                onSeedingRules = { openTool(Section.SEEDING,
                    if (section == Section.OPTIONS) Section.OPTIONS else Section.LOCAL) },
                onMediaSettings = { openTool(Section.MEDIA,
                    if (section == Section.OPTIONS) Section.OPTIONS else Section.LOCAL) },
                onSmartRouting = { openTool(Section.ROUTING,
                    if (section == Section.OPTIONS) Section.OPTIONS else Section.LOCAL) },
                onDiscover = { openTool(Section.DISCOVER, section) },
                onReviewFolderTorrent = retainedAddOwner::offerAdd,
                isQrSourceOwnerCurrent = {
                    section == Section.ADD_CHOOSE && addDestination == UniversalAddRouteTarget.Local &&
                        retainedAddOwner.incomingDelivery == null && retainedAddOwner.pendingSharedMagnet.value == null &&
                        retainedAddOwner.pendingSharedDocument.value == null &&
                        retainedAddOwner.readingSharedDocument.value == null
                },
                onCreateTorrent = { openTool(Section.CREATE,
                    if (section == Section.OPTIONS) Section.OPTIONS else Section.LOCAL) },
                onZipReview = { openTool(Section.ARCHIVES,
                    if (section == Section.OPTIONS) Section.OPTIONS else Section.LOCAL) },
                onCombined = navigation::showAllClientsFromLocal,
                showFirstRunWelcome = !configuredRemoteForWelcome(
                    server != null, combinedProtocolProfiles.isNotEmpty(), hasSavedRemoteForWelcome
                ),
                onConnections = { openTool(Section.SERVER, section) },
                onRemoteClientSettings = {
                    catalogUi.clientSettingsRequested = NativeClientSettingsTarget.capture(verifiedReadOnlyProfileId, server, !stale && error == null)
                    openTool(Section.SERVER, section)
                },
                savedClientSettings = remember(savedProfiles, savedProtocolProfiles) {
                    settingsShortcuts(savedProtocolProfiles, savedProfiles)
                },
                onSavedClientSettings = { profileId ->
                    catalogUi.clientSettingsRequested = NativeClientSettingsTarget.Saved(profileId)
                    openTool(Section.SERVER, section)
                },
                onOpenAdd = { add.chooseThisDevice() },
                onShowLocalSnapshotReview = {
                    // Select Local for the recovery review WITHOUT routing
                    // through ordinary Add's remote-source handoff.
                    add.reviewOnThisDeviceForRecovery()
                },
                onOpenOptions = { section = Section.OPTIONS },
                remoteEnvironmentLabel = aliasScope.takeIf { localRemoteScope != null }?.let(::serverEnvironmentLabel),
                onRemotePlaces = if (localRemoteScope != null) ({ openTool(Section.PLACES, section) }) else null,
                onRemoteOrganize = if (localRemoteScope != null) ({ openTool(Section.ORGANIZE, section) }) else null,
                onRemoteNames = if (localRemoteScope != null) ({ openTool(Section.NAMES, section) }) else null,
                onRemoteSnapshot = if (localRemoteScope != null) ({ openTool(Section.SNAPSHOT, section) }) else null,
                initialMagnet = localHandoff?.magnet,
                initialSearch = localSearchPrefill,
                onSearchConsumed = { localSearchPrefill = null },
                onAcknowledgedAdd = { key -> retainedAddOwner.postAdd.rememberLocal(key) },
                onViewAddTransfer = { hash ->
                    viewAddedTransfer(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, hash)
                },
                returnFocusTool = catalogUi.localReturnFocus, onReturnFocusConsumed = { catalogUi.localReturnFocus = null },
                canReviewOnConnectedServer = connectedRemote != null,
                serverCopy = if (connectedRemote == null || localRemoteScope == null) null
                    else LocalServerCopyLink(runCatching {
                        java.net.URI(aliasScope.substringBefore('\u0000').trim()).host
                    }.getOrNull() ?: tr("common.your_remote_client", "your remote client")) { bytes ->
                        val place = connectedRemote.defaultDirectory()
                            ?: error(tr("main_activity.the_remote_client_reports_no_default_download",
                                "The remote client reports no default download location"))
                        connectedRemote.loadStoppedTorrentBytes(bytes, place, useRemoteDefault = true)
                    },
                moveServer = if (connectedRemote == null || localRemoteScope == null) null
                    else LocalMoveServer(aliasScope) { hash ->
                        TransferMoveObservations.server(connectedRemote, hash)
                    },
                lateCopyTargets = if (pane != LocalPane.ADD || !routing.enabled) emptyList() else
                    savedConnections.lateProtocolCopyTargets(combinedProtocolProfiles) + listOfNotNull(if (connectedRemote == null || routing.connectedRTorrentId == null || localRemoteScope == null) null
                    else ProtocolMoveTarget(routing.connectedRTorrentId, "rTorrent", connectionWitness = connectedRemote,
                        ownerCurrent = { server === connectedRemote }) {
                        io.github.gamesbyian.chunks.rpc.ClientOperations(io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(connectedRemote))
                    }),
                onPrefillConsumed = { retainedAddOwner.handoff.claim(localHandoff) },
                onPrepareRemote = { draft ->
                    add.prepareRemoteMagnet(draft)
                    if (connectedRemote == null) section = Section.TRANSFERS
                    else add.chooseSignedInClient()
                },
                onPrepareRemoteTorrent = { document, reviewed ->
                    val staged = add.prepareRemoteTorrent(document, reviewed)
                    if (staged) {
                        if (connectedRemote == null) section = Section.TRANSFERS
                        else add.chooseSignedInClient()
                    }
                    staged
                }
            )
            }
        }
    }
    val remoteAddContent: @Composable () -> Unit = remoteAdd@{
        val connectedRemote = server ?: return@remoteAdd
        val exactScope = aliasScope
        // Shown inside this account's privacy gate, which it shares with the wait for a connection.
        key(exactScope) {
            fun canBeginRemoteAdd(): Boolean =
                server === connectedRemote && aliasScope == exactScope &&
                    section == Section.ADD_CHOOSE &&
                    addDestination == UniversalAddRouteTarget.RTorrent(exactScope) &&
                    !loading && !stale && mutationGate.canStart
            val beginRemoteMutation: () -> Boolean = {
                if (canBeginRemoteAdd() && mutationGate.tryStart()) {
                    stale = true
                    true
                } else false
            }
            val settledRemoteMutation: () -> Unit = {
                if (server === connectedRemote && aliasScope == exactScope) {
                    mutationGate.settled()
                    remoteSession.requestReadback()
                    stale = true
                    refresh()
                }
            }
            val addSession = remember(aliasScope) {
                remoteAddSessions.forAccount(aliasScope)
            }
            val recentPlaces = remember(aliasScope, recentPlaceRevision) {
                if (aliasScope.isBlank()) emptyList()
                else recentPlaceStore.places(aliasScope)
            }
            // Only this freshly authenticated server's inventory may
            // suggest folders. A stale/other-account snapshot must not
            // become an Add destination shortcut.
            val observedPlaces = remember(aliasScope, transfers, stale) {
                if (aliasScope.isBlank() || stale) emptyList()
                else RemoteObservedAddPlaces.from(transfers)
            }
            val initialRemoteHandoff = remoteHandoff()
            fun currentRemoteDraft() = server === connectedRemote && aliasScope == exactScope &&
                addDestination == UniversalAddRouteTarget.RTorrent(exactScope) && section == Section.ADD_CHOOSE
            VerifiedAddScreen(
                remote = connectedRemote, magnet = magnet, destination = addSession.destination,
                onDiscover = { openTool(Section.DISCOVER, Section.ADD_CHOOSE) },
                session = addSession,
                isSourceOwnerCurrent = ::currentRemoteDraft,
                // Configuration-retained owner, never a disposable
                // Composable/Activity scope: rotating the device or
                // returning to Transfers cannot cancel a sent Add.
                // Process death remains uncertain and never auto-retries.
                attemptScope = retainedAddOwner.addAttemptScope,
                sharedAttemptController = retainedAddOwner.attempts,
                observedPlaces = observedPlaces,
                namedObservedPlaces = remember(aliasScope, transfers, stale) {
                    if (aliasScope.isBlank() || stale) emptyList() else RemoteObservedAddPlaces.named(transfers)
                },
                initialTorrent = initialRemoteHandoff?.bytes,
                initialTorrentDocument = initialRemoteHandoff?.originalDocument,
                claimInitialTorrent = {
                    currentRemoteDraft() && retainedAddOwner.claimRemoteHandoff(initialRemoteHandoff)
                },
                onNextDraftStarted = retainedAddOwner::retireCompletedRemoteReview,
                // The newest explicit server-form .torrent replaces any older local
                // review, so a target switch can never resurrect the superseded file.
                onTorrentAdopted = { preview, bytes, document, fromHandoff ->
                    if (currentRemoteDraft() &&
                        (remoteHandoff() == null || remoteHandoff() === initialRemoteHandoff)) {
                        val reviewed = initialRemoteHandoff?.reviewed?.takeIf {
                            fromHandoff && localReviewedTorrent.value === it && it.stillMatchesReviewedSource(bytes)
                        } ?: PendingLocalAdd(preview, bytes.copyOf(), document)
                        localReviewedTorrent.value = reviewed
                        addSession.associatedLocalReview = reviewed
                    }
                },
                finishInOrderScope = aliasScope.takeIf { it.isNotBlank() },
                environmentLabel = activeAddDisplayName,
                onMagnet = { if (currentRemoteDraft()) magnet = it },
                onDestination = { addSession.destination = it },
                addStartState = localAddStart,
                addArtworkState = addArtworkChoices.onRemoteClient(aliasScope),
                addDestinationPicker = addDestinationPicker,
                externalSourceReading = sharedTorrentReading,
                externalSourceWaiting = pendingSharedDocument != null || pendingSharedMagnet != null,
                addAliasState = addAliasDraft,
                onVerifiedAlias = { hash, value ->
                    // The frozen coordinator confirms a new exact job,
                    // and a stale account/route cannot receive its label.
                    val ticket = addSession.attemptTicket
                    if (server !== connectedRemote ||
                        aliasScope != addSession.accountScope ||
                        ticket?.intent?.source?.expectedInfoHash?.equals(hash, true) != true) false
                    else verifiedAliasStore.saveVerifiedNewAddAlias(aliasScope, hash, value)
                },
                onBack = ::returnFromAdd,
                addDisclosures = addDisclosures,
                onComplete = refresh,
                onVerifiedAdd = { hash ->
                    if (server === connectedRemote) {
                        retainedAddOwner.postAdd.rememberRemote(connectedRemote, RemoteAddedRecord(
                            aliasScope, hash, addedTransferViewKey(remoteList.query, remoteList.filter.name)))
                    }
                },
                onViewVerifiedTransfer = { hash ->
                    if (server === connectedRemote && aliasScope == addSession.accountScope) {
                        io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverIdOfAliasScope(aliasScope)
                            ?.let { viewAddedTransfer(it, hash) }
                    }
                },
                onMutationStarted = beginRemoteMutation,
                onMutationSettled = settledRemoteMutation,
                mutationReady = canBeginRemoteAdd(),
                recentPlaces = recentPlaces,
                pinnedPlace = remember(aliasScope, recentPlaceRevision) {
                    runCatching { recentPlaceStore.pinned(exactScope) }.getOrNull()
                },
                onChangePinnedPlace = { expected, path, authorized ->
                    val saved = currentRemoteDraft() && withContext(Dispatchers.IO) {
                        recentPlaceStore.replacePin(exactScope, expected, path, authorized)
                    }
                    if (saved && currentRemoteDraft()) recentPlaceRevision++
                    saved
                },
                onClearRecentPlaces = {
                    val cleared = currentRemoteDraft() && withContext(Dispatchers.IO) {
                        recentPlaceStore.clearRecent(exactScope, ::currentRemoteDraft)
                    }
                    if (cleared) recentPlaceRevision++
                    cleared
                },
                savedDefaultPlace = remember(aliasScope, recentPlaceRevision) {
                    if (aliasScope.isBlank()) null
                    else runCatching { recentPlaceStore.savedDefault(aliasScope) }.getOrNull()
                },
                onSaveDefaultPlace = { path ->
                    val saved = aliasScope.isNotBlank() && runCatching {
                        recentPlaceStore.setSavedDefault(aliasScope, path)
                    }.getOrDefault(false)
                    if (saved) recentPlaceRevision++
                    saved
                },
                onCustomPlaceVerified = { path ->
                    val exactAccount = server === connectedRemote && aliasScope == addSession.accountScope
                    val saved = exactAccount && runCatching {
                        recentPlaceStore.recordVerifiedCustom(aliasScope, path)
                    }.getOrDefault(false)
                    if (saved) recentPlaceRevision++
                    saved
                }
            )
        }
    }
    val paneTitle = ScreenPaneTitles.of(section.name, section.label,
        if (server != null && aliasScope.isNotBlank()) serverEnvironmentLabel(aliasScope) else null)
    Column(
        modifier = Modifier.fillMaxSize().background(Cream).safeDrawingPadding()
            .semantics { this.paneTitle = paneTitle }
    ) {
        AppHeader()
        val remoteId = rootActivityEnvironment(routing.connectedRTorrentId)
        val reviewActivityAdd: (io.github.gamesbyian.chunks.model.EnvironmentId) -> Unit = { environment ->
            when {
                environment == io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL -> add.chooseThisDevice()
                environment == remoteId -> add.chooseSignedInClient()
                combinedProtocolProfiles.any { it.environment == environment && it.addOperations != null } -> {
                    addDestination = UniversalAddRouteTarget.Protocol(environment.value)
                    section = Section.ADD_CHOOSE
                }
            }
        }
        val addActivityByEnvironment = rootAddActivityItems(retainedAddOwner, remoteId, aliasScope,
            activeAddDisplayName, combinedProtocolProfiles, reviewActivityAdd)
        // One measured viewport and one shared footer for every destination.
        // Child routes must not each own competing bottom navigation bars.
        Box(Modifier.weight(1f).chunkCanvas().semantics { selectTextRegion = true }) {

        val policyLifecycle = LocalLifecycleOwner.current.lifecycle
        fun policiesMayRun() = policyLifecycle.currentStateFlow.value.isAtLeast(Lifecycle.State.STARTED) &&
            credentialChanges.isSettled()

        LocalFeedIntakeLoop(context, retainedAddOwner.attempts, policyLifecycle) { credentialChanges.isSettled() }

        ActiveRemoteRefresh(server, remoteSession.activeReadsFor(server), ActiveRemoteState(
            loading = { loading }, failed = { error != null },
            signInRefused = { connectionUi.loginRefusedError != null && connectionUi.loginRefusedError == error },
            hasListing = { transfersObservedAt != null },
            mayRead = {
                (section == Section.COMBINED || section == Section.TRANSFERS) && remoteList.expandedHash == null &&
                    connectionUi.connectJob?.isActive != true && policiesMayRun()
            }), refresh)

        // The authenticated rTorrent owner shares the manual mutation gate.
        // The loop itself lives in RemotePolicyLoop.kt; this host exposes only current state.
        LaunchedEffect(server, aliasScope) {
            val connectedRemote = server ?: return@LaunchedEffect
            val expectedScope = aliasScope
            val privacyScope = RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(expectedScope)
                ?: return@LaunchedEffect
            val host = object : RemotePolicyHost {
                override val currentServer get() = server
                override val currentAliasScope get() = aliasScope
                override val isLoading get() = loading
                override var isStale: Boolean
                    get() = stale
                    set(value) { stale = value }
                override val currentTransfers get() = transfers
                override val connectInFlight get() = connectionUi.connectJob?.isActive == true
                override val mutationGate get() = remoteSession.mutationGate
                override fun mayRun() = policiesMayRun()
                override fun requestReadback() = remoteSession.requestReadback()
                override fun refresh() = connection.refresh()
            }
            runRemotePolicyLoop(context, host, connectedRemote, expectedScope, privacyScope)
        }
        // A typed policy session is reusable only for the exact roster and
        // authentication generation that admitted it. The loop lives in
        // ProtocolPolicyLoop.kt; this host exposes only current state.
        LaunchedEffect(savedProtocolProfiles, transientReadOnlyProfile) {
            val host = object : ProtocolPolicyHost {
                override fun savedProfile(id: String) = savedConnections.protocolsById[id]
                override fun transientProfile() = transientReadOnlyProfile
                override val connectInFlight get() = connectionUi.readOnlyConnectJob?.isActive == true
                override fun mayRun() = policiesMayRun()
            }
            runProtocolPolicyLoop(
                context, host, combinedProtocolProfiles,
                expectedSaved = savedConnections.protocolsById,
                expectedTransient = transientReadOnlyProfile
            )
        }
        val connectedScreenRemote = server
        if (section == Section.ARCHIVES) {
            LocalTransferPrivacyGate(
                scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE,
                onBack = { leaveTool() }
            ) {
                LocalZipReviewScreen(onBack = { leaveTool() })
            }
        } else if (section == Section.SNAPSHOT_INSPECT) {
            LocalTransferPrivacyGate(
                scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE,
                onBack = { leaveClientScreen() }
            ) {
                SnapshotDocumentInspectScreen(add::reviewSnapshotSource, onBack = { leaveClientScreen() })
            }
        } else if (section == Section.COMBINED) {
            CombinedTransfersScreen(
                showNavigationFooter = false,
                onDiscover = { openTool(Section.DISCOVER, Section.COMBINED) },
                scopeFocusRequest = catalogUi.savedProfileCatalogFocus,
                onScopeFocusConsumed = { catalogUi.savedProfileCatalogFocus = null },
                returnToCatalogRevision = catalogUi.returnToCatalogRevision,
                onDetailVisibilityChanged = { catalogUi.combinedDetailsVisible = it },
                showAllEnvironmentsRevision =
                    catalogUi.showAllEnvironmentsRevision.takeIf { it > catalogUi.consumedShowAllEnvironmentsRevision } ?: 0L,
                onShowAllEnvironmentsConsumed = { consumed ->
                    // A slower old completion cannot consume a newer explicit tap.
                    catalogUi.consumedShowAllEnvironmentsRevision =
                        maxOf(catalogUi.consumedShowAllEnvironmentsRevision, consumed)
                },
                enableFirstRunWelcome = true,
                // A legacy saved vault login may precede roster migration. Its
                // existence alone forbids a misleading fresh-install Welcome.
                // Do not hand credentials to the catalog or trigger a new RPC.
                hasRememberedRemoteLogin = hasSavedRemoteForWelcome,
                // The existing Add destination remains the sole admission
                // coordinator until source-first Universal Add is integrated.
                onWelcomeAdd = { section = Section.ADD_CHOOSE },
                listState = combinedListState,
                appActivity = listOfNotNull(reconnectStripItem(wanted.name, reconnect, wanted.scope)),
                addActivityByEnvironment = addActivityByEnvironment,
                onReviewAdd = reviewActivityAdd,
                searchState = combinedSearch,
                initialAddSearch = addTransferSearch.displayQuery(combinedSearch.value),
                onManualSearchEdited = addTransferSearch::clear,
                savedListingsState = combinedSavedListings,
                // Only this session's positively verified Add on the current account.
                addReveal = retainedAddOwner.reveal,
                recentlyAddedTransfer = retainedAddOwner.postAdd.latestFor(server, aliasScope),
                server = server?.let { remote ->
                    CombinedServerSource(aliasScope, transfers, stale = stale || loading, loading = loading,
                        fullView = currentView == "main", observedAtEpochMillis = transfersObservedAt,
                        // The same lease, readback gate and refresh the server list itself uses.
                        lifecycle = CombinedServerLifecycle(
                            begin = {
                                if (server === remote && !loading && !stale && mutationGate.tryStart()) {
                                    stale = true
                                    true
                                } else false
                            },
                            settled = {
                                if (server === remote) {
                                    mutationGate.settled()
                                    remoteSession.requestReadback()
                                    stale = true
                                    refresh()
                                }
                            },
                            setStarted = remote::setStarted,
                            probe = remote::probe,
                            inspectStall = { hash ->
                                io.github.gamesbyian.chunks.rpc.RemoteStallInspector.inspect(remote, hash)
                            },
                            ownerSession = remote),
                        authenticatedSession = remote,
                        snapshotRevision = snapshotRevision,
                        refresh = { if (server === remote) refresh() },
                        liveProgress = remote::readLiveProgress)
                },
                savedProfiles = remember(savedProfiles) { combinedSavedProfiles(savedProfiles) },
                protocolProfiles = combinedProtocolProfiles,
                protocolOwnerCurrent = savedConnections.catalogProtocolOwner(
                    expectedTransient = transientReadOnlyProfile,
                    currentTransient = { transientReadOnlyProfile },
                    active = { section == Section.COMBINED }
                ),
                onOpenLocal = navigation::openLocalFromCombined,
                // Opening the local device inventory is non-mutating. Only the explicit
                // Add action hands off the pending magnet to its review.
                onAddToLocal = { add.addWaitingToThisDevice(incomingDelivery) },
                pendingSharedMagnet = pendingSharedMagnet != null && incomingTorrent == null,
                pendingSharedLink = pendingSharedMagnet?.let {
                    TorrentLinkCheck.inspect(it, allowHttp = true) is TorrentLinkCheck.Fetchable
                } == true && incomingTorrent == null,
                pendingSharedTorrent = incomingTorrent != null,
                readingSharedTorrent = sharedTorrentReading,
                sharedTorrentError = sharedTorrentError,
                onConnections = { openTool(Section.SERVER, Section.COMBINED) },
                onClientLimitSettings = { target ->
                    catalogUi.clientSettingsRequested = target
                    openTool(Section.SERVER, Section.COMBINED)
                },
                onSeedingRules = { openTool(Section.SEEDING, Section.COMBINED) },
                onOpenServer = if (server != null) ({ section = Section.TRANSFERS }) else null,
                onAddToRemoteClient = if (server != null) ({ add.addWaitingToSignedInClient(incomingDelivery) }) else null,
                onOpenTransfer = { key ->
                    // Resolve an exact owner. A saved-only server, a disconnected
                    // profile or the same hash on a different server must never
                    // inherit the currently authenticated server's controls.
                    val authenticatedId = if (server != null)
                        io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverIdOfAliasScope(aliasScope)
                        else null
                    when (ExactOwningListNavigation.route(key, authenticatedId)) {
                        ExactOwningListNavigation.Route.LOCAL -> {
                            localSearchPrefill = key.infoHash
                            navigation.openLocalFromCombined()
                        }
                        ExactOwningListNavigation.Route.AUTHENTICATED_SERVER -> {
                            // The owner link is a view scope in the SAME canonical
                            // browser, never a route back to the retired server list.
                            val owner = key.environment.value
                            // Combined may show a full "main" inventory while
                            // the signed-in screen is still on a filtered view.
                            // The safe read-only refresh is queued if a read is
                            // already active; no mutation or implicit retry.
                            ExactOwningListNavigation.requestMainIfNeeded(
                                currentView, requestedView,
                                setRequestedView = { requestedView = it },
                                refresh = refresh
                            )
                            navigation.focusClient(owner)
                        }
                        ExactOwningListNavigation.Route.UNAVAILABLE -> Unit
                    }
                },
                onBack = { navigation.backFromCombined(serverConnected = server != null) }
            )
        } else if (section == Section.SEEDING) {
            val connectedForDryRun = server
            val scopeForDryRun = aliasScope
            // Read-only "Check current transfers": this device, the connected rTorrent account
            // while it is still this exact session, and each connected typed client.
            val dryRun = remember(connectedForDryRun, scopeForDryRun, combinedProtocolProfiles) {
                LiveSeedingDryRunSource(context, connectedForDryRun, scopeForDryRun,
                    { server === connectedForDryRun && aliasScope == scopeForDryRun }, combinedProtocolProfiles)
            }
            SeedingRulesScreen(seedingEnvironments, dryRun = dryRun, onBack = { leaveTool() })
        } else if (section == Section.MEDIA) {
            MediaSettingsScreen(onBack = { leaveTool() })
        } else if (section == Section.ROUTING) {
            SmartRoutingSettingsScreen(smartRoutingTargets, onBack = { leaveTool() })
        } else if (section == Section.DISCOVER) {
            // A chosen result enters the one Add intake exactly like an Android share.
            io.github.gamesbyian.chunks.discovery.DiscoverScreen(onBack = { leaveTool() },
                onReviewAdd = retainedAddOwner::offerAdd,
                qBittorrentProfiles = savedProtocolProfiles.filter { it.backend == RemoteBackendKind.QBITTORRENT })
        } else if (section == Section.CREATE) {
            val shownCreateRequest = createRequest
            io.github.gamesbyian.chunks.create.CreateTorrentScreen(
                onBack = {
                    createRequest = null
                    retainedAddOwner.createSource.value = null
                    leaveTool()
                },
                shared = shownCreateRequest,
                // An older source scan may settle after a newer Share. Its
                // acknowledgement must never consume that newer request.
                onSharedConsumed = {
                    if (createRequest === shownCreateRequest) createRequest = null
                },
                retainedSourceState = retainedAddOwner.createSource,
                seedTargets = remember(server, aliasScope, combinedProtocolProfiles) {
                    io.github.gamesbyian.chunks.create.createSeedTargets(context, remoteSession.server, aliasScope, combinedProtocolProfiles)
                },
                isSourceCurrent = {
                    section == Section.CREATE && (createRequest == null || createRequest === shownCreateRequest)
                }
            )
        } else if (section in setOf(Section.ADD_CHOOSE, Section.LOCAL, Section.OPTIONS)) {
            UniversalAddRoute(
                target = if (section == Section.ADD_CHOOSE) addDestination else UniversalAddRouteTarget.Local,
                localPane = when (section) {
                    Section.ADD_CHOOSE -> LocalPane.ADD
                    Section.OPTIONS -> LocalPane.OPTIONS
                    else -> LocalPane.TRANSFERS
                },
                local = localContent,
                remote = if (!addTargetIsAuthenticated && wanted.addProfile == null) null else ({
                    // One gate for the wait and for the form, so an unlock isn't asked for twice.
                    RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(wanted.addScope.orEmpty())?.let { privacyScope ->
                        RemoteTransferPrivacyGate(scope = privacyScope, onBack = ::returnFromAdd, controlsInContent = true) {
                            if (addTargetIsAuthenticated) remoteAddContent()
                            else if (wanted.addProfile != null) WaitingAdd(addDestinationPicker, ::returnFromAdd) {
                                ReconnectNotice(wanted.addProfile.label, reconnect, wanted.addScope.orEmpty(),
                                    onTry = { connection.connectSavedForAdd(wanted.addProfile) }, onSignIn = { connection.openSavedLogin(wanted.addProfile) })
                            }
                        }
                    }
                }),
                protocol = protocolAddContent,
                destinationPicker = addDestinationPicker,
                onBack = ::returnFromAdd
            )
        } else if (inventoryOwner != null) {
            BiglyAccountScreen(inventoryOwner, onVerified = { read ->
                check(read.owner === inventoryAccount)
                if (transientReadOnlyProfile?.id == inventoryOwner.id) {
                    transientReadOnlyProfile = null
                    if (verifiedReadOnlyProfileId == inventoryOwner.id) verifiedReadOnlyProfileId = null
                }
                val known = inventoryOwner.saved
                val ticket = inventoryOwner.rememberTicket
                when {
                    known != null -> {
                        check(savedProtocolProfiles.any { it == known })
                        "BiglyBT · " + known.label + " · Reconnected"
                    }
                    ticket == null -> tr("main_activity.biglybt_connected_without_saving", "BiglyBT · Connected without saving")
                    else -> {
                        val roster = savedConnections.rememberInventory(read, ticket)
                        check(inventoryAccount === inventoryOwner && RemoteCredentialLock.current(ticket))
                        val profile = roster?.firstOrNull { it.id == inventoryOwner.id }
                        if (roster != null && profile != null) {
                            savedConnections.publishVerifiedProtocols(roster)
                            tr("main_activity.biglybt_saved_connection", "BiglyBT · {profileLabel} · Saved connection", profile.label)
                        } else tr("main_activity.biglybt_connected_but_this_login_could_not",
                            "BiglyBT · Connected but this login could not be saved")
                    }
                }
            }, view = { profile ->
                check(inventoryAccount === inventoryOwner && profile.id == inventoryOwner.id &&
                    profile.backend == RemoteBackendKind.BIGLYBT && profile.operations == null)
                inventoryOwner.saved?.let { saved -> check(savedProtocolProfiles.any { it == saved }) }
                val stored = savedProtocolProfiles.singleOrNull { it.id == profile.id }
                check(stored == null || (stored.backend == profile.backend && stored.credentials == inventoryOwner.credentials))
                // Use the roster generation for ownership, never as the observation timestamp.
                transientReadOnlyProfile = if (stored == null) profile else
                    profile.copy(verifiedAtMillis = stored.lastVerifiedAtMillis, label = stored.label)
                verifiedReadOnlyProfileId = profile.id
                inventoryAccount = null
                navigation.showClientFromConnections(profile.id)
            }, close = {
                inventoryAccount = null
                RemoteCredentialLock.invalidate()
            })
        } else if (connectedScreenRemote == null || section == Section.SERVER) {
            ConnectionScreen(
                addLogin = connectionUi.addLogin,
                setupImport = setupImport,
                setupSignIn = setupSignIn,
                savedClients = portableClients.clients,
                onRestoredConnections = savedConnections::reload,
                openClientSettings = catalogUi.clientSettingsRequested,
                onClientSettingsOpened = { catalogUi.clientSettingsRequested = null },
                onLeaveClientSettings = { if (navigation.screensBehind.isNotEmpty()) leaveTool() },
                connectedSessionName = server?.let {
                    savedProfiles.firstOrNull { profile ->
                        profile.id == io.github.gamesbyian.chunks.model.EnvironmentSnapshots
                            .serverIdOfAliasScope(aliasScope)?.value
                    }?.label ?: tr("main_activity.connected_rtorrent_client", "Connected rTorrent client")
                },
                connectedProfileId = server?.let { io.github.gamesbyian.chunks.model.EnvironmentSnapshots
                    .serverIdOfAliasScope(aliasScope)?.value },
                connectedSessionVerified = !stale && error == null,
                connectedVersion = version,
                remoteForDefaultFolder = server,
                savedDefaultFolder = remember(aliasScope, recentPlaceRevision) {
                    if (aliasScope.isBlank()) null
                    else runCatching { recentPlaceStore.savedDefault(aliasScope) }.getOrNull()
                },
                onSaveDefaultFolder = { newDefault ->
                    val saved = aliasScope.isNotBlank() && server != null && runCatching {
                        recentPlaceStore.setSavedDefault(aliasScope, newDefault)
                    }.getOrDefault(false)
                    if (saved) recentPlaceRevision++
                    saved
                },
                connectedRequestedView = requestedView,
                onSelectConnectedView = { requestedView = it },
                onLoadConnectedView = refresh,
                onConnectedSeedingRules = { openTool(Section.SEEDING, Section.SERVER) },
                onViewConnectedTransfers = {
                    io.github.gamesbyian.chunks.model.EnvironmentSnapshots
                        .serverIdOfAliasScope(aliasScope)?.value?.let { id ->
                            navigation.showClientFromConnections(id)
                        }
                },
                onDisconnectCurrent = { connection.disconnect() },
                onAddConnection = connection::startNewConnection,
                endpoint = endpoint, username = username, secret = secret,
                connectionName = connectionName, onConnectionName = connection.form::typeName,
                rpcPath = rpcPath, onRpcPath = connection.form::typeRpcPath,
                error = error, loading = loading,
                diagnostics = connectionUi.connectDiagnostics,
                onCancelConnect = connection::cancelConnect,
                rememberLogin = rememberLogin, savedLoginPresent = savedLoginPresent,
                savedProfiles = savedProfiles, credentialNotice = credentialNotice,
                enableAdditionalProtocols = true,
                chosenBackend = chosenBackend,
                onChosenBackend = connection::chooseBackend,
                delugeDaemonHostId = connectionUi.delugeDaemonHostId,
                onDelugeDaemonHostId = { connectionUi.delugeDaemonHostId = it; connectionUi.readOnlyBackendError = null },
                readOnlyBackendError = connectionUi.readOnlyBackendError,
                onConnectReadOnlyBackend = { showDaemons ->
                    connection.connectChosenClient(context, showDaemons) { inventoryAccount = it }
                },
                onConnectTransmission = { headers ->
                    connection.connectChosenClient(context, {}, transmissionHeaders = headers) { inventoryAccount = it }
                },
                readOnlySavedProfiles = savedProtocolProfiles,
                connectedTransientProtocolProfile = transientReadOnlyProfile,
                readOnlyConnectedProfileId = verifiedReadOnlyProfileId,
                onViewReadOnlyProfile = view@{ profile, panel ->
                    if (profile.backend == RemoteBackendKind.BIGLYBT) {
                        if (!loading && savedProtocolProfiles.any { it == profile })
                            inventoryAccount = BiglyAccount(profile.credentials, profile.label, saved = profile, initialPanel = panel)
                        return@view
                    }
                    // The immutable typed client ID selects only a read-only
                    // Combined view. No auth secret, Add or command is handed off.
                    navigation.showClientFromConnections(profile.id)
                },
                onRenameReadOnlyProfile = { profile, newLabel -> savedConnections.renameProtocol(profile.id, newLabel) },
                onForgetReadOnlyProfile = connection::forgetClient,
                onSelectProfile = connection::selectSavedProfile,
                onRenameProfile = { profile, label -> savedConnections.renameRTorrent(profile.id, label) },
                onForgetProfile = connection::forgetProfile,
                onRememberLogin = { enabled -> savedConnections.setRemembering(scope, enabled) },
                onForgetLogin = connection::forgetEveryLogin,
                onOpenProfileTransfers = { profile ->
                    // This is a view filter, never an implicit Connect or a write.
                    // The encrypted roster's immutable ID is the only selector.
                    navigation.showClientFromConnections(profile.id)
                },
                onLocalZipReview = { openTool(Section.ARCHIVES, Section.SERVER) },
                onInspectSnapshot = { section = Section.SNAPSHOT_INSPECT },
                onLocalEngine = {
                    connectionUi.addLogin.abandon()
                    navigation.openLocal()
                },
                onCreateTorrent = { openTool(Section.CREATE, Section.SERVER) },
                onEndpoint = connection.form::typeEndpoint, onUsername = connection.form::typeUsername,
                onSecret = connection.form::typedSecret,
                onConnect = { connection.connect() }
            )
        } else {
            val connectedRemote = connectedScreenRemote
            val remotePrivacyScope = remember(aliasScope) {
                RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(aliasScope)
            }
            if (remotePrivacyScope == null) {
                // Never present a connected rTorrent queue with an ambiguous
                // account identity; scope policies could otherwise be bypassed.
                Text(tr("main_activity.cannot_verify_which_rtorrent_profile_owns_these",
                    "Cannot verify which rTorrent profile owns these transfers. Go to the local device client or reconnect securely."),
                    color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = navigation::openLocal,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(tr("common.transfers_on_this_device", "Transfers on this device"))
                }
            } else {
                RemoteTransferPrivacyGate(
                    scope = remotePrivacyScope,
                    onBack = navigation::openLocal,
                    controlsInContent = true
                ) {
            val beginRemoteMutation: () -> Boolean = { connection.beginMutation(connectedRemote) }
            val settledRemoteMutation: () -> Unit = { connection.settledMutation(connectedRemote) }
            if (error != null) {
                RefreshProblemNotice(error.orEmpty(), refreshing = loading, onRefresh = refresh,
                    // Signing in again is the real repair for a refused login.
                    onOpenServer = if (connectionUi.loginRefusedError != null && connectionUi.loginRefusedError == error)
                        ({ section = Section.SERVER }) else null)
            }
            // Per-account list position survives visiting Places, Server or
            // other routes; a different account starts at the top.
            val remoteListState = remember(remoteList.listTag) { remoteList.listState() }
            when (section) {
                Section.TRANSFERS -> RemoteEnvironmentCompositionBoundary(aliasScope, connectedRemote) {
                    TransfersScreen(
                    listState = remoteListState,
                    lifecycleActivity = { operationActivity.remoteLifecycle.value = it },
                    copyActivity = { operationActivity.remoteCopy.value = it },
                    remote = connectedRemote, onLifecycleSettled = settledRemoteMutation,
                    onMutationStarted = beginRemoteMutation,
                    aliasStore = remoteList.aliasStore, aliasScope = aliasScope,
                    aliasSessions = remoteList.aliasSessions,
                    aliasRevision = remoteList.aliasRevision, onAliasSaved = remoteList::aliasesChanged,
                    list = transfers, view = currentView, loading = loading, stale = stale,
                    environmentLabel = savedProfiles.firstOrNull {
                        RemoteVerifiedUiIdentity.aliasScopeOf(it.credentials) == aliasScope
                    }?.label?.takeIf { it.isNotBlank() } ?: "rTorrent",
                    snapshotRevision = snapshotRevision,
                    progressObservedAt = transfersObservedAt,
                    addedRecord = retainedAddOwner.postAdd.remoteFor(server, aliasScope),
                    query = remoteList.query, onQuery = remoteList::search,
                    filter = remoteList.filter, onFilter = remoteList::show,
                    onClearView = remoteList::clearSearchAndFilter,
                    order = remoteList.order, direction = remoteList.direction, onSort = remoteList::sortBy,
                    onCombined = navigation::showAllClientsFromServer,
                    onRefresh = refresh, onAdd = { add.chooseSignedInClient() },
                    onReviewNames = { section = Section.NAMES },
                    onExportSnapshot = { section = Section.SNAPSHOT },
                    onInspectSnapshot = { section = Section.SNAPSHOT_INSPECT },
                    onPrepareLocal = { source ->
                        val prepared = TorrentIdentityHandoff.prepare(source.hash, source.name)
                        if (prepared != null) {
                            // The lookup belongs to the app-owned scope and the exact live session,
                            // not this composition: a configuration change keeps it, and
                            // disconnect, forget, privacy lock or a different account retires it.
                            retainedAddOwner.handoff.prepare(
                                scope = retainedAddOwner.addAttemptScope,
                                stamp = RemoteSessionStamp(connectedRemote, aliasScope),
                                currentSession = { remoteSession.server.value to remoteSession.aliasScope.value },
                                mayAct = { scope ->
                                    RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(scope)
                                        ?.let { TransferPrivacyRuntime.session.mayAct(it) } == true
                                }
                            ) {
                                // Public trackers let the local device find peers even before the
                                // server finishes. Private torrents: identity only, and their
                                // passkey-bearing tracker URLs are never read. A failed lookup
                                // still hands off the identity.
                                val trackers = try {
                                    (connectedRemote.readPublicTrackers(source.hash)
                                        as? RTorrentRemote.PublicTrackers.Urls)?.urls.orEmpty()
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (_: Exception) { emptyList() }
                                PublicTrackerHandoff.withTrackers(prepared, trackers)
                            }
                        }
                    },
                    onCopyToLocal = { magnet ->
                        retainedAddOwner.handoff.stage(
                            magnet, RemoteSessionStamp(connectedRemote, aliasScope))
                        navigation.openLocal()
                    },
                    selectedHash = remoteList.expandedHash, files = remoteList.files,
                    filesError = remoteList.filesError, filesLoading = remoteList.filesLoading,
                    onInspect = { remoteList.inspect(it, remoteSession, scope) }
                )
                }
                Section.SNAPSHOT -> {
                val snapshotAccount = server
                val inventoryRevision = snapshotRevision
                // The selected Transfers view may be filtered. Compare a backup
                // against an independently verified COMPLETE rTorrent session,
                // never the currently visible subset (which may hide jobs).
                // listCompleteSessionTransfers checks the unfiltered default
                // before and after its read and refuses unavailable coverage.
                val compareReady = snapshotAccount != null &&
                    inventoryRevision > 0 && !stale && !loading
                val verifiedInventory by androidx.compose.runtime.produceState<SnapshotServerInventory?>(
                    initialValue = null, snapshotAccount, inventoryRevision, compareReady
                ) {
                    value = null
                    if (!compareReady || snapshotAccount == null) return@produceState
                    value = try {
                        val hashes = snapshotAccount.listCompleteSessionTransfers().map { it.hash }
                        SnapshotServerInventory(snapshotAccount, inventoryRevision, hashes)
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: Exception) { null }
                }
                val comparisonHashes = verifiedInventory?.takeIf { comparison ->
                    compareReady && comparison.account === snapshotAccount &&
                        comparison.revision == inventoryRevision
                }?.hashes
                // Give the nested callback an explicit suspend function type:
                // let{} alone infers an ordinary Function1, not SuspendFunction1.
                val originalReader: suspend (String) -> ByteArray? = { hash ->
                    snapshotAccount?.readOriginalMetainfo(hash)
                }
                val snapshotAliasScope = aliasScope
                val definitionAccountLabel = RemoteVerifiedUiIdentity.removalScopeLabel(snapshotAliasScope)
                val definitionRestore = remember(snapshotAccount, inventoryRevision, snapshotAliasScope) {
                    snapshotAccount?.let { account ->
                        SnapshotRemoteDefinitionRestore(
                            account, AndroidSnapshotRestoreJournalStore(context),
                            stillCurrent = {
                                server === account && aliasScope == snapshotAliasScope &&
                                    section == Section.SNAPSHOT && snapshotRevision == inventoryRevision &&
                                    !stale && !loading
                            },
                            admitWrite = { mutationGate.tryStart() },
                            settleWrite = settledRemoteMutation
                        )
                    }
                }
                // Batch writes use the SAME exact-account mutation gate, but
                // not the pre-first-Add inventory generation: their own
                // coordinator proves the full expected roster between every
                // one-time stopped Add. A different account, screen or unsafe
                // connection state still cancels the remaining items.
                val batchDefinitionRestore = remember(snapshotAccount, snapshotAliasScope) {
                    snapshotAccount?.let { account ->
                        SnapshotRemoteBatchStoppedRestore(
                            account, AndroidSnapshotRestoreJournalStore(context),
                            stillCurrent = {
                                server === account && aliasScope == snapshotAliasScope &&
                                    section == Section.SNAPSHOT && !stale && !loading
                            },
                            admitBatch = { mutationGate.tryStart() },
                            settleBatch = settledRemoteMutation
                        )
                    }
                }
                SnapshotInventoryExportScreen(
                    transfers = transfers, view = currentView,
                    snapshotRevision = snapshotRevision,
                    stale = stale, loading = loading,
                    onBack = { leaveClientScreen() },
                    readOriginalMetainfo = if (snapshotAccount == null) null else originalReader,
                    sourceSessionIdentity = snapshotAccount,
                    accountStillCurrent = { server === snapshotAccount && aliasScope == snapshotAliasScope },
                    settingsCapture = snapshotAccount?.let { account ->
                        SnapshotSettingsCapture(
                            readAlias = { hash -> snapshotAliasScope.takeIf { it.isNotBlank() }
                                ?.let { remoteList.aliasStore.get(it, hash) } },
                            readFiles = { hash ->
                                account.readSnapshotFiles(hash).mapIndexed { index, row ->
                                    SnapshotFilePriorities.Observation(
                                        SnapshotFilePriorities.File(index, row.path, row.sizeBytes), row.priority)
                                }
                            }
                        )
                    },
                    restorePanel = {
                        SnapshotRestorePreviewPanel(
                            targetHashes = comparisonHashes.orEmpty(),
                            target = SnapshotRestoreTarget.SERVER,
                            inventoryConfirmed = comparisonHashes != null,
                            inventoryStale = stale,
                            busyEngine = loading,
                            mutationGeneration = snapshotRevision,
                            remoteDefinitionRestore = definitionRestore,
                            remoteBatchStoppedRestore = batchDefinitionRestore,
                            remoteDefinitionActionScope = scope,
                            remoteDefinitionAccountLabel = definitionAccountLabel,
                            remoteDefinitionFolderAccount = snapshotAccount,
                            onApplyAlias = { entry, generation, send ->
                                val account = snapshotAccount
                                val exactScope = snapshotAliasScope
                                if (account == null || server !== account ||
                                    aliasScope != exactScope || stale || loading ||
                                    snapshotRevision != generation) {
                                    send(tr("main_activity.the_exact_rtorrent_session_changed_compare_the",
                                        "The exact rTorrent session changed. Compare the snapshot again."))
                                } else scope.launch {
                                    try {
                                        // Read the complete authenticated session afresh.
                                        // Never rename a server torrent or its backing files.
                                        val current = account.listCompleteSessionTransfers()
                                            .singleOrNull { it.hash.equals(entry.infoHashV1, true) }
                                        if (server !== account || aliasScope != exactScope ||
                                            stale || loading || snapshotRevision != generation) {
                                            send(tr("main_activity.the_rtorrent_session_changed_no_alias_was",
                                                "The rTorrent session changed. No alias was applied."))
                                        } else {
                                            var saved = false
                                            val feedback = withContext(Dispatchers.IO) {
                                                applyRemoteSnapshotAlias(remoteList.aliasStore, exactScope,
                                                    entry, current) { saved = true }
                                            }
                                            if (saved) remoteList.aliasesChanged()
                                            send(feedback)
                                        }
                                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        send(tr("main_activity.could_not_confirm_this_remote_clients_current",
                                            "Could not confirm this remote client's current transfer. No alias was applied."))
                                    }
                                }
                            },
                            readRemotePriorityReview = { entry ->
                                val account = snapshotAccount
                                val expectedScope = snapshotAliasScope
                                if (account == null || server !== account ||
                                    aliasScope != expectedScope || stale || loading) null
                                else {
                                    // The visible main view can omit jobs. Independently read the
                                    // complete, unfiltered exact-account session before AND after
                                    // asking for this one torrent's file priorities.
                                    val prior = account.listCompleteSessionTransfers()
                                        .singleOrNull { it.hash.equals(entry.infoHashV1, true) }
                                    if (prior == null) null
                                    else {
                                        val observed = account.readSnapshotFiles(entry.infoHashV1)
                                        val after = account.listCompleteSessionTransfers()
                                            .singleOrNull { it.hash.equals(entry.infoHashV1, true) }
                                        if (server !== account || aliasScope != expectedScope ||
                                            stale || loading || after == null ||
                                            prior.name != after.name ||
                                            prior.directory != after.directory ||
                                            prior.sizeBytes != after.sizeBytes) null
                                        else SnapshotRemotePriorityComparison.plan(entry, after, observed)
                                    }
                                }
                            },
                            onApplyRemotePriorities = { entry, review, generation, send ->
                                val account = snapshotAccount
                                val expectedScope = snapshotAliasScope
                                if (account == null || server !== account ||
                                    aliasScope != expectedScope || stale || loading ||
                                    snapshotRevision != generation) {
                                    send(tr("main_activity.the_exact_rtorrent_session_changed_no_priorities",
                                        "The exact rTorrent session changed. No priorities were submitted."))
                                } else scope.launch {
                                    val result = try {
                                        SnapshotRemotePriorityApply.apply(
                                            accountScope = expectedScope,
                                            entry = entry, reviewed = review,
                                            confirmed = true,
                                            stillCurrent = {
                                                server === account && aliasScope == expectedScope &&
                                                    !stale && !loading && snapshotRevision == generation
                                            },
                                            port = object : SnapshotRemotePriorityApply.Port {
                                                override suspend fun completeSession(): List<RemoteTransfer> =
                                                    account.listCompleteSessionTransfers()
                                                override suspend fun readFiles(hash: String): List<RemoteFile> =
                                                    account.readSnapshotFiles(hash)
                                                override suspend fun setFilePriority(
                                                    hash: String, index: Int, path: String,
                                                    sizeBytes: Long, expected: Int, desired: Int
                                                ): io.github.gamesbyian.chunks.rpc.FilePriorityOutcome =
                                                    account.setFilePriority(hash, index, path,
                                                        sizeBytes, expected, desired)
                                            }
                                        )
                                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        SnapshotRemotePriorityApply.Result(
                                            SnapshotRemotePriorityApply.Outcome.NEEDS_READ_ONLY_REVIEW,
                                            0, review.changeCount)
                                    }
                                    if (result.verifiedWrites > 0) snapshotRevision++
                                    send(when (result.outcome) {
                                        SnapshotRemotePriorityApply.Outcome.VERIFIED ->
                                            tr("main_activity.all_rtorrent_priority_changes_verified_no_start",
                                                "All {verifiedWrites} rTorrent priority changes verified. No Start/Stop operation was " +
                                                "submitted.",
                                                result.verifiedWrites)
                                        SnapshotRemotePriorityApply.Outcome.NO_CHANGES ->
                                            tr("main_activity.saved_priorities_already_match_no_write_submitted",
                                                "Saved priorities already match; no write submitted.")
                                        SnapshotRemotePriorityApply.Outcome.REFUSED ->
                                            tr("main_activity.priority_restore_refused_before_writing_review_again",
                                                "Priority restore refused before writing. Review again.")
                                        SnapshotRemotePriorityApply.Outcome.STALE ->
                                            tr("main_activity.the_session_or_file_layout_changed_no",
                                                "The session or file layout changed. No write submitted.")
                                        SnapshotRemotePriorityApply.Outcome.NEEDS_READ_ONLY_REVIEW ->
                                            tr("main_activity.stopped_after_verified_changes_a_write_or",
                                                "Stopped after {verifiedWrites} verified changes. A write or postcondition may be " +
                                                "uncertain; check current priorities read-only. Nothing was retried.",
                                                result.verifiedWrites)
                                    })
                                }
                            },
                            onPrepareAdd = { document ->
                                // This archive entry is a new source with no standalone
                                // document to archive or remove, even if the bytes coincide
                                // with an earlier Android document.
                                if (add.prepareRemoteTorrent(document)) add.chooseSignedInClient()
                                else android.widget.Toast.makeText(context,
                                    tr("common.finish_the_current_add_review_before_preparing",
                                        "Finish the current Add review before preparing another source."),
                                    android.widget.Toast.LENGTH_LONG).show()
                            },
                            onPrepareMagnet = { link ->
                                add.prepareRemoteMagnet(link)
                                add.chooseSignedInClient()
                            }
                        )
                    }
                )
                }
                Section.SNAPSHOT_INSPECT -> LocalTransferPrivacyGate(
                    scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE,
                    onBack = { leaveClientScreen() }
                ) {
                    SnapshotDocumentInspectScreen(add::reviewSnapshotSource,
                        onBack = { leaveClientScreen() })
                }
                Section.ARCHIVES -> LocalTransferPrivacyGate(
                    scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE,
                    onBack = { leaveTool() }
                ) {
                    LocalZipReviewScreen(onBack = { leaveTool() })
                }
                Section.LOCAL -> Unit // Composed by the independent local gate above.
                Section.SEEDING -> Unit // Composed by the top-level route above.
                Section.MEDIA -> Unit // Composed by the top-level route above.
                Section.COMBINED -> Unit // Composed by the top-level route above.
                Section.CREATE -> Unit // Composed by the shared Create route above.
                Section.PLACES -> PlacesScreen(transfers) { path ->
                    remoteAddSessions.forAccount(aliasScope)
                        .takeUnless { it.alreadyAttempted }?.destination = path
                    add.chooseSignedInClient()
                }
                Section.NAMES -> {
                    val nameScope = aliasScope
                    val nameGeneration = snapshotRevision
                    AliasBatchReviewScreen(
                        transfers = transfers, aliasStore = remoteList.aliasStore,
                        aliasScope = aliasScope, aliasRevision = remoteList.aliasRevision,
                        onAliasesChanged = remoteList::aliasesChanged,
                        generation = nameGeneration,
                        canCopy = {
                            section == Section.NAMES && server === connectedRemote && aliasScope == nameScope &&
                                snapshotRevision == nameGeneration && !loading && !stale
                        },
                        onBack = { leaveClientScreen() }
                    )
                }
                Section.ORGANIZE -> OrganizeScreen(transfers, aliasScope, remoteList.aliasStore, remoteList.aliasRevision)
                Section.SERVER -> ServerScreen(
                    version = version, displayedView = currentView,
                    requestedView = requestedView, onRequestedView = { requestedView = it },
                    loading = loading, stale = stale, count = transfers.size,
                    credentialNotice = credentialNotice,
                    savedLoginPresent = savedLoginPresent,
                    onForgetLogin = connection::forgetEveryLoginKeepingConnection,
                    onRefresh = refresh,
                    onSeedingRules = { openTool(Section.SEEDING, Section.SERVER) },
                    environmentLabel = serverEnvironmentLabel(aliasScope),
                    onDisconnect = {
                        connectionUi.addLogin.abandon()
                        connection.disconnect()
                    }
                )
                // These destinations render above, before remote-only routing.
                else -> Unit
            }
                } // RemoteTransferPrivacyGate: all remote tabs/actions protected.
            } // Connected local/remote route split.
        }
        } // scrollable/independent destination viewport
        RootTransferActivityForSection(section, addActivityByEnvironment, retainedAddOwner.reveal,
            reviewActivityAdd, remoteId, aliasScope, combinedProtocolProfiles, verifiedReadOnlyProfileId,
            refresh, operationActivity)
        AuthenticatedTransfersFooter(
            optionsOpen = null,
            onTransfers = {
                connectionUi.addLogin.abandon()
                // One canonical catalog in local-only, remote-only and mixed
                // modes. Its chips change view scopes only; this route grants
                // no engine, server or per-job mutation authority.
                val retappingList = navigation.footerTransfers()
                // Re-tapping Transfers is useful even when already on this
                // list: return to its first row without resetting search,
                // filter, exact environment selection or any Add draft.
                // Only a re-tap of the already-visible list requests its top.
                if (retappingList) scope.launch { combinedListState.scrollToItem(0) }
                // Returning to Transfers re-reads the current server (read-only, fenced by the
                // mutation gate), as ruTorrent/Transdroid lists do; otherwise a magnet stays
                // listed under its pre-metadata name until some unrelated write settles.
                refresh()
            },
            onAdd = {
                connectionUi.addLogin.abandon()
                section = Section.ADD_CHOOSE
            },
            onOptions = {
                connectionUi.addLogin.abandon()
                localNavigation.returnToOptionsIndexIfOpen(scope)
                section = Section.OPTIONS
            },
            onConnections = navigation::footerConnections,
            addDescription = tr("common.add_a_torrent", "Add a torrent"),
            activeDestination = footerDestinationForVisibleScreen(section.name, server != null, navigation.screensBehind.lastOrNull()?.name)
        )
    }
}

internal fun readableFailure(failure: Exception): String = when (failure) {
    is RemoteSmartConnect.ConnectionFailed -> failure.message.orEmpty()
    // A real HTTP status from the transport says more than "network error".
    is io.github.gamesbyian.chunks.rpc.RpcHttpStatusException -> httpStatusExplanation(failure.status)
    is io.github.gamesbyian.chunks.rpc.TransportFailure ->
        if (failure.stage == io.github.gamesbyian.chunks.rpc.TransportFailure.Stage.UNKNOWN)
            tr("main_activity.network_or_proxy_error_check_your_network",
                "Network or proxy error. Check your network and connection settings.")
        else failure.stage.explanation
    is java.net.UnknownHostException -> tr("main_activity.the_host_name_could_not_be_resolved", "The host name could not be resolved.")
    is java.net.SocketTimeoutException -> tr("main_activity.the_remote_client_did_not_respond_before",
        "The remote client did not respond before the timeout. If a command was submitted, its outcome must be checked before " +
        "retrying.")
    is java.net.ConnectException -> tr("main_activity.the_host_did_not_accept_the_connection", "The host did not accept the connection.")
    is java.io.IOException -> tr("main_activity.network_or_proxy_error_check_your_network",
        "Network or proxy error. Check your network and connection settings.")
    else -> tr("main_activity.the_remote_client_returned_an_incompatible_or",
        "The remote client returned an incompatible or unsupported RPC response. Check its configuration before retrying an " +
        "operation.")
}

/** Plain-language meaning of an observed gateway HTTP status; never a retry instruction for writes. */
internal fun httpStatusExplanation(status: Int): String = when (status) {
    401, 403 -> tr("main_activity.the_server_refused_this_login_http_its",
        "The server refused this login (HTTP {status}). Its password or access may have changed. Open Connections, Disconnect, then " +
        "sign in again; your torrents are unchanged.",
        status)
    407 -> tr("main_activity.a_proxy_between_this_device_and_the",
        "A proxy between this device and the host requires its own login (HTTP 407).")
    429 -> tr("main_activity.the_server_is_limiting_requests_http_429",
        "The server is limiting requests (HTTP 429). Wait a moment, then refresh.")
    in 500..599 -> tr("main_activity.the_servers_web_gateway_returned_http_it",
        "The server's web gateway returned HTTP {status}. It may be restarting or overloaded; refresh again shortly.",
        status)
    else -> tr("main_activity.the_server_returned_http_for_this_list", "The server returned HTTP {status} for this list request.", status)
}

/** True for an observed login refusal, where the repair is signing in again. */
internal fun isLoginRefused(failure: Exception): Boolean =
    failure is io.github.gamesbyian.chunks.rpc.RpcHttpStatusException &&
        (failure.status == 401 || failure.status == 403)

/** Navigation memory only: never contains an Add source, credential, selection or write authority. */
private class LocalNavigationMemory(
    val localListScroll: androidx.compose.foundation.ScrollState,
    val localAddScroll: androidx.compose.foundation.ScrollState,
    val localOptionsScroll: androidx.compose.foundation.ScrollState,
    val localSearch: androidx.compose.runtime.MutableState<String>,
    val localOptionsSearch: androidx.compose.runtime.MutableState<String>,
    val localOptionsCategory: androidx.compose.runtime.MutableState<OptionsCategory?>,
    val localOptionsReturnQuery: androidx.compose.runtime.MutableState<String>,
    val localOptionsIndexScroll: androidx.compose.runtime.MutableState<Int>
) {
    fun returnToOptionsIndexIfOpen(scope: kotlinx.coroutines.CoroutineScope) {
        if (localOptionsCategory.value != null) {
            localOptionsCategory.value = null
            localOptionsSearch.value = localOptionsReturnQuery.value
            scope.launch {
                androidx.compose.runtime.withFrameNanos { }
                localOptionsScroll.scrollTo(localOptionsIndexScroll.value)
            }
        }
    }
}

@Composable
private fun rememberLocalNavigationMemory(): LocalNavigationMemory {
    val localListScroll = rememberScrollState()
    val localAddScroll = rememberScrollState()
    val localOptionsScroll = rememberScrollState()
    val localSearch = rememberSaveable { mutableStateOf("") }
    val localOptionsSearch = rememberSaveable { mutableStateOf("") }
    val localOptionsCategory = rememberSaveable { mutableStateOf<OptionsCategory?>(null) }
    val localOptionsReturnQuery = rememberSaveable { mutableStateOf("") }
    val localOptionsIndexScroll = rememberSaveable { mutableStateOf(0) }
    return remember(
        localListScroll, localAddScroll, localOptionsScroll, localSearch,
        localOptionsSearch, localOptionsCategory, localOptionsReturnQuery, localOptionsIndexScroll
    ) {
        LocalNavigationMemory(
            localListScroll, localAddScroll, localOptionsScroll, localSearch,
            localOptionsSearch, localOptionsCategory, localOptionsReturnQuery, localOptionsIndexScroll)
    }
}

// Keep inline roster transformations out of the large Compose host.
private fun settingsShortcuts(
    savedProtocolProfiles: List<RememberedRemoteProtocolProfiles.Profile>,
    savedProfiles: List<RememberedRemoteProfileRoster.Profile>
) =
    savedProtocolProfiles.map { SavedClientSettingsShortcut(it.id, it.label, RemoteProtocolLabels.kind(it.backend)) } +
        savedProfiles.map { SavedClientSettingsShortcut(it.id, it.label, "rTorrent") }

private fun combinedSavedProfiles(savedProfiles: List<RememberedRemoteProfileRoster.Profile>) =
    savedProfiles.map { profile ->
        CombinedSavedProfile(profile.id, profile.label + " · " + profile.address,
            aliasScope = RemoteVerifiedUiIdentity.aliasScopeOf(profile.credentials),
            // Read-only "main" list with this profile's own saved credentials (HTTPS enforced).
            listOnly = { verifiedSavedProfileMainInventory(profile.credentials) },
            shortLabel = profile.label,
            liveProgress = { verifiedLiveProgress(profile.credentials) })
    }

private fun protocolAddDestinations(combinedProtocolProfiles: List<CombinedReadOnlyProtocolProfile>) =
    combinedProtocolProfiles.filter { it.addOperations != null }
        .map { UniversalAddSavedDestination(it.id, it.label, RemoteProtocolLabels.kind(it.backend)) }

private fun otherSavedDestinations(
    savedProfiles: List<RememberedRemoteProfileRoster.Profile>, verifiedAddRemoteScope: String?
) =
    savedProfiles.filterNot { profile ->
        eligibleUniversalAddRemote(verifiedAddRemoteScope,
            RemoteVerifiedUiIdentity.aliasScopeOf(profile.credentials))
    }.map { UniversalAddSavedDestination(it.id, it.label) }

private fun eligibleSeedingEnvironments(
    savedProfiles: List<RememberedRemoteProfileRoster.Profile>, aliasScope: String, connected: Boolean,
    combinedProtocolProfiles: List<CombinedReadOnlyProtocolProfile>
): List<SeedingEnvironment> =
    buildList {
        add(SeedingEnvironment.local())
        savedProfiles.forEach { add(SeedingEnvironment.server(it.credentials.endpoint, it.credentials.username)) }
        if (connected && aliasScope.isNotBlank())
            add(SeedingEnvironment.server(aliasScope.substringBefore('\u0000'), aliasScope.substringAfter('\u0000', "")))
        combinedProtocolProfiles.filter { it.operations != null || it.rulePreviewOnly }.forEach {
            add(SeedingEnvironment(io.github.gamesbyian.chunks.seeding.RemoteSeeding.protocolEnvironment(it.id),
                it.label, server = true, previewOnly = it.rulePreviewOnly, ariaCapAuthority = it.ariaCapAuthority))
        }
    }.distinctBy { it.id }

private fun configuredPaletteIdentities(
    aliasScope: String, savedProfiles: List<RememberedRemoteProfileRoster.Profile>,
    combinedProtocolProfiles: List<CombinedReadOnlyProtocolProfile>
) =
    buildList {
        add(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL)
        io.github.gamesbyian.chunks.model.EnvironmentSnapshots
            .serverIdOfAliasScope(aliasScope)?.let { add(it) }
        savedProfiles.forEach { profile ->
            runCatching { io.github.gamesbyian.chunks.model.EnvironmentId(profile.id) }
                .getOrNull()?.let { add(it) }
        }
        combinedProtocolProfiles.forEach { profile ->
            add(profile.environment)
        }
    }.distinct()

private fun configuredRoutingTargets(
    savedProfiles: List<RememberedRemoteProfileRoster.Profile>,
    combinedProtocolProfiles: List<CombinedReadOnlyProtocolProfile>
) =
    buildList {
        add(SmartRoutingTargetChoice(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL.value, tr("common.local", "Local")))
        val eligible = combinedProtocolProfiles.filter { it.addOperations != null || it.backend == RemoteBackendKind.BIGLYBT }
            .distinctBy { it.id }
        val roster = savedProfiles.map { it.id } + eligible.map { it.id }
        savedProfiles.forEach {
            add(SmartRoutingTargetChoice(it.id, AddRouting.accountLabel(it.id, it.label, "rTorrent", roster)))
        }
        eligible.forEach {
            val label = AddRouting.accountLabel(it.id, it.label, RemoteProtocolLabels.kind(it.backend), roster)
            add(SmartRoutingTargetChoice(it.id, label))
        }
    }.distinctBy { it.environmentId }
