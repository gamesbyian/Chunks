package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import io.github.gamesbyian.chunks.local.rememberLocalToolReturnTargets
import io.github.gamesbyian.chunks.local.rememberLocalOptionsNavigation
import io.github.gamesbyian.chunks.local.LocalToolReturnTargets
import io.github.gamesbyian.chunks.local.LocalSourceRead
import io.github.gamesbyian.chunks.local.LocalSnapshotReviews
import io.github.gamesbyian.chunks.local.LocalScrollTargets
import io.github.gamesbyian.chunks.local.LocalOptionsRoutes
import io.github.gamesbyian.chunks.local.LocalOptionsPane
import io.github.gamesbyian.chunks.local.LocalOptionsNavigation
import io.github.gamesbyian.chunks.local.LocalDeviceSettings
import io.github.gamesbyian.chunks.local.LocalActionState
import android.Manifest
import android.content.Context
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.model.LocalSearchQuery
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalDefinitionBinding
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalDeleteDataPreview
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReadback
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReceipt
import io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTrackerRepairOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.canRepairMissingTrackers
import io.github.gamesbyian.chunks.engine.matchesTrackerRepair
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.model.UniversalAddDisplayProjector
import io.github.gamesbyian.chunks.snapshots.LocalInventorySnapshotPanel
import io.github.gamesbyian.chunks.snapshots.SnapshotFilePriorities
import io.github.gamesbyian.chunks.snapshots.applyLocalSnapshotAlias
import io.github.gamesbyian.chunks.snapshots.SnapshotSettingsCapture
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import io.github.gamesbyian.chunks.model.ManualCollectionPager
import io.github.gamesbyian.chunks.model.LocalQueueFilter
import io.github.gamesbyian.chunks.model.LocalQueueOrder
import io.github.gamesbyian.chunks.model.TransferSortOrdering
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotRestorePreviewPanel
import io.github.gamesbyian.chunks.snapshots.LocalBep52Restore
import io.github.gamesbyian.chunks.snapshots.SnapshotRestorePreviewV1
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotPriorityRestore
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotStoppedRestoreDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotStoppedRestoreReview
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchStoppedRestoreDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchStoppedRestoreReview
import io.github.gamesbyian.chunks.snapshots.SnapshotLocalBatchRestoreV1
import io.github.gamesbyian.chunks.snapshots.SnapshotLocalBatchRecoveryV1
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchRecoveryDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchRecoveryReview
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotRestoreFingerprint
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import io.github.gamesbyian.chunks.snapshots.SnapshotVerifiedTorrentDocumentV1
import io.github.gamesbyian.chunks.snapshots.SnapshotRestoreJournalV1
import io.github.gamesbyian.chunks.snapshots.AndroidSnapshotRestoreJournalStore
import io.github.gamesbyian.chunks.snapshots.SnapshotRestoreOnceV1
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.model.LocalBatchLifecycle
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** One engine per process. It lives only as long as Android keeps Chunks running. */
/** Adds one exact .torrent as a stopped job at the signed-in server's default Place. */
internal class LocalServerCopyLink(
    val hostLabel: String,
    val addStoppedAtDefault: suspend (ByteArray) -> io.github.gamesbyian.chunks.rpc.RemoteAddOutcome
)

/** The connected rTorrent account as seen by local-side Move Transfer. */
internal class LocalMoveServer(
    val aliasScope: String,
    val observe: suspend (String) -> TransferMove.Observation
)

/**
 * Process-memory-only reviewed local .torrent. Never Bundle/save metainfo:
 * tracker tokens may be embedded. The digest covers the WHOLE source, not
 * only the v1 infohash, so a changed same-host tracker URL cannot silently
 * acquire the user's authorization for the previously reviewed document.
 */
internal class PendingLocalAdd(
    val preview: io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview, val bytes: ByteArray,
    /** The user's own Android document, when the bytes came from one (never a fetched URL). */
    val originalDocument: Uri? = null,
    val proposedFiles: LocalMagnetFiles? = null,
    val watchedOrigin: WatchedOrigin? = null,
    val snapshotChoices: io.github.gamesbyian.chunks.snapshots.SnapshotAddChoices? = null,
    /** Peers named by the magnet this definition was reviewed from. */
    val namedPeers: List<java.net.InetSocketAddress> = emptyList()
) {
    private val reviewedSourceSha256 =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sameReviewedSource(other: PendingLocalAdd): Boolean =
        java.security.MessageDigest.isEqual(reviewedSourceSha256, other.reviewedSourceSha256)

    fun stillMatchesReviewedSource(candidate: ByteArray): Boolean =
        java.security.MessageDigest.isEqual(reviewedSourceSha256,
            java.security.MessageDigest.getInstance("SHA-256").digest(candidate))
}

/** Presentation destinations share the same local engine and Add coordinator. */
/** An explicit local handoff is only a draft. A web link still needs Get torrent,
 * strict metainfo verification, Place and the ordinary Add confirmation. */
internal fun reviewableLocalExternalText(value: String?): Boolean =
    value != null && (value.startsWith("magnet:?", ignoreCase = true) ||
        TorrentLinkCheck.inspect(value, allowHttp = true) is TorrentLinkCheck.Fetchable)

internal enum class LocalPane { TRANSFERS, ADD, OPTIONS }

/** Local Add review of a verified hybrid: format, both exact digests and where it can be added. */
internal fun hybridAddReviewText(v1: String, v2: String): String =
    tr("local_engine_screen.hybrid_bittorrent_v1_v2_torrent_v1_infohash",
        "Hybrid BitTorrent v1 + v2 torrent. v1 infohash: {v1}. v2 infohash: {v2}. This device and supported qBittorrent clients can " +
        "add hybrid documents.",
        v1, v2)


@Composable
internal fun LocalEngineScreen(
    onBack: (() -> Unit)? = null,
    pane: LocalPane = LocalPane.TRANSFERS,
    showNavigationFooter: Boolean = true,
    operationActivity: androidx.compose.runtime.MutableState<StripItem?>? = null,
    /** Opens Smart Seeding Rules; null hides the entry. */
    onSeedingRules: (() -> Unit)? = null,
    /** Options > Downloads: Smart Routing rules (suggest an Add target). */
    onSmartRouting: (() -> Unit)? = null,
    /** Options > Downloads: Discover (Enable Discovery switch and RSS/Atom feeds). */
    onDiscover: (() -> Unit)? = null,
    /** Options > Downloads: route one selected document to the shared Add owner. */
    onReviewFolderTorrent: ((ExternalAddSource.TorrentDocument) -> Unit)? = null,
    isQrSourceOwnerCurrent: () -> Boolean = { true },
    /** Options → Artwork & media info (app-wide presentation preferences). */
    onMediaSettings: (() -> Unit)? = null,
    /** App-wide local tools, reachable from Local options without leaving via the server entry. */
    onCreateTorrent: (() -> Unit)? = null,
    onZipReview: (() -> Unit)? = null,
    /** Opens the read-only All environments view; null hides the entry. */
    onCombined: (() -> Unit)? = null,
    /** Only true when no remote connection OR saved remote profile exists. */
    showFirstRunWelcome: Boolean = false,
    /** The central Connections route; no connection is attempted by navigating. */
    onConnections: (() -> Unit)? = null,
    /** Opens the connected remote client's settings directly; Connections when none is connected. */
    onRemoteClientSettings: (() -> Unit)? = null,
    /** Saved connections whose own settings a search result can open in Connections. */
    savedClientSettings: List<SavedClientSettingsShortcut> = emptyList(),
    onSavedClientSettings: ((String) -> Unit)? = null,
    /** Existing authenticated rTorrent destinations; null when no exact current account. */
    remoteEnvironmentLabel: String? = null,
    onRemotePlaces: (() -> Unit)? = null,
    onRemoteOrganize: (() -> Unit)? = null,
    onRemoteNames: (() -> Unit)? = null,
    onRemoteSnapshot: (() -> Unit)? = null,
    /** Opens the existing device Add review, without submitting or choosing Place. */
    onOpenAdd: (() -> Unit)? = null,
    /** Snapshot recovery only: open local review without rebinding a remote
     * .torrent choice or replacing the frozen snapshot restore draft. */
    onShowLocalSnapshotReview: (() -> Unit)? = null,
    /** Opens the app-wide Options destination without changing an Add draft. */
    onOpenOptions: (() -> Unit)? = null,
    initialMagnet: String? = null,
    initialTorrentUri: Uri? = null,
    /** A connected, independently privacy-gated rTorrent Add screen is available. */
    canReviewOnConnectedServer: Boolean = false,
    /** The signed-in rTorrent account for batch Copy Transfer to server; null when signed out. */
    serverCopy: LocalServerCopyLink? = null,
    /** Connected clients a saved Smart Routing permission could copy a new magnet's job to. */
    lateCopyTargets: List<ProtocolMoveTarget> = emptyList(),
    /** The connected rTorrent account, for Move Transfer checks; null when signed out. */
    moveServer: LocalMoveServer? = null,
    onTorrentConsumed: (Uri) -> Unit = {},
    onPrefillConsumed: () -> Unit = {},
    /** Pre-fills the list search (for example an exact infohash from All environments). */
    initialSearch: String? = null,
    onSearchConsumed: () -> Unit = {},
    /** Reports each Add the local device engine acknowledged and read back, by its exact hash. */
    onAcknowledgedAdd: (io.github.gamesbyian.chunks.model.UnifiedTransferKey) -> Unit = {},
    onViewAddTransfer: ((String) -> Unit)? = null,
    /** The Local options tool just closed ("SEEDING", "CREATE", "ARCHIVES"); its button regains focus. */
    returnFocusTool: String? = null,
    onReturnFocusConsumed: () -> Unit = {},
    onPrepareRemote: ((String) -> Unit)? = null,
    /** Explicit remote review: a current reviewed source carries its provenance;
     * a transfer export passes null and cannot inherit an Android document. */
    onPrepareRemoteTorrent: ((ByteArray, PendingLocalAdd?) -> Boolean)? = null,
    /**
     * Navigation-only state owned by the caller so that leaving for All
     * environments, Seeding rules or a server and returning keeps the list
     * position and search. Never carries selections or confirmations.
     */
    listScroll: androidx.compose.foundation.ScrollState? = null,
    searchState: androidx.compose.runtime.MutableState<String>? = null,
    optionsSearchState: androidx.compose.runtime.MutableState<String>? = null,
    optionsCategoryState: androidx.compose.runtime.MutableState<OptionsCategory?>? = null,
    optionsReturnQueryState: androidx.compose.runtime.MutableState<String>? = null,
    optionsIndexScrollState: androidx.compose.runtime.MutableState<Int>? = null,
    /**
     * Typed magnet draft held by the caller in process memory, so visiting All
     * environments or Seeding rules does not discard it. Never saved to
     * instance state: a magnet may carry a private tracker passkey.
     */
    magnetDraftState: androidx.compose.runtime.MutableState<String>? = null,
    /** Non-secret Add intent survives navigation independently of the saved default. */
    addPlaceState: androidx.compose.runtime.MutableState<String?>? = null,
    addFolderState: androidx.compose.runtime.MutableState<String>? = null,
    addStartState: androidx.compose.runtime.MutableState<Boolean>? = null,
    addArtworkState: androidx.compose.runtime.MutableState<Boolean>? = null,
    addDisclosures: UniversalAddDisclosures? = null,
    onLeaveAdd: (() -> Unit)? = null,
    /** Shared source-first Add target selector, embedded without creating a second route. */
    addDestinationPicker: (@Composable () -> Unit)? = null,
    /** One parent-owned optional Chunks list label across local/server draft switches. */
    addAliasState: androidx.compose.runtime.MutableState<String>? = null,
    externalSourceReading: Boolean = false,
    /** Reviewed .torrent bytes outlive local screen navigation, never Activity/process recreation. */
    pendingAddState: androidx.compose.runtime.MutableState<PendingLocalAdd?>? = null,
    /** App-owned process-only attempt/reconciliation authority, injected by Agent 5. */
    localAddAttemptSession: LocalAddAttemptSession? = null,
    /** ViewModel-owned Local Add lifetime, shared with remote Add. Only authorized
     * Add writes use it; screen-only list and other mutations stay screen-scoped.
     * Process death cancels it and never authorizes automatic replay. */
    addAttemptScope: kotlinx.coroutines.CoroutineScope? = null,
    /** The app-owned Add lifecycle owner shared with remote Adds; standalone screens use their own. */
    addAttemptController: UniversalAddAttemptController? = null,
    /** Read-only HTTPS metadata intake, injectable for source-replacement regression tests. */
    fetchTorrentDocument: (TorrentLinkCheck.Fetchable) -> TorrentLinkResult = { TorrentLinkFetcher().fetch(it, local = true) }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val finishInOrderStore = remember { FinishInOrderStore(context) }
    val seedingAssignments = remember { io.github.gamesbyian.chunks.seeding.PreferencesAssignmentStore(context) }
    val moveStore = remember { TransferMoveStore(context) }
    var moveRevision by remember { mutableStateOf(0) }
    val collectionStore = remember(context) { TransferCollectionStore(context) }
    val aliasStore = remember(context) { TransferAliasStore(context) }
    val aliasRevisionState = remember { mutableStateOf(0) }
    var aliasRevision by aliasRevisionState
    val nameRegistry = remember(context) { CollectionNameRegistry(context) }
    val registeredNamesState = remember {
        mutableStateOf(nameRegistry.names(TransferCollectionStore.LOCAL_ENGINE_SCOPE))
    }
    var registeredNames by registeredNamesState
    val inventory = remember { LocalDeviceInventory() }
    ObserveDeviceInventory(inventory)
    val transfers = inventory.frame.entries
    val inventoryStale = inventory.frame.stale || LocalMutationFence.revision.blocksMutations()
    LocalArchiveAutomaticObservation(transfers, inventory.acceptedAt, inventoryStale)
    val addInventoryReady = LocalUniversalAddAdapter.inventoryReadyForReview(
        inventory.confirmed, inventoryStale)
    var transferPage by remember { mutableStateOf(0) }
    val listSettings = rememberLocalTransferListSettings(context, searchState, initialSearch, onSearchConsumed)
    // View-only disclosure; no native engine work is started by these flags.
    val showLocalToolsState = rememberSaveable { mutableStateOf(false) }
    var showListOptions by rememberSaveable { mutableStateOf(false) }
    // Exact hash of the latest acknowledged local Add, for "hidden by view" only.
    var lastAdded by remember { mutableStateOf<LocalAddNotice?>(null) }
    // The search/filter in effect when that Add happened. Any later deliberate
    // view change retires the notice, so an old Add is never called "new".
    val lastAddedMayCopyLaterState = remember { mutableStateOf(false) }
    var lastAddedMayCopyLater by lastAddedMayCopyLaterState
    var lastAddedView by remember { mutableStateOf<String?>(null) }
    // The outcome text an acknowledged Add produced, with its exact hash, so
    // only that notice offers "Show new transfer". Process memory only.
    val addedOutcomeState = remember { mutableStateOf<String?>(null) }
    var addedOutcome by addedOutcomeState
    fun rememberAdded(hash: String?, outcome: String?, notice: LocalAddNotice?,
                      identity: io.github.gamesbyian.chunks.model.TorrentIdentity? = null, mayCopyLater: Boolean = false) {
        lastAddedMayCopyLater = mayCopyLater
        val key = hash?.let { localAddedKey(it, identity) }
        lastAdded = notice.takeIf { key != null }
        lastAddedView = key?.let { addedTransferViewKey(listSettings.query, listSettings.filter.name) }
        addedOutcome = outcome
        key?.let(onAcknowledgedAdd)
    }
    // Confirmed media titles are searchable too, keyed by the exact local job.
    val mediaTitles by io.github.gamesbyian.chunks.media.rememberMediaSearchTitles()
    val localAliases = rememberLocalTransferAliases(transfers, aliasStore, aliasRevision)
    val searchedTransfers = rememberLocalTransferSearch(transfers, listSettings.query, listSettings.filter,
        listSettings.order, listSettings.direction, localAliases, mediaTitles)
    val searchPending = searchedTransfers == null
    val displayedTransfers = searchedTransfers.orEmpty()
    // Changing the result set or its order always returns to page one. A new
    // engine observation does not change filter/search or silently select items.
    LaunchedEffect(listSettings.query, listSettings.filter, listSettings.order, listSettings.direction) { transferPage = 0 }
    val transferSlice = remember(displayedTransfers, transferPage) {
        ManualCollectionPager.slice(displayedTransfers, transferPage, size = 20)
    }
    val observedAdd = remember(lastAdded, transfers, inventoryStale) {
        if (inventoryStale) null else lastAdded?.observed(transfers)
    }
    val localHashes = remember(transfers) { transfers.mapNotNull { localTransferKey(it)?.storedIdentity() } }
    val knownLocalCollections = rememberDeviceCollectionNames(
        localHashes, collectionStore, registeredNames
    )
    val localReviewHolder = pendingAddState ?: remember { mutableStateOf<PendingLocalAdd?>(null) }
    var pending by localReviewHolder
    var repairSelection by remember { mutableStateOf<LocalTransferStatus?>(null) }
    val repairSelectionBusyState = remember { mutableStateOf(false) }
    var repairSelectionBusy by repairSelectionBusyState
    val repairReviewState = remember {
        mutableStateOf<Pair<LocalTransferStatus, PendingLocalAdd>?>(null)
    }
    var repairReview by repairReviewState
    // Read-only foreign partial-file offer for the reviewed .torrent and exact folder.
    // Reuse requires the person's explicit choice; it resets whenever either changes.
    val addRecoveryState = remember {
        mutableStateOf<Pair<String, io.github.gamesbyian.chunks.engine.ForeignPartialAddPlan.Offer>?>(null)
    }
    var addRecovery by addRecoveryState
    val useRecoveryState = remember { mutableStateOf(false) }
    var useRecovery by useRecoveryState
    // The admission gate is process-wide, and an accepted Add outlives the screen: see LocalActionState.
    val latestScope by rememberUpdatedState(scope)
    val latestAddScope by rememberUpdatedState(addAttemptScope)
    val latestAttempt by rememberUpdatedState(localAddAttemptSession)
    val actions = remember { LocalActionState(inventory, { latestScope }, { latestAddScope }, { latestAttempt }) }
    var message by actions.messageState
    var problemOutcome by actions.problemOutcomeState
    var busy by actions.busyState
    val originalAddDocument = localAddAttemptSession?.originalDocument ?: remember { OriginalAddDocumentState() }
    // Parent-owned private source is available to all intake callbacks, including
    // the asynchronous picker. Keep it in RAM rather than Android SavedState.
    val magnetHolder = magnetDraftState ?: remember { mutableStateOf("") }
    var magnet by magnetHolder
    // One cancellable source-read owner, shared by picker, Android handoff, HTTPS intake and snapshot review.
    val sourceRead = remember { LocalSourceRead() }
    val sourceReading = sourceRead.job != null || externalSourceReading
    val reviews = remember(localReviewHolder) { LocalSnapshotReviews(actions, sourceRead, localReviewHolder) }
    suspend fun reviewDocument(uri: Uri, shared: Boolean): Boolean? {
        val read = sourceRead.begin()
        message = if (shared) tr("local_engine_screen.opening_shared_torrent_for_review_no_download",
            "Opening shared .torrent for review. No download has started.")
            else tr("local_engine_screen.opening_torrent_for_review_your_current_draft",
                "Opening .torrent for review. Your current draft is kept until validation finishes.")
        try {
            androidx.compose.runtime.snapshotFlow { busy }.first { !it }
            val reviewed = SharedTorrentDocument.readPickedLocal(context.contentResolver, uri)
            if (!sourceRead.current(read)) return null
            pending = reviewed
            // The independently validated user-selected document supersedes
            // a previously typed URL/magnet only after a successful read.
            magnet = ""
            message = if (shared) tr("local_engine_screen.shared_torrent_reviewed_locally_confirm_its_destination",
                "Shared torrent reviewed locally. Confirm its destination and Add below.")
                else tr("local_engine_screen.torrent_reviewed_locally_confirm_its_destination_and",
                    "Torrent reviewed locally. Confirm its destination and Add below.")
            return true
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (!sourceRead.current(read)) return null
            val error = if (shared)
                tr("local_engine_screen.the_shared_file_was_unavailable_invalid_or",
                    "The shared file was unavailable, invalid or not supported .torrent metadata. No torrent was added.")
            else tr("local_engine_screen.this_document_is_not_a_supported_torrent",
                "This document is not a supported .torrent file, was inaccessible or exceeds 10 MiB.")
            actions.noteProblem(error + if (pending != null) tr("local_engine_screen.your_previous_torrent_remains_selected",
                " Your previous .torrent remains selected.") else "")
            return false
        } finally {
            sourceRead.finished(read)
        }
    }

    fun localTorrentAddWitness(stage: String) {
        if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            android.util.Log.i("ChunksLocalAdd", "CHUNKS_LOCAL_ADD_STAGE $stage")
        }
    }

    val localAttemptController = addAttemptController ?: remember(addAttemptScope, scope) {
        UniversalAddAttemptController { UniversalAddExecutionScope.select(addAttemptScope, scope) }
    }
    val addKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    fun selectTextSource(value: String) {
        sourceRead.cancel()
        initialTorrentUri?.let(onTorrentConsumed)
        // A complete, explicitly entered magnet outranks a previously
        // reviewed document. For a typed URL, keep the validated document
        // until a new fetched candidate independently validates.
        if (MagnetDraftCheck.inspect(value) is MagnetDraftCheck.Valid) pending = null
        magnet = value
    }
    // A kept draft reopens its form on return, rather than hiding it.
    val addExpandedState = rememberSaveable { mutableStateOf(magnet.isNotEmpty()) }
    var addExpanded by addExpandedState
    val finishInOrderDefaultState = remember { mutableStateOf(finishInOrderStore.defaultForNewAdds()) }
    var finishInOrderDefault by finishInOrderDefaultState
    val magnetFinishInOrderState = remember(magnet) { mutableStateOf(finishInOrderDefault) }
    var magnetFinishInOrder by magnetFinishInOrderState
    LaunchedEffect(pending?.preview?.identity) {
        if (pending != null) addExpanded = true
    }
    LaunchedEffect(initialMagnet, busy, localAddAttemptSession?.attemptedTicket, sourceReading, initialTorrentUri) {
        if (busy || localAddAttemptSession?.attemptedTicket != null) return@LaunchedEffect
        val handoff = initialMagnet ?: return@LaunchedEffect
        // Exactly one outcome per handoff, so it can never wait unseen or replay later.
        // An existing typed or reviewed source is the person's work: never replace it.
        val occupied = (magnet.isNotBlank() && magnet != handoff) || pending != null ||
            sourceReading || initialTorrentUri != null
        if (occupied) {
            message = tr("local_engine_screen.a_source_is_already_being_reviewed_here",
                "A source is already being reviewed here, so the remote job's link was not copied. Finish or clear this source, then " +
                "copy it again.")
            onPrefillConsumed()
        } else if (!reviewableLocalExternalText(handoff)) {
            message = tr("local_engine_screen.the_remote_jobs_link_could_not_be",
                "The remote job's link could not be reviewed here. Nothing was added.")
            onPrefillConsumed()
        } else {
            selectTextSource(handoff)
            addExpanded = true
            onPrefillConsumed()
        }
    }
    // Foreground clipboard prefill: read once each time the Add form opens.
    val deviceSettings = remember { LocalDeviceSettings(context, { latestScope }) }
    LaunchedEffect(deviceSettings) { deviceSettings.followDeviceSettings() }
    var clipboardPrefillOn by deviceSettings.clipboardPrefillOnState
    val clipboardFilledState = remember { mutableStateOf<String?>(null) }
    var clipboardFilled by clipboardFilledState
    val linkFetchingState = remember { mutableStateOf(false) }
    var linkFetching by linkFetchingState
    val offeredClips = remember { HashSet<String>() }
    // Returning to Chunks (for example after copying a magnet in a browser)
    // re-checks once while the Add form is open and still empty.
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // Android 10+ lets an app read the clipboard only while its window has input focus, and
    // ON_RESUME arrives before focus returns: reading then is silently denied. Read once focused.
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(pane, addExpanded, clipboardPrefillOn, resumeTick, windowFocused,
        localAddAttemptSession?.attemptedTicket) {
        // The dedicated Add destination renders the form even before the
        // legacy inline disclosure is expanded. Clipboard intake is still
        // focus-gated, one-shot and never replaces a draft or pending review.
        if ((pane != LocalPane.ADD && !addExpanded) ||
            clipboardPrefillOn != true || !windowFocused ||
            busy || localAddAttemptSession?.attemptedTicket != null) return@LaunchedEffect
        // The persisted choice is authoritative. An Options opt-out commits off the main
        // thread before this screen's cached copy updates; never fill against it. The
        // preference file is already in memory from the IO read that set the cached copy.
        if (!ClipboardMagnetPrefill.enabled(context)) {
            clipboardPrefillOn = false
            return@LaunchedEffect
        }
        val filled = ClipboardMagnetPrefill.decide(
            enabled = true, currentDraft = magnet,
            otherSourcePresent = pending != null || initialMagnet != null || initialTorrentUri != null,
            clipText = AddSourceClipboard.suggestion(context))
        // Offer each copied magnet once: never refill one the person cleared or already added.
        if (filled != null && offeredClips.add(filled)) {
            magnet = filled
            clipboardFilled = filled
        }
    }
    val addStartHolder: androidx.compose.runtime.MutableState<Boolean> =
        addStartState ?: rememberSaveable { mutableStateOf(true) }
    var startAfterAdd by addStartHolder
    val artworkHolder = addArtworkState ?: rememberSaveable { mutableStateOf(true) }
    var automaticArtwork by artworkHolder
    val mediaController = io.github.gamesbyian.chunks.media.LocalTransferMediaController.current
    val addFolderHolder: androidx.compose.runtime.MutableState<String> =
        addFolderState ?: rememberSaveable { mutableStateOf("") }
    var addFolderDraft by addFolderHolder
    // The resolved default Place for new Adds, write-probed on the IO lane.
    // Choosing another Place is optional and only offered once verified.
    val placeResolutionState = remember { mutableStateOf<LocalPlaceResolution?>(null) }
    var placeResolution by placeResolutionState
    val placeCheckState = remember { mutableIntStateOf(0) }
    var placeCheck by placeCheckState
    val addPlaceHolder = addPlaceState ?: rememberSaveable { mutableStateOf<String?>(null) }
    var currentAddPlaceId by addPlaceHolder
    val placeSavingState = remember { mutableStateOf(false) }
    var placeSaving by placeSavingState
    // Android 10: after the user answers, re-probe; a grant alone never selects
    // Downloads, the write probe and the remembered choice still decide.
    val storagePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()) { placeCheck++ }
    LaunchedEffect(placeCheck, resumeTick) {
        placeResolution = null
        placeResolution = try {
            LocalDownloadPlaces.resolveForActiveOwner(context)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            LocalPlaceResolution(null, emptyList(), tr("local_engine_screen.chunks_could_not_check_local_download_locations",
                "Chunks could not check local download locations."))
        }
    }
    val addPlaceResolution = placeResolution?.let { LocalAddPlacePolicy.resolve(it, currentAddPlaceId) }
    val place = addPlaceResolution?.selected
    val destination = place?.root
    // The app-owned LocalNativeAddObserver follow-up (UniversalAddAttemptController)
    // resolves the exact local Add identity, not this screen. The screen only
    // explains each new retained phase once, whenever it is shown.
    val localAddObservations = localAttemptController.observationRevision(
        io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL)
    LaunchedEffect(localAddObservations, localAddAttemptSession?.attemptedTicket, busy) {
        // Before noteNativeResult has captured this Add's generation receipt
        // the phase is still the write's own; explain only settled evidence.
        if (busy) return@LaunchedEffect
        val session = localAddAttemptSession ?: return@LaunchedEffect
        val ticket = session.attemptedTicket ?: return@LaunchedEffect
        val phase = session.coordinator.phase
        if (!session.notePhaseOnce(ticket, phase)) return@LaunchedEffect
        when (phase) {
            io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.VERIFIED -> {
                message = tr("local_engine_screen.the_new_local_transfer_was_verified_in",
                    "The new local transfer was verified in a fresh native list. Review the next Add when ready.")
                // A positive native registration may already have been
                // announced to Combined. Independent readback upgrades only
                // the reviewed Place/Start outcome, never sends a second notice.
                if (session.announceVerifiedRegistrationOnce(ticket))
                    rememberAdded(session.coordinator.receiptIdentity?.legacyLocator()
                        ?: ticket.intent.source.expectedInfoHash, message, session.noticeFor(ticket), session.coordinator.receiptIdentity)
            }
            io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.SESSION_CONFIRMED ->
                actions.noteProblem(tr("local_engine_screen.this_torrent_exists_on_the_local_device",
                    "This torrent exists on the local device at the reviewed location, but its Add origin is uncertain. No retry " +
                    "occurred."))
            io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.JOB_CONFIRMED_START_UNVERIFIED ->
                actions.noteProblem(if (ticket.intent.source.proposedHybrid != null)
                    tr("local_engine_screen.the_magnet_is_registered_at_the_reviewed",
                        "The magnet is registered at the reviewed location. Full metadata and payload status are not yet confirmed. " +
                        "No retry occurred.")
                else tr("local_engine_screen.the_local_job_exists_at_the_reviewed",
                    "The local job exists at the reviewed location, but the requested payload Start is unverified. No retry occurred."))
            io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.OBSERVED_UNCERTAIN ->
                actions.noteProblem(tr("local_engine_screen.a_matching_local_torrent_was_observed_but",
                    "A matching local torrent was observed, but its Place, Start or new-Add identity is unverified. No retry " +
                    "occurred."))
            else -> Unit
        }
    }
    val proposedAddDestination = remember(destination, addFolderDraft) {
        LocalOwnedAddFolder.proposed(destination, addFolderDraft)
    }
    val partialSuffixState = remember(pending?.preview?.identity, proposedAddDestination) { mutableStateOf<String?>(null) }
    var partialSuffix by partialSuffixState
    LaunchedEffect(pending?.preview?.identity, proposedAddDestination, partialSuffix) {
        addRecovery = null
        useRecovery = false
        val review = pending
        val folder = proposedAddDestination
        if (review != null && folder != null) {
            val offer = withContext(Dispatchers.IO) {
                try {
                    io.github.gamesbyian.chunks.engine.ForeignPartialAddPlan.offer(review.bytes, folder, partialSuffix)?.let { found ->
                        val privateFolder = LocalDownloadPlaces.fileRenameRoots(context).any { folder.toPath().startsWith(it.toPath()) }
                        if (privateFolder) found else found.copy(restriction = tr("local_engine_screen.reuse_needs_a_private_chunks_download_folder",
                            "Reuse needs a private Chunks download folder."))
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) { null }
            }
            addRecovery = offer?.let { review.preview.identity.encode() to it }
        }
    }
    // This is invoked *only* inside actions.mutate after the existing
    // local mutation gate has been acquired, before any IO/native call.
    // Null sessions are used only by standalone UI test harnesses until the
    // app owner injects its one process-only local coordinator.
    // actions.mutate already acquired the process-wide native gate; the
    // shared UniversalAddSubmission.admitAndRun step makes the same pure
    // admission decision as for every client, from Local's own evidence.
    fun localAddCapabilities() = io.github.gamesbyian.chunks.model.EnvironmentCapabilities.local()
    fun localAddAvailability(inventoryReadyAtClick: Boolean) = if (inventoryReadyAtClick)
        io.github.gamesbyian.chunks.model.EnvironmentAvailability.LIVE
        else io.github.gamesbyian.chunks.model.EnvironmentAvailability.STALE
    fun noteLocalAdmissionRefused(decision: io.github.gamesbyian.chunks.model.UniversalAddAdmission.Decision) =
        actions.noteProblem(tr("local_engine_screen.this_local_add_cannot_be_authorized",
            "This local Add cannot be authorized: {removeSuffix}{nothingSENT}",
            decision.explanation.removeSuffix(NOTHING_SENT), NOTHING_SENT))
    val addFolderNameInvalid = remember(addFolderDraft) {
        LocalOwnedAddFolder.normalizedName(addFolderDraft) == null
    }
    val addStorage = rememberLocalAddStoragePreflight(
        pending, destination, proposedAddDestination, placeCheck, resumeTick)
    // The ongoing notification is how Android lets downloads continue in the background.
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        // Explicit picker selection supersedes an older queued handoff. Keep
        // an already validated review until these replacement bytes validate.
        initialTorrentUri?.let(onTorrentConsumed)
        scope.launch { reviewDocument(uri, shared = false) }
    }

    val trackerRepairPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val selectedRepair = repairSelection
        repairSelection = null
        if (uri == null || selectedRepair == null) return@rememberLauncherForActivityResult
        repairSelectionBusy = true
        repairReview = null
        scope.launch {
            try {
                val reviewed = SharedTorrentDocument.readPickedLocal(context.contentResolver, uri)
                if (reviewed.preview.identity.legacyLocator() != selectedRepair.infoHash ||
                    reviewed.preview.identity.takeIf { it.v2 != null } != selectedRepair.verifiedV2Identity ||
                    reviewed.preview.v2InfoHash != null && reviewed.preview.isPrivate) {
                    actions.noteProblem(tr("local_engine_screen.this_torrent_has_a_different_infohash_the",
                        "This .torrent has a different infohash. The existing local transfer was untouched."))
                } else if (reviewed.preview.trackerCount < 1) {
                    actions.noteProblem(tr("local_engine_screen.that_torrent_contains_no_usable_tracker_announce",
                        "That .torrent contains no usable tracker announce endpoints. Nothing changed."))
                } else {
                    repairReview = selectedRepair to reviewed
                    message = tr("local_engine_screen.original_identity_verified_review_the_tracker_repair",
                        "Original identity verified. Review the tracker repair below before confirming.")
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                actions.noteProblem(tr("local_engine_screen.this_torrent_was_unavailable_invalid_or_unsupported",
                    "This .torrent was unavailable, invalid or unsupported. No tracker change occurred."))
            } finally {
                repairSelectionBusy = false
            }
        }
    }

    LaunchedEffect(initialTorrentUri, busy, localAddAttemptSession?.attemptedTicket) {
        val externalUri = initialTorrentUri ?: return@LaunchedEffect
        // Keep an incoming share queued while an earlier write is unresolved.
        if (localAddAttemptSession?.attemptedTicket != null) return@LaunchedEffect
        // A new source may arrive while an approved Add is settling. Keep it
        // queued until that operation finishes instead of letting its cleanup
        // discard the newer review. Source intake itself never authorizes Add.
        if (busy) return@LaunchedEffect
        addExpanded = true
        val terminal = reviewDocument(externalUri, shared = true)
        if (terminal != null) onTorrentConsumed(externalUri)
    }

    val scrollState = listScroll ?: rememberScrollState()
    // Restore review lives on the Add pane while the snapshot comparison lives in Options: bring it into view.
    suspend fun revealSnapshotReview() {
        val showReview = onShowLocalSnapshotReview ?: onOpenAdd
        if (showReview != null) showReview.invoke() else scrollState.animateScrollTo(0)
    }
    LaunchedEffect(repairReview?.first) {
        // The source chooser is launched from a card deep in a long queue.
        // Return to the review at the top rather than hide a confirmation
        // elsewhere in the scrollable page.
        if (repairReview != null) scrollState.animateScrollTo(0)
    }
    val viewportHeightPx = with(LocalDensity.current) {
        LocalConfiguration.current.screenHeightDp.dp.roundToPx()
    }
    val showBackToTop = rememberReturnToTop(scrollState, pane == LocalPane.OPTIONS || displayedTransfers.isNotEmpty(), viewportHeightPx)
    val scrollTargets = remember { LocalScrollTargets() }
    val optionsNavigation = rememberLocalOptionsNavigation(
        pane, scrollState, scope, optionsSearchState, optionsCategoryState,
        optionsReturnQueryState, optionsIndexScrollState
    )
    var localOptionsSearch by optionsNavigation.search
    val requestedClientSetting = LocalRequestedClientSetting.current
    val optionsCategory by optionsNavigation.category
    var optionsLaunchError by optionsNavigation.launchError
    var showBatchTools by rememberSaveable { mutableStateOf(false) }
    val toolReturnTargets = rememberLocalToolReturnTargets(returnFocusTool, pane, onReturnFocusConsumed)
    val addRequester = remember { BringIntoViewRequester() }
    val addFooter = remember(scrollState) { UniversalAddFooterHost(scrollState) }
    var addNavigationRevision by remember { mutableIntStateOf(0) }
    LaunchedEffect(pane, addExpanded, addNavigationRevision) {
        if (pane == LocalPane.ADD) addRequester.bringIntoView()
    }
    // The footer occupies measured space and never overlays a transfer action.
    Column(Modifier.fillMaxSize()) {
    Box(Modifier.weight(1f).chunkCanvas().onGloballyPositioned(optionsNavigation::onViewportPlaced)) {
    Column(
        Modifier.fillMaxSize().verticalScroll(scrollState)
            .padding(horizontal = ScreenInset, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // A destination must only display its own content. No Back breadcrumb,
        // Add disclosure, or settings stack precedes the first transfer row.
        val firstRunVisible = showLocalFirstRunWelcome(
            onConnections != null, inventory.confirmed, inventoryStale, transfers.isEmpty(),
            !showFirstRunWelcome, listSettings.query, addExpanded,
            listSettings.filter == LocalQueueFilter.ALL,
            inventory.restoreNotice == null,
            initialTorrentUri == null && initialMagnet.isNullOrBlank() && pending == null)
        if (pane == LocalPane.TRANSFERS) {
            // An unconfigured, genuinely empty first launch needs no environment scope buttons.
            if (!firstRunVisible) FlowRow(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                EnvironmentBadge(tr("common.this_device_2", "This device"), server = false,
                    environment = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL,
                    modifier = Modifier.align(Alignment.CenterVertically))
                if (onCombined != null) OutlinedButton(onClick = onCombined,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.all_clients", "All clients")) }
            }

        }
        if (pane == LocalPane.ADD) LocalAddPane(
            LocalAddPaneRoutes(
                onBack = onBack,
                pane = pane,
                onDiscover = onDiscover,
                isQrSourceOwnerCurrent = isQrSourceOwnerCurrent,
                onOpenOptions = onOpenOptions,
                initialTorrentUri = initialTorrentUri,
                canReviewOnConnectedServer = canReviewOnConnectedServer,
                lateCopyTargets = lateCopyTargets,
                onTorrentConsumed = onTorrentConsumed,
                onViewAddTransfer = onViewAddTransfer,
                onPrepareRemoteTorrent = onPrepareRemoteTorrent,
                addDisclosures = addDisclosures,
                onLeaveAdd = onLeaveAdd,
                addDestinationPicker = addDestinationPicker,
                fetchTorrentDocument = fetchTorrentDocument,
                localTorrentAddWitness = ::localTorrentAddWitness,
                selectTextSource = ::selectTextSource,
                localAddCapabilities = ::localAddCapabilities,
                localAddAvailability = ::localAddAvailability,
                noteLocalAdmissionRefused = ::noteLocalAdmissionRefused,
                rememberAdded = ::rememberAdded),
            LocalAddPaneServices(
                context = context,
                scope = scope,
                finishInOrderStore = finishInOrderStore,
                aliasStore = aliasStore,
                inventory = inventory,
                listSettings = listSettings,
                actions = actions,
                originalAddDocument = originalAddDocument,
                sourceRead = sourceRead,
                reviews = reviews,
                localAttemptController = localAttemptController,
                addKeyboard = addKeyboard,
                focusManager = focusManager,
                deviceSettings = deviceSettings,
                mediaController = mediaController,
                storagePermission = storagePermission,
                picker = picker,
                scrollTargets = scrollTargets,
                addRequester = addRequester,
                addFooter = addFooter,
                localAddAttemptSession = localAddAttemptSession,
                addAttemptScope = addAttemptScope),
            LocalAddPaneState(
                addAliasState = addAliasState,
                aliasRevisionState = aliasRevisionState,
                lastAddedMayCopyLaterState = lastAddedMayCopyLaterState,
                addedOutcomeState = addedOutcomeState,
                pendingState = localReviewHolder,
                repairSelectionBusyState = repairSelectionBusyState,
                repairReviewState = repairReviewState,
                addRecoveryState = addRecoveryState,
                useRecoveryState = useRecoveryState,
                messageState = actions.messageState,
                problemOutcomeState = actions.problemOutcomeState,
                busyState = actions.busyState,
                magnetState = magnetHolder,
                addExpandedState = addExpandedState,
                finishInOrderDefaultState = finishInOrderDefaultState,
                magnetFinishInOrderState = magnetFinishInOrderState,
                clipboardFilledState = clipboardFilledState,
                linkFetchingState = linkFetchingState,
                startAfterAddState = addStartHolder,
                automaticArtworkState = artworkHolder,
                addFolderDraftState = addFolderHolder,
                placeResolutionState = placeResolutionState,
                placeCheckState = placeCheckState,
                currentAddPlaceIdState = addPlaceHolder,
                placeSavingState = placeSavingState,
                partialSuffixState = partialSuffixState,
                localOptionsSearchState = optionsNavigation.search),
            LocalAddPaneView(
                transfers = transfers,
                inventoryStale = inventoryStale,
                addInventoryReady = addInventoryReady,
                observedAdd = observedAdd,
                sourceReading = sourceReading,
                addPlaceResolution = addPlaceResolution,
                place = place,
                destination = destination,
                proposedAddDestination = proposedAddDestination,
                addFolderNameInvalid = addFolderNameInvalid,
                addStorage = addStorage))

        if (pane == LocalPane.TRANSFERS) {
        moveServer?.let { server ->
            val digest = remember(server.aliasScope) { TransferMoveStore.scopeDigest(server.aliasScope) }
            val moveRecords = rememberMoveJournal(moveStore, TransferMove.Direction.LOCAL_TO_SERVER, digest)
            val pending = remember(transfers, moveRecords) {
                reviewedMoveRecords(moveRecords, transfers, { it.infoHash }) { record, row ->
                    record.stage == TransferMove.Stage.TARGET_VERIFIED && row.exportIdentity()?.v1 != null &&
                        row.verifiedV2Identity == null &&
                        TransferMove.sourceIdentityMatches(record, row.name, row.nativeReviewToken)
                }
            }
            BatchMoveRemovalPanel(
                pending = pending, serverScopeDigest = digest,
                serverLabel = TransferMoveStore.hostLabel(server.aliasScope),
                busy = busy || inventoryStale,
                observeTarget = { hash -> server.observe(hash) },
                removeSource = { hash ->
                    withContext(Dispatchers.IO) {
                        val original = pending.singleOrNull {
                            it.infoHash.equals(hash, ignoreCase = true)
                        } ?: error(tr("local_engine_screen.original_move_journal_missing", "Original Move journal missing"))
                        val engine = LocalEngineHolder.current() ?: error(tr("local_engine_screen.local_engine_unavailable",
                            "Local engine unavailable"))
                        val live = engine.status(hash) ?: error(tr("local_engine_screen.original_local_job_absent",
                            "Original local job absent"))
                        if (!TransferMove.sourceIdentityMatches(
                                original, live.name, live.nativeReviewToken))
                            error(tr("local_engine_screen.the_original_local_generation_was_replaced",
                                "The original local generation was replaced"))
                        if (!engine.removeKeepingDataIfMatching(
                                hash, original.name, live.savePath,
                                requireNotNull(original.sourceReviewToken)))
                            error(tr("local_engine_screen.the_original_local_job_could_not_be",
                                "The original local job could not be removed safely"))
                    }
                },
                observeSource = { hash -> TransferMoveObservations.local(hash) },
                save = { record -> moveStore.save(record) },
                forget = { record -> moveStore.remove(record) },
                onFinished = { text -> message = text; moveRevision++ }
            )
            OrphanMoveRecoveryPanel(
                store = moveStore,
                direction = TransferMove.Direction.LOCAL_TO_SERVER,
                scopeDigest = digest,
                records = moveRecords,
                visibleSourceHashes = remember(transfers, moveRecords.isEmpty()) {
                    if (moveRecords.isEmpty()) emptyList() else transfers.map { it.infoHash }
                },
                enabled = !busy && !inventoryStale && inventory.confirmed,
                observeSource = { hash -> TransferMoveObservations.local(hash) },
                onChanged = {
                    message = tr("common.only_the_resolved_local_move_reminder_was",
                        "Only the resolved local Move reminder was cleared. Torrent jobs and downloaded files were not changed.")
                    moveRevision++
                }
            )
        }
        // Batch selection acts on the list itself, so it sits with the list (as on
        // rTorrent) and near the outcome/confirmation area above it. With no
        // local transfers there is nothing to select, so it is not shown.
        if (showBatchTools && transfers.isNotEmpty()) LocalBatchCollectionPanel(
            transfers = transfers,
            shown = displayedTransfers,
            inventoryStale = inventoryStale || busy,
            store = collectionStore,
            onMembershipChanged = {
                registeredNames = nameRegistry.names(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
            },
            copyServerLabel = serverCopy?.hostLabel,
            onBatchCopyToServer = serverCopy?.let { link ->
                { ids ->
                    val items = transfers.filter { it.infoHash in ids }
                        .map { io.github.gamesbyian.chunks.model.BatchRemoteCopy.Item(it.infoHash, it.name) }
                    actions.mutate {
                        val problem = io.github.gamesbyian.chunks.model.BatchRemoteCopy.validate(items)
                        message = if (problem != null) problem else try {
                            val report = io.github.gamesbyian.chunks.model.BatchRemoteCopy.run(items,
                                exportTorrent = { hash ->
                                    withContext(Dispatchers.IO) {
                                        transfers.singleOrNull { it.infoHash == hash }?.let { source ->
                                            LocalEngineHolder.current()?.remoteReview(source, true)?.definition
                                        }
                                    }
                                },
                                addStopped = link.addStoppedAtDefault)
                            report.summary() + report.results
                                .filter { it.second != io.github.gamesbyian.chunks.model.BatchRemoteCopy.Result.ADDED }
                                .take(10).joinToString("") { (item, result) ->
                                    "\n• " + item.name.take(80) + ": " + result.label
                                }
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            tr("local_engine_screen.the_batch_copy_stopped_unexpectedly_check_the",
                                "The batch copy stopped unexpectedly. Check the remote list before copying again; nothing is retried " +
                                "automatically.")
                        }
                    }
                }
            },
            onBatchMoveToServer = if (serverCopy == null || moveServer == null) null else { ids ->
                val link = serverCopy
                val server = moveServer
                val items = transfers.filter { it.infoHash in ids }
                    .map { io.github.gamesbyian.chunks.model.BatchRemoteCopy.Item(it.infoHash, it.name) }
                actions.mutate {
                    val problem = io.github.gamesbyian.chunks.model.BatchRemoteCopy.validate(items)
                    message = if (problem != null) problem else try {
                        val report = io.github.gamesbyian.chunks.model.BatchRemoteCopy.run(items,
                            exportTorrent = { hash ->
                                withContext(Dispatchers.IO) {
                                        transfers.singleOrNull { it.infoHash == hash }?.let { source ->
                                            LocalEngineHolder.current()?.remoteReview(source, true)?.definition
                                        }
                                    }
                            },
                            addStopped = link.addStoppedAtDefault)
                        // Only destination jobs verified by readback (or already present) start a Move.
                        val verified = report.results.filter {
                            it.second == io.github.gamesbyian.chunks.model.BatchRemoteCopy.Result.ADDED ||
                                it.second == io.github.gamesbyian.chunks.model.BatchRemoteCopy.Result.ALREADY_ON_REMOTE_CLIENT
                        }
                        var aliasCopied = 0
                        var aliasFailed = 0
                        var missingReadback = 0
                        val journaled = withContext(Dispatchers.IO) {
                            var confirmed = 0
                            for ((item, result) in verified) {
                                // The Add adapter's classification does not by
                                // itself prove the exact remote account still
                                // owns this job. Read back independently before
                                // persisting any source-retirement authority.
                                val observed = try {
                                    server.observe(item.infoHash)
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    TransferMove.Observation.Unknown
                                }
                                if (!io.github.gamesbyian.chunks.model.BatchRemoteCopy
                                        .observedDestinationForMove(result, observed)) {
                                    missingReadback++
                                    continue
                                }
                                val original = transfers.singleOrNull {
                                    it.infoHash.equals(item.infoHash, ignoreCase = true) &&
                                        it.name == item.name && it.nativeReviewToken.isNotBlank()
                                } ?: continue
                                val saved = moveStore.saveBatchTarget(TransferMove.start(
                                    TransferMove.Direction.LOCAL_TO_SERVER,
                                    item.infoHash, item.name, TransferMoveStore.scopeDigest(server.aliasScope),
                                    TransferMoveStore.hostLabel(server.aliasScope),
                                    sourceReviewToken = original.nativeReviewToken
                                ).copy(stage = TransferMove.Stage.TARGET_VERIFIED))
                                if (!saved) continue
                                confirmed++
                                when (aliasStore.carryVerifiedMoveAlias(
                                    TransferCollectionStore.LOCAL_ENGINE_SCOPE,
                                    server.aliasScope, item.infoHash)) {
                                    TransferAliasStore.MoveAliasCarry.COPIED -> aliasCopied++
                                    TransferAliasStore.MoveAliasCarry.FAILED -> aliasFailed++
                                    else -> Unit
                                }
                            }
                            confirmed
                        }
                        moveRevision++
                        if (aliasCopied > 0) aliasRevision++
                        tr("local_engine_screen.ready_to_finish_moving_review_removal_of",
                            "{summary} {journaled} ready to finish moving: review removal of the original local jobs " +
                            "below.{detail}{detail2}{detail3}",
                            report.summary(), journaled, (if (aliasCopied > 0) tr("local_engine_screen.display_aliases_carried_to_the_client_view",
                                " {aliasCopied} display aliases carried to the client view.",
                                aliasCopied) else ""), (if (aliasFailed > 0) tr("local_engine_screen.display_aliases_could_not_be_carried_edit",
                                " {aliasFailed} display aliases could not be carried; edit them on the client view.",
                                aliasFailed) else ""), (if (missingReadback > 0) tr("local_engine_screen.destination_jobs_could_not_be_independently_confirmed",
                                " {missingReadback} destination jobs could not be independently confirmed on this exact remote " +
                                "client. Their original local jobs were kept; check the destination before a new Move review.",
                                missingReadback) else ""))
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        tr("local_engine_screen.the_batch_move_stopped_before_removal_check",
                            "The batch move stopped before removal. Check the remote list; nothing was removed and nothing is retried " +
                            "automatically.")
                    }
                }
            },
            onBatchLifecycle = { ids, start ->
                val reviewed = transfers.filter { it.infoHash in ids }
                actions.mutate {
                    val results = withContext(Dispatchers.IO) {
                        val engine = LocalEngineHolder.get(context)
                        if (start && !LocalEngineHolder.verifySpeedForStart(context, engine)) return@withContext null
                        engine.runReviewedBatch(reviewed, ids, start)
                    }
                    if (results == null) {
                        actions.noteProblem(tr("common.the_local_speed_limits_could_not_be",
                            "The Local speed limits could not be verified. Review Speed limits before starting."))
                        return@mutate
                    }
                    val (report, unconfirmedStops) = results
                    message = if (report == null) tr("local_engine_screen.this_selection_cannot_be_changed_as_a",
                        "This selection cannot be changed as a batch. Nothing changed.")
                    else LocalBatchLifecycle.describe(report) +
                        io.github.gamesbyian.chunks.model.LocalStoppedCheckpointBudget.warning(unconfirmedStops)
                    if (start && (report?.verified ?: 0) > 0) {
                        try { LocalEngineService.start(context) } catch (_: Exception) {
                            message += tr("local_engine_screen.android_refused_the_background_service_keep_chunks",
                                " Android refused the background service; keep Chunks open.")
                        }
                    }
                }
            }
        )
        // Search, batch and filter/sort controls have no targets on genuine first use.
        // Retain them whenever inventory is unknown, filtered, stale or populated.
        if (!firstRunVisible) {
        // Compact controls immediately precede the inventory. All batch tools
        // stay collapsed until explicitly requested.
        ClearableTransferSearchField(
            value = listSettings.query,
            onValueChange = { listSettings.query = it },
            label = tr("local_engine_screen.search_transfers_on_this_device", "Search transfers on this device")
        )
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { showBatchTools = !showBatchTools },
                modifier = place
                    .semantics { stateDescription = if (showBatchTools) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
                Text(if (showBatchTools) tr("local_engine_screen.hide_batch_tools", "Hide batch tools") else tr("local_engine_screen.batch_tools", "Batch tools"))
            }
            OutlinedButton(
                onClick = { showListOptions = !showListOptions },
                modifier = place
                    .semantics { stateDescription = if (showListOptions) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }
            ) {
                Text(tr("local_engine_screen.hide_filters_sort",
                    "{showListOptions, select, yes {Hide} other {Choose}} filters & sort · {filterLabel} · {orderLabel} · " +
                    "{directionLabel}",
                    showListOptions, listSettings.filter.label, listSettings.order.label, listSettings.order.directionLabel(listSettings.direction)))
            }
        }
        if (showListOptions) {
        // Wrapping chips keeps the final filter/sort option reachable by
        // vertical scroll, keyboard and TalkBack at 320dp and 200% type.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            LocalQueueFilter.entries.forEach { choice ->
                FilterChip(
                    selected = listSettings.filter == choice,
                    onClick = { listSettings.chooseFilter(choice) },
                    label = { Text(choice.label) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
        Text(tr("common.sort_by", "Sort by"), style = MaterialTheme.typography.labelLarge)
        // Wrapping chips keeps the final filter/sort option reachable by
        // vertical scroll, keyboard and TalkBack at 320dp and 200% type.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            LocalQueueOrder.entries.forEach { choice ->
                FilterChip(
                    selected = listSettings.order == choice,
                    // A new key starts in its natural direction; reselecting keeps the current one.
                    onClick = { if (listSettings.order != choice)
                        listSettings.chooseSort(choice, choice.naturalDirection) },
                    label = { Text(choice.label) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
        TransferSortDirectionButton(
            sortName = listSettings.order.label,
            directionLabel = listSettings.order.directionLabel(listSettings.direction),
            onReverse = { listSettings.chooseSort(listSettings.order,
                TransferSortOrdering.reversed(listSettings.direction)) }
        )
        }
        } // !firstRunVisible: end transfer search, batch, filter and sort tools
        val addedHidden = !searchPending && remember(observedAdd, lastAdded, lastAddedView, displayedTransfers,
            listSettings.query, listSettings.filter) {
            observedAdd != null &&
                lastAddedView == addedTransferViewKey(listSettings.query, listSettings.filter.name) &&
                lastAdded?.observed(displayedTransfers) == null
        }
        if (addedHidden) {
            LocalAddedHiddenNotice(onShowAll = {
                listSettings.query = ""
                listSettings.chooseFilter(LocalQueueFilter.ALL)
            })
        }
        // An empty local says so once, instead of "Showing 0 of 0" above it.
        if (searchPending) TransferSearchPending()
        else if (transfers.isNotEmpty())
            Text(tr("local_engine_screen.showing_of_transfers_on_this_device",
                "Showing {displayedTransfersCount} of {transfersCount} transfers on this device",
                displayedTransfers.size, transfers.size),
                style = MaterialTheme.typography.bodySmall)
        if (transfers.isEmpty()) {
            // The welcome introduction follows the header directly, without empty-list tools.
            if (firstRunVisible) NoTransfersWelcome(
                onAdd = { if (onOpenAdd != null) onOpenAdd.invoke()
                    else { addExpanded = true; addNavigationRevision++ } },
                onConnections = onConnections!!
            )
            when {
                !inventory.confirmed -> Text(tr("local_engine_screen.loading_transfers_on_this_device", "Loading transfers on this device…"), style = MaterialTheme.typography.bodySmall)
                inventoryStale -> Text(tr("local_engine_screen.the_transfer_list_on_this_device_is",
                    "The transfer list on this device is not current."), style = MaterialTheme.typography.bodySmall)
                !firstRunVisible -> Text(tr("local_engine_screen.no_transfers_on_this_device_yet", "No transfers on this device yet."), style = MaterialTheme.typography.bodySmall)
            }
        } else if (!searchPending && displayedTransfers.isEmpty()) {
            Text(tr("common.no_transfers_match_this_search_or_filter", "No transfers match this search or filter."),
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                onClick = { listSettings.query = ""; listSettings.chooseFilter(LocalQueueFilter.ALL) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(tr("common.clear_search_and_filter", "Clear search and filter")) }
        } else if (!searchPending) {
            // Only 20 heavy cards are composed at a time. Search, filtering and
            // sorting run against an immutable observed frame, never native JNI.
            LocalTransferPageControls(
                page = transferSlice,
                onPrevious = { transferPage = (transferSlice.pageIndex - 1).coerceAtLeast(0) },
                onNext = { transferPage = transferSlice.pageIndex + 1 }
            )
        }
        transferSlice.items.forEach { transfer ->
            val record = rememberLocalTransferKey(transfer)?.storedIdentity()
            val displayedAlias = record?.let(localAliases::get)
            val remoteSource = transfer.exportIdentity()
            val prepareRemoteHandoff: (() -> Unit)? = onPrepareRemote?.takeIf { remoteSource?.v1 != null }?.let { send ->
                {
                    val engine = LocalEngineHolder.current()
                    val generation = LocalMutationFence.revision.snapshot()
                    scope.launch {
                        val review = withContext(Dispatchers.IO) {
                            engine?.remoteReview(transfer, onPrepareRemoteTorrent != null)
                        }
                        val document = review?.definition
                        when {
                            review == null || engine !== LocalEngineHolder.current() || busy || inventory.frame.stale ||
                                !LocalMutationFence.revision.isCurrent(generation) ->
                                message = tr("local_engine_screen.cannot_confirm_this_source_for_remote_review",
                                    "Cannot confirm this source for remote review. Check the transfer and its privacy.")
                            document != null && onPrepareRemoteTorrent != null -> {
                                if (!onPrepareRemoteTorrent(document, null))
                                    message = tr("common.finish_the_current_add_review_before_preparing",
                                        "Finish the current Add review before preparing another source.")
                            }
                            else -> send(review.magnet)
                        }
                    }
                }
            }
            Box(Modifier.transferCardSpacing(12.dp)) {
                LocalTransferCard(transfer, busy || inventoryStale, dhtEnabled = deviceSettings.dht,
                    requestTrackers = { inventory.RequestTrackers(transfer) },
                    definitionReview = {
                        if (!busy && !inventoryStale && LocalDefinitionBinding.eligible(transfer)) {
                            LocalDefinitionBindingPanel(transfer) { review ->
                                actions.mutate {
                                    message = withContext(Dispatchers.IO) {
                                        if (LocalEngineHolder.current() === review.engine) review.engine.bindStoppedDefinition(review)
                                        else LocalDefinitionBinding.Outcome.BLOCKED
                                    }.message
                                }
                            }
                        }
                    },
                    stale = inventoryStale,
                    // Same-list relations; opening one filters this list to that exact local job.
                    similar = {
                        localTransferKey(transfer)?.let { key ->
                            SimilarTransfersHost(key, observedSources = {
                                val frame = inventory.frame
                                val confirmed = inventory.confirmed
                                val observed = inventory.acceptedAt.takeIf { it > 0L }
                                remember(frame, inventoryStale, confirmed, observed) {
                                    listOf(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.local(
                                        frame.copy(stale = inventoryStale), confirmed, locked = false,
                                        observedAtEpochMillis = observed))
                                }
                            },
                                environmentLabel = { tr("local_engine_screen.this_local", "This local") },
                                environmentColor = { ChunksColors.Cyan },
                                onOpen = { key -> listSettings.query = key.infoHash })
                        }
                    },
                    onRepairTrackers = if (transfer.canRepairMissingTrackers()) ({
                        repairReview = null
                        repairSelection = transfer
                        message = null
                        trackerRepairPicker.launch(arrayOf("*/*"))
                    }) else null,
                    observedGrowth = inventory.observedDeltas[transfer.infoHash].takeIf {
                        !inventoryStale && !busy
                    },
                    seeding = transfer.seedingIdentity()?.let(seedingAssignments::get),
                    alias = displayedAlias,
                    onSaveAlias = if (record == null) null else { proposed ->
                        val saved = try {
                            aliasStore.save(TransferCollectionStore.LOCAL_ENGINE_SCOPE,
                                record, proposed)
                        } catch (_: Exception) { false }
                        if (saved) aliasRevision++
                        saved
                    },
                    onToggle = {
                        if (transfer.stopped && Build.VERSION.SDK_INT >= 33 &&
                            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                            PackageManager.PERMISSION_GRANTED) {
                            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        actions.mutate {
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    val engine = LocalEngineHolder.get(context)
                                    if (transfer.stopped && !LocalEngineHolder.verifySpeedForStart(context, engine))
                                        return@withContext null
                                    val result = engine.toggleReviewed(transfer)
                                    val saved = if (!transfer.stopped && result.outcome == LocalCommandOutcome.VERIFIED)
                                        result.status?.let { engine.saveReviewedStop(it) } == true else null
                                    result to saved
                                }
                                if (result == null) {
                                    actions.noteProblem(tr("common.the_local_speed_limits_could_not_be",
                                        "The Local speed limits could not be verified. Review Speed limits before starting."))
                                    return@mutate
                                }
                                val (outcome, stoppedCheckpoint) = result
                                var serviceProblem: String? = null
                                if (transfer.stopped && outcome.outcome in setOf(
                                        LocalCommandOutcome.VERIFIED, LocalCommandOutcome.UNCERTAIN)) {
                                    try { LocalEngineService.start(context) } catch (_: Exception) {
                                        serviceProblem = tr("local_engine_screen.android_did_not_allow_background_running_keep",
                                            "Android did not allow background running; keep Chunks open.")
                                    }
                                }
                                message = when (outcome.outcome) {
                                    LocalCommandOutcome.VERIFIED ->
                                        if (stoppedCheckpoint == false)
                                            tr("local_engine_screen.stopped_on_this_device_but_its_recovery",
                                                "Stopped on this device, but its recovery checkpoint could not be confirmed. Keep Chunks " +
                                                "open for the next save; downloaded files remain untouched.")
                                        else serviceProblem
                                    LocalCommandOutcome.REFUSED -> outcome.refusalReason ?:
                                        if (transfer.stopped) tr("local_engine_screen.start_was_refused_check_the_registration_and",
                                            "Start was refused. Check the registration and destination files before another review.")
                                        else tr("local_engine_screen.stop_was_refused_refresh_the_transfer_before",
                                            "Stop was refused. Refresh the transfer before another review.")
                                    LocalCommandOutcome.UNCERTAIN -> {
                                        inventory.markStale()
                                        tr("local_engine_screen.the_engine_has_not_confirmed_the_change",
                                            "The engine has not confirmed the change yet. Wait for fresh status before trying again.")
                                    }
                                    LocalCommandOutcome.NOT_FOUND -> tr("local_engine_screen.this_transfer_is_no_longer_in_the",
                                        "This transfer is no longer in the local device engine.")
                                }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                // The command may have reached libtorrent before the read or JNI call failed.
                                // Do not invite another write until a successful inventory read.
                                inventory.markStale()
                                actions.noteProblem(tr("local_engine_screen.start_stop_was_not_confirmed_wait_for",
                                    "Start/Stop was not confirmed. Wait for fresh local torrent status before trying again."))
                            }
                        }
                    },
                    files = inventory.files.takeIf { inventory.filesFor == transfer.infoHash },
                    filesShown = inventory.filesFor == transfer.infoHash,
                    onShowFiles = {
                        inventory.files = null
                        inventory.filesFor = if (inventory.filesFor == transfer.infoHash) null else transfer.infoHash
                    },
                    onFileWanted = { reviewed, wanted ->
                        actions.mutate {
                            try {
                                val outcome = withContext(Dispatchers.IO) {
                                    LocalEngineHolder.current()?.setFileWanted(transfer.infoHash, reviewed, wanted)
                                        ?: LocalCommandOutcome.NOT_FOUND
                                }
                                if (outcome != LocalCommandOutcome.VERIFIED) {
                                    inventory.markStale()
                                }
                                message = localFileWantedFeedback(outcome)
                                inventory.files = withContext(Dispatchers.IO) { LocalEngineHolder.current()?.files(transfer.infoHash) }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                inventory.markStale()
                                inventory.files = null
                                actions.noteProblem(tr("local_engine_screen.file_selection_or_readback_failed_wait_for",
                                    "File selection or readback failed. Wait for fresh status before trying again."))
                            }
                        }
                    },
                    finishInOrder = { shownFiles ->
                        FinishInOrderPanel(transfer.infoHash, shownFiles, busy || inventoryStale, registration = transfer,
                            onPrioritiesChanged = {
                                scope.launch {
                                    inventory.files = try {
                                        withContext(Dispatchers.IO) {
                                            LocalEngineHolder.current()?.files(transfer.infoHash)
                                        }
                                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) { null }
                                }
                            })
                    },
                    // The one-time focus would fight a rolling policy, so it is
                    // only offered while Finish in Order is off for this transfer.
                    onFocusEpisodes = if (record == null || finishInOrderStore.get(record) != null) null
                        else { reviewedPlan ->
                        actions.mutate {
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    FinishInOrderController.focusOnce(finishInOrderStore, reviewedPlan) {
                                        LocalEngineHolder.current()?.focusEpisodesOnce(
                                            transfer.infoHash, reviewedPlan, checkpoint = true) ?: LocalFileBatchOutcome.NOT_FOUND
                                    }
                                }
                                if (result !in setOf(LocalFileBatchOutcome.VERIFIED,
                                        LocalFileBatchOutcome.UNCHANGED)) {
                                    inventory.markStale()
                                }
                                message = localEpisodeFocusFeedback(result)
                                inventory.files = withContext(Dispatchers.IO) {
                                    LocalEngineHolder.current()?.files(transfer.infoHash)
                                }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                inventory.markStale()
                                inventory.files = null
                                actions.noteProblem(tr("local_engine_screen.episode_priority_change_is_uncertain_refresh_first",
                                    "Episode-priority change is uncertain. Refresh first."))
                            }
                        }
                    },
                    onFilePriority = { reviewed, newPriority ->
                        actions.mutate {
                            try {
                                val outcome = withContext(Dispatchers.IO) {
                                    LocalEngineHolder.current()?.setFilePriority(
                                        transfer.infoHash, reviewed, newPriority, checkpoint = true)
                                        ?: LocalFileBatchOutcome.NOT_FOUND
                                }
                                if (outcome !in setOf(LocalFileBatchOutcome.VERIFIED,
                                        LocalFileBatchOutcome.UNCHANGED)) {
                                    inventory.markStale()
                                }
                                message = localFilePriorityFeedback(outcome)
                                inventory.files = withContext(Dispatchers.IO) {
                                    LocalEngineHolder.current()?.files(transfer.infoHash)
                                }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                inventory.markStale()
                                inventory.files = null
                                actions.noteProblem(tr("local_engine_screen.file_priority_outcome_is_uncertain_refresh_before",
                                    "File priority outcome is uncertain. Refresh before another change."))
                            }
                        }
                    },
                    onBatchFileWanted = { reviewed, want ->
                        actions.mutate {
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    LocalEngineHolder.current()?.setFilesWantedBatch(
                                        transfer.infoHash, reviewed, want, checkpoint = true)
                                        ?: LocalFileBatchOutcome.NOT_FOUND
                                }
                                if (result !in setOf(LocalFileBatchOutcome.VERIFIED,
                                        LocalFileBatchOutcome.UNCHANGED)) {
                                    inventory.markStale()
                                }
                                message = localFileBatchFeedback(result)
                                inventory.files = withContext(Dispatchers.IO) {
                                    LocalEngineHolder.current()?.files(transfer.infoHash)
                                }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                inventory.markStale()
                                inventory.files = null
                                actions.noteProblem(tr("local_engine_screen.native_batch_file_selection_was_not_confirmed",
                                    "Native batch file selection was not confirmed. Wait for fresh status before trying again."))
                            }
                        }
                    },
                    onPrepareRemote = prepareRemoteHandoff,
                    move = {
                        if (remoteSource != null && remoteSource.v2 == null) TransferMoveControl(
                            direction = TransferMove.Direction.LOCAL_TO_SERVER,
                            infoHash = transfer.infoHash, name = transfer.name,
                            sourceReviewToken = transfer.nativeReviewToken,
                            serverAliasScope = moveServer?.aliasScope?.takeIf { prepareRemoteHandoff != null },
                            busy = busy || inventoryStale,
                            ports = TransferMovePorts(
                                observeTarget = moveServer?.let { server -> { server.observe(transfer.infoHash) } },
                                observeSource = { TransferMoveObservations.local(transfer.infoHash) },
                                removeSource = {
                                    withContext(Dispatchers.IO) {
                                        val confirmed = LocalEngineHolder.current()?.removeKeepingDataIfMatching(
                                            transfer.infoHash, transfer.name, transfer.savePath,
                                            transfer.nativeReviewToken
                                        )
                                        if (confirmed != true)
                                            error(tr("local_engine_screen.the_reviewed_original_local_session_no_longer",
                                                "The reviewed original local session no longer matches"))
                                    }
                                },
                                targetUnavailableReason = tr("local_engine_screen.connect_to_the_remote_account_to_check",
                                    "Connect to the remote account to check it.")
                            ),
                            onStartMove = { prepareRemoteHandoff?.invoke() },
                            revision = moveRevision
                        )
                    },
                    previewRemoveData = if (transfer.metadataKnown && transfer.infoHash.length == 40 &&
                        !inventoryStale) { reviewed ->
                        withContext(Dispatchers.IO) {
                            LocalEngineHolder.current()?.previewDeleteWithData(reviewed)
                                ?: LocalDeleteDataPreview.Blocked(tr("local_engine_screen.the_local_engine_is_unavailable",
                                    "The Local engine is unavailable"))
                        }
                    } else null,
                    onRemoveData = if (transfer.metadataKnown && transfer.infoHash.length == 40 &&
                        !inventoryStale) { {
                        actions.mutate {
                            message = tr("local_engine_screen.requesting_removal_of_the_reviewed_transfer_and",
                                "Requesting removal of the reviewed transfer and its data...")
                            val receipt = try {
                                withContext(Dispatchers.IO) {
                                    LocalEngineHolder.current()?.removeReviewedPayload(transfer)
                                        ?: LocalDeleteDataReceipt(LocalDeleteDataDispatch.NOT_FOUND)
                                }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                LocalDeleteDataReceipt(LocalDeleteDataDispatch.UNCERTAIN)
                            }
                            val deletion = receipt.awaitReadback()
                            message = localDeleteDataFeedback(receipt, deletion)
                            inventory.markStale()
                        }
                    } } else null,
                    onRemove = {
                        actions.mutate {
                            try {
                                // The native call can remove its handle but fail its final
                                // persistence commit. Observe this exact hash without sending
                                // another mutation, and keep the two facts distinct.
                                val (removed, stillPresent) = withContext(Dispatchers.IO) {
                                    val engine = LocalEngineHolder.current()
                                    // A native or persistence exception can happen after
                                    // the session already removed this handle. Still perform
                                    // the read-only exact-hash observation; never replay Remove.
                                    val acknowledged = try {
                                        engine?.removeKeepingDataIfMatching(
                                            transfer.infoHash, transfer.name, transfer.savePath,
                                            transfer.nativeReviewToken
                                        )
                                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) { null }
                                    val observed = try {
                                        engine?.let { it.status(transfer.infoHash) != null }
                                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) { null }
                                    acknowledged to observed
                                }
                                message = localRemoveReadbackFeedback(removed, stillPresent)
                                if (removed != true || stillPresent != false)
                                    inventory.markStale()
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                // Session removal may have succeeded before the exception.
                                inventory.markStale()
                                actions.noteProblem(tr("local_engine_screen.session_removal_was_not_confirmed_wait_for",
                                    "Session removal was not confirmed. Wait for fresh status before trying again. Downloaded files were " +
                                    "not requested for deletion."))
                            }
                        }
                    })
            }
            if (record != null) TransferCollectionEditor(
                infoHash = record,
                displayName = transfer.name,
                scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE,
                store = collectionStore,
                availableCollections = knownLocalCollections,
                onMembershipChanged = { confirmed ->
                    registeredNames = nameRegistry.registerConfirmedNames(TransferCollectionStore.LOCAL_ENGINE_SCOPE, confirmed)
                }
            )
            if (!inventoryStale && transfer.metadataKnown && transfer.progressPpm == 1_000_000)
                LocalLibraryCopyPanel(transfer)
        }
        } // Transfers presentation
        if (pane == LocalPane.OPTIONS) {
            LocalOptionsPane(
                routes = LocalOptionsRoutes(
                    onSeedingRules, onSmartRouting, onDiscover, onReviewFolderTorrent, onMediaSettings,
                    onCreateTorrent, onZipReview, onCombined, onConnections, onRemoteClientSettings,
                    savedClientSettings, onSavedClientSettings, remoteEnvironmentLabel, onRemotePlaces,
                    onRemoteOrganize, onRemoteNames, onRemoteSnapshot, onOpenAdd,
                    showAddHere = { addExpanded = true; addNavigationRevision++ }),
                actions, sourceRead, sourceReading, reviews, localReviewHolder, deviceSettings,
                optionsNavigation, scrollTargets, toolReturnTargets, scrollState, ::revealSnapshotReview,
                releaseIncomingTorrent = { initialTorrentUri?.let(onTorrentConsumed) },
                inventory, inventoryStale, displayedTransfers, place, aliasStore, aliasRevisionState,
                nameRegistry, registeredNamesState, finishInOrderStore, showLocalToolsState, resumeTick)
        }
    }
    ReturnToTopControl(
        visible = showBackToTop,
        modifier = Modifier.align(Alignment.BottomEnd),
        onClick = {
            scope.launch {
                scrollState.returnToTop(context)
            }
        }
    )
    } // scroll viewport
    if (pane == LocalPane.ADD) UniversalAddHostedFooter(addFooter)
    if (pane == LocalPane.TRANSFERS) LocalTransferOperationActivity(
        message, needsAttention = problemOutcome != null && problemOutcome == message,
        shared = operationActivity, dismissed = { message = null }
    )
    if (showNavigationFooter) AuthenticatedTransfersFooter(
        // Standalone local tests retain their footer; ChunksApp owns the global one.
        optionsOpen = null,
        environmentLabel = tr("common.this_device", "this device"),
        onTransfers = { scope.launch { scrollTargets.transfersRequester.bringIntoView() } },
        onAdd = {
            addExpanded = true
            // Repeated taps also bring the real form into view above the footer.
            addNavigationRevision++
        },
        onOptions = { scope.launch { scrollTargets.optionsRequester.bringIntoView() } },
        onConnections = onConnections
    )
    } // measured footer + viewport
}

/** Own the Options index bookmark without taking ownership of transfer or Add state. */
internal class LocalTransferListSettings(
    queryState: MutableState<String>,
    filterState: MutableState<LocalQueueFilter>,
    orderState: MutableState<LocalQueueOrder>,
    directionState: MutableState<UnifiedSortDirection>,
    private val filterStore: LocalTransferFilterStore,
    private val sortStore: TransferListSortStore
) {
    var query by queryState
    var filter by filterState
        private set
    var order by orderState
        private set
    var direction by directionState
        private set

    fun showRequestedSearch(search: String) {
        query = search
        // An incoming search may clear this instance's filter without saving a new preference.
        filter = LocalQueueFilter.ALL
    }

    fun chooseFilter(choice: LocalQueueFilter) {
        filter = choice
        filterStore.save(choice)
    }

    fun chooseSort(choice: LocalQueueOrder, orderDirection: UnifiedSortDirection) {
        order = choice
        direction = orderDirection
        sortStore.set(EnvironmentId.LOCAL_VALUE, choice, orderDirection)
    }
}

@Composable
private fun rememberLocalTransferListSettings(
    context: Context,
    externalSearch: MutableState<String>?,
    initialSearch: String?,
    onSearchConsumed: () -> Unit
): LocalTransferListSettings {
    val query = externalSearch ?: remember { mutableStateOf("") }
    val filterStore = remember(context) { LocalTransferFilterStore(context) }
    val filter = remember(filterStore) { mutableStateOf(filterStore.load()) }
    val sortStore = remember(context) { TransferListSortStore(context) }
    val savedSort = remember(sortStore) {
        sortStore.get(EnvironmentId.LOCAL_VALUE, LocalQueueOrder.entries.toTypedArray())
    }
    val order = remember { mutableStateOf(savedSort?.first ?: LocalQueueOrder.NAME) }
    val direction = remember { mutableStateOf(savedSort?.second ?: order.value.naturalDirection) }
    val settings = remember(query, filter, order, direction, filterStore, sortStore) {
        LocalTransferListSettings(query, filter, order, direction, filterStore, sortStore)
    }
    LaunchedEffect(initialSearch) {
        if (!initialSearch.isNullOrBlank()) {
            settings.showRequestedSearch(initialSearch)
            onSearchConsumed()
        }
    }
    return settings
}

private val NOTHING_SENT: String get() = tr("local_engine_screen.nothing_was_sent", " Nothing was sent.")
