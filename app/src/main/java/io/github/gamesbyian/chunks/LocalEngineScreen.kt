package io.github.gamesbyian.chunks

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
    var lastAddedMayCopyLater by remember { mutableStateOf(false) }
    var lastAddedView by remember { mutableStateOf<String?>(null) }
    // The outcome text an acknowledged Add produced, with its exact hash, so
    // only that notice offers "Show new transfer". Process memory only.
    var addedOutcome by remember { mutableStateOf<String?>(null) }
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
    var repairSelectionBusy by remember { mutableStateOf(false) }
    var repairReview by remember {
        mutableStateOf<Pair<LocalTransferStatus, PendingLocalAdd>?>(null)
    }
    // Read-only foreign partial-file offer for the reviewed .torrent and exact folder.
    // Reuse requires the person's explicit choice; it resets whenever either changes.
    var addRecovery by remember {
        mutableStateOf<Pair<String, io.github.gamesbyian.chunks.engine.ForeignPartialAddPlan.Offer>?>(null)
    }
    var useRecovery by remember { mutableStateOf(false) }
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
    var addExpanded by rememberSaveable { mutableStateOf(magnet.isNotEmpty()) }
    var finishInOrderDefault by remember { mutableStateOf(finishInOrderStore.defaultForNewAdds()) }
    var magnetFinishInOrder by remember(magnet) { mutableStateOf(finishInOrderDefault) }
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
    var clipboardFilled by remember { mutableStateOf<String?>(null) }
    var linkFetching by remember { mutableStateOf(false) }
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
    var placeResolution by remember { mutableStateOf<LocalPlaceResolution?>(null) }
    var placeCheck by remember { mutableIntStateOf(0) }
    val addPlaceHolder = addPlaceState ?: rememberSaveable { mutableStateOf<String?>(null) }
    var currentAddPlaceId by addPlaceHolder
    var placeSaving by remember { mutableStateOf(false) }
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
    var partialSuffix by remember(pending?.preview?.identity, proposedAddDestination) { mutableStateOf<String?>(null) }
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
        if (pane == LocalPane.ADD) {
            val magnetCheck = remember(magnet) { LocalAddAvailability.pendingDraft(magnet) }
            val sourceLink = remember(magnet) { LocalTorrentLink.forDraft(magnet) }
            val peerSource = remember(magnet) {
                io.github.gamesbyian.chunks.engine.LocalPeerDefinition.forLocalDraft(magnet)
            }
            val isLink = sourceLink !is TorrentLinkCheck.NotALink &&
                (sourceLink as? TorrentLinkCheck.Fetchable)?.expectedV1 == null
            val sourceEnabled = !busy && localAddAttemptSession?.attemptedTicket == null
            val add = pending
            // Files to download, chosen before Add (multi-file .torrent only); read off the UI thread.
            var addFiles by remember(add) { mutableStateOf(add?.proposedFiles?.files) }
            var skippedFiles by remember(add) { mutableStateOf(add?.proposedFiles?.skipped.orEmpty()) }
            // Reviewed Low/High per wanted file, for exactly this reviewed .torrent.
            var fileLevels by remember(add) {
                mutableStateOf<Map<Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority>>(emptyMap())
            }
            var fileChoiceOpen by remember(add) { mutableStateOf(add?.proposedFiles != null) }
            LaunchedEffect(add) {
                val reviewedAdd = add?.takeIf { it.proposedFiles == null && it.preview.fileCount >= 2 } ?: return@LaunchedEffect
                addFiles = withContext(Dispatchers.Default) { AddFileChoices.declared(reviewedAdd.bytes.copyOf()) }
            }
            val declaredFiles = addFiles
            val orderCategory = remember(add?.preview?.identity) { FinishOrderCategory.of(add?.preview) }
            var finishInOrderAfterAdd by remember(add?.preview?.identity) {
                mutableStateOf(finishInOrderStore.forReview(orderCategory, finishInOrderDefault))
            }
            var arrangedOrder by remember(add?.preview?.identity) { mutableStateOf<String?>(null) }
            // Null until the saved default and the provider's delete support are read on IO;
            // an Add confirmed before then keeps the original untouched.
            val originalPolicy = rememberUniversalAddOriginalPolicy(
                add?.originalDocument, add)
            val originalHandling = originalPolicy?.handling
            val originalDeletable = originalPolicy?.deletable == true
            var seedingRule by rememberSaveable(add?.preview?.identity?.encode()) { mutableStateOf<String?>(null) }
            // A btih magnet's assignment key is known before its metadata; a full-topic link's is not.
            var magnetSeedingRule by rememberSaveable(magnet) { mutableStateOf<String?>(null) }
            val magnetRuleOffered = magnetCheck is MagnetDraftCheck.Valid &&
                io.github.gamesbyian.chunks.model.TorrentMagnetTopics.parse(magnetCheck.normalized).btmh == null
            val seedingPreview = remember(add?.preview?.identity) {
                add?.preview?.let { localSeedingPreview(context, it) }
            }
            val torrentUnavailable = LocalAddAvailability.torrentUnavailableReason(
                hasReviewedTorrent = add != null, hasDestination = destination != null, busy = busy,
                reviewedMetainfoCurrent = localReviewedMetainfoIsCurrent(magnet, sourceReading),
                aliasValid = validUniversalAddAlias(addAliasState?.value.orEmpty()),
                inventoryReady = addInventoryReady, placeSaving = placeSaving,
                hasVerifiedPlace = proposedAddDestination != null,
                previousAttemptUnresolved = localAddAttemptSession?.attemptedTicket != null,
                originalDocumentDeleting = originalAddDocument.deleting)
            val canAddTorrent = torrentUnavailable == null
            val addMagnet: () -> Unit = addMagnet@{
                if (sourceRead.job != null) return@addMagnet
                // Submitting closes the keyboard, so the form's collapse is not
                // racing an IME animation (see the Connect transition fix).
                addKeyboard?.hide()
                focusManager.clearFocus()
                val selectedDraft = addFolderDraft
                val selectedPlace = place
                val checkedMagnet = magnetCheck as? MagnetDraftCheck.Valid ?: return@addMagnet
                val frozenAlias = runCatching {
                    normalizedUniversalAddAlias(addAliasState?.value.orEmpty())
                }.getOrElse {
                    actions.noteProblem(tr("local_engine_screen.that_display_name_contains_unsupported_characters_or",
                        "That display name contains unsupported characters or exceeds 160 characters. Nothing was added."))
                    return@addMagnet
                }
                if (LocalUniversalAddAdapter.alreadyPresentInFreshInventory(
                        checkedMagnet.infoHash, transfers, inventory.confirmed && !inventoryStale)) {
                    actions.noteProblem(tr("local_engine_screen.this_exact_torrent_already_exists_on_this",
                        "This exact torrent already exists on this device. No second Add was sent. Open its transfer card instead."))
                    return@addMagnet
                }
                val selectedMagnet = checkedMagnet.normalized
                val autoStart = startAfterAdd
                val allowArtwork = automaticArtwork
                val orderLater = magnetFinishInOrder
                val ruleAtClick = magnetSeedingRule.takeIf { magnetRuleOffered }
                var seedingNote: String? = null
                val orderId = if (orderLater) java.util.UUID.randomUUID().toString().replace("-", "") else null
                val inventoryReadyAtClick = addInventoryReady
                actions.mutate(retainAddAfterNavigation = true) localMagnet@{
                    val selected = selectedPlace ?: run {
                        actions.noteProblem(tr("local_engine_screen.choose_a_verified_local_download_location_before",
                            "Choose a verified local download location before Add. Nothing was sent."))
                        return@localMagnet
                    }
                    val session = localAddAttemptSession
                    val frozenIntent = if (session == null) null else try {
                        LocalUniversalAddAdapter.magnetIntent(checkedMagnet, selected,
                            selectedDraft, autoStart, allowArtwork)
                    } catch (_: IllegalArgumentException) {
                        actions.noteProblem(tr("local_engine_screen.this_local_add_source_or_subfolder_is",
                            "This local Add source or subfolder is invalid. Nothing was sent."))
                        return@localMagnet
                    }
                    // The one shared Add lifecycle (as rTorrent and the protocol clients):
                    // Place/artwork checks before the boundary are known no-writes; once the
                    // native call is entered, any failure keeps the attempted-write fence.
                    val nativeAdd: suspend (io.github.gamesbyian.chunks.model.UniversalAddWriteBoundary,
                        java.util.concurrent.atomic.AtomicReference<LocalAddResult?>) -> LocalAddResult =
                        { boundary, returned -> withContext(Dispatchers.IO) {
                            val preflight = prepareLocalAddPlaceAndArtwork(
                                root = LocalDownloadPlaces.materialize(selected),
                                subfolder = selectedDraft, allowArtwork = allowArtwork,
                                persistExactExclusion = {
                                    val key = localAddedKey(checkedMagnet.infoHash)
                                    key != null && mediaController?.prepareForAdd(key, false) == true
                                })
                            when (preflight) {
                                LocalAddArtworkPreflight.InvalidPlace -> LocalAddResult.Refused(
                                    tr("local_engine_screen.the_download_location_or_subfolder_is_unavailable",
                                        "The download location or subfolder is unavailable, nonempty or unsafe. Nothing was added."))
                                LocalAddArtworkPreflight.PreferenceNotSaved -> LocalAddResult.Refused(
                                    tr("common.the_artwork_exclusion_could_not_be_saved",
                                        "The artwork exclusion could not be saved. Nothing was added. Try again or change Artwork & " +
                                        "metadata."))
                                is LocalAddArtworkPreflight.Ready -> {
                                    val engine = LocalEngineHolder.get(context, requireSpeedReadback = autoStart)
                                    // Only after Place AND exclusion are ready can
                                    // the frozen ticket cross the native write fence.
                                    boundary.enter()
                                    engine.addMagnet(selectedMagnet, preflight.folder,
                                        autoStartAfterMetadata = autoStart, orderId = orderId).also(returned::set)
                                        .also { added ->
                                            if (ruleAtClick != null && added !is LocalAddResult.Refused)
                                                seedingNote = io.github.gamesbyian.chunks.seeding.SeedingAddChoice.assign(
                                                    context, io.github.gamesbyian.chunks.seeding.LocalSeeding.ENVIRONMENT,
                                                    checkedMagnet.infoHash, ruleAtClick)
                                        }
                                }
                            }
                        } }
                    var wroteNative = false
                    var ticket: io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Ticket? = null
                    try {
                        val result: LocalAddResult = if (session != null && frozenIntent != null) {
                            // The ONE shared submit step (as rTorrent and the protocol clients),
                            // awaited inside the native lane that already holds the native gate.
                            val submitted = UniversalAddSubmission.admitAndRun(localAttemptController,
                                session.coordinator, frozenIntent, localAddCapabilities(),
                                localAddAvailability(inventoryReadyAtClick), acquireMutationGate = { true },
                                submittedAtEpochMillis = System.currentTimeMillis(),
                                freeze = { minted ->
                                    session.bindPlace(minted, selected)
                                    LocalNativeAddExecutor(session, selected, { it }, nativeAdd)
                                },
                                // App-owned read-only follow-up: Place/Start verification
                                // continues after leaving Add or Activity recreation.
                                followUp = LocalNativeAddObserver(session))
                            val run = when (submitted) {
                                is UniversalAddSubmission.RunResult.Refused -> {
                                    noteLocalAdmissionRefused(submitted.decision); return@localMagnet
                                }
                                is UniversalAddSubmission.RunResult.ClientBusy -> {
                                    actions.noteProblem(tr("local_engine_screen.another_local_add_is_still_settling_nothing",
                                        "Another local Add is still settling. Nothing was sent."))
                                    return@localMagnet
                                }
                                is UniversalAddSubmission.RunResult.Ran -> { ticket = submitted.ticket; submitted.run }
                            }
                            when (run) {
                                is io.github.gamesbyian.chunks.model.UniversalAddRun.Completed -> {
                                    wroteNative = run.writeMayHaveHappened; run.result
                                }
                                is io.github.gamesbyian.chunks.model.UniversalAddRun.Failed -> {
                                    inventory.markStale()
                                    actions.noteProblem(if (run.writeMayHaveHappened)
                                        tr("local_engine_screen.magnet_add_may_have_reached_the_native",
                                            "Magnet Add may have reached the native engine. Wait for a fresh exact transfer list; no " +
                                            "retry occurred.")
                                        else tr("local_engine_screen.the_magnet_could_not_be_prepared_for",
                                            "The magnet could not be prepared for Add. Nothing was sent."))
                                    return@localMagnet
                                }
                            }
                        } else LocalNativeAddExecutor.unfenced(nativeAdd).let { (r, entered) -> wroteNative = entered; r }
                        val enteredNative = java.util.concurrent.atomic.AtomicBoolean(wroteNative)
                        val orderSaved = if (orderLater && result is LocalAddResult.FetchingMetadata) withContext(Dispatchers.IO) {
                            val topics = io.github.gamesbyian.chunks.model.TorrentMagnetTopics.parse(selectedMagnet)
                            topics.btih == result.status.infoHash &&
                                finishInOrderStore.requestAfterMetadata(result.status.infoHash, topics.btmh, orderId)
                        } else true
                        message = when (result) {
                            is LocalAddResult.Refused -> if (enteredNative.get())
                                tr("local_engine_screen.the_local_engine_did_not_confirm_this",
                                    "The local engine did not confirm this magnet Add after its native write boundary. Check the " +
                                    "exact local transfer list; no retry occurred.")
                                else result.reason
                            is LocalAddResult.FetchingMetadata ->
                                if (autoStart) tr("local_engine_screen.magnet_added_discovering_metadata_payload_start_must",
                                    "Magnet added. Discovering metadata; payload Start must still be verified.")
                                else tr("local_engine_screen.magnet_added_in_metadata_only_mode_use",
                                    "Magnet added in metadata-only mode. Use Start after the metadata is ready.")
                            is LocalAddResult.AddedStopped -> null
                        }
                        if (!orderSaved) message = tr("local_engine_screen.finish_in_order_was_not_saved_review",
                            "{message} Finish in Order was not saved. Review the files after metadata arrives.",
                            message.orEmpty())
                        if (result is LocalAddResult.Refused) problemOutcome = message
                        // A returned native status with this ticket's exact
                        // generation token already proves new job registration.
                        // Announce that fact once for Combined navigation, while
                        // Start and future payload remain separately unverified.
                        val registeredHash = when (result) {
                            is LocalAddResult.FetchingMetadata -> result.status.infoHash
                            is LocalAddResult.AddedStopped -> result.status.infoHash
                            is LocalAddResult.Refused -> null
                        }
                        if (registeredHash != null && (session == null ||
                            (ticket != null && session.announceNativeRegistrationOnce(ticket)))) {
                            val verifiedAlias = exactNewAddAlias(
                                frozenAlias, checkedMagnet.infoHash, registeredHash)
                            if (verifiedAlias != null) {
                                // A user label for the two topics is visible only when a row
                                // proves both. Never publish it against the pending v1 locator.
                                val topics = io.github.gamesbyian.chunks.model.TorrentMagnetTopics.parse(selectedMagnet)
                                val pair = topics.btmh?.let {
                                    io.github.gamesbyian.chunks.model.TorrentIdentity(registeredHash, it)
                                }
                                val saved = if (pair != null) aliasStore.stageMagnetAlias(pair, verifiedAlias)
                                    else aliasStore.saveVerifiedNewAddAlias(
                                        TransferCollectionStore.LOCAL_ENGINE_SCOPE, registeredHash, verifiedAlias)
                                if (saved) {
                                    if (pair != null) message = tr("local_engine_screen.the_display_name_will_appear_after_both",
                                        "{message} The display name will appear after both magnet hashes are verified.",
                                        message.orEmpty())
                                    aliasRevision++
                                    addAliasState?.let { aliasDraft ->
                                        if (aliasDraft.value == frozenAlias) aliasDraft.value = ""
                                    }
                                } else message = tr("local_engine_screen.magnet_registered_but_its_chunks_display_name",
                                    "{message} Magnet registered but its Chunks display name was not saved.",
                                    message.orEmpty())
                            }
                            rememberAdded(registeredHash, message, LocalAddNotice.magnet(result, selectedMagnet),
                                mayCopyLater = !autoStart && result is LocalAddResult.FetchingMetadata)
                            if (!autoStart && result is LocalAddResult.FetchingMetadata)
                                withContext(Dispatchers.IO) { StandingRoutes.enroll(context, result.status) }
                        }
                        if (result !is LocalAddResult.Refused) {
                            automaticArtwork = true
                            if (autoStart) {
                                try { LocalEngineService.start(context) } catch (_: Exception) {
                                    actions.noteProblem(tr("local_engine_screen.magnet_admitted_but_android_did_not_start",
                                        "Magnet admitted, but Android did not start the background service. Keep Chunks open."))
                                }
                            }
                            magnet = ""
                            addFolderDraft = ""
                            currentAddPlaceId = null
                            addExpanded = false
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // Only post-Add bookkeeping can fail here: the lifecycle already
                        // settled the ticket from what the native engine returned.
                        inventory.markStale()
                        actions.noteProblem(tr("local_engine_screen.magnet_add_may_have_reached_the_native",
                            "Magnet Add may have reached the native engine. Wait for a fresh exact transfer list; no retry occurred."))
                    }
                }
            }
            val addTorrent: (File?) -> Unit = confirm@{ scheduledDestination ->
                localTorrentAddWitness("click-received")
                val add = add ?: return@confirm
                if (!localReviewedMetainfoIsCurrent(magnet, sourceReading) || pending !== add) {
                    localTorrentAddWitness("review-stale")
                    return@confirm
                }
                // Freeze on the explicit Add click before native admission or
                // any suspension. Editing a different draft cannot redirect a
                // previously verified job's Chunks-only list name.
                val frozenAlias = runCatching {
                    normalizedUniversalAddAlias(addAliasState?.value.orEmpty())
                }.getOrElse {
                    localTorrentAddWitness("alias-invalid")
                    actions.noteProblem(tr("local_engine_screen.that_display_name_contains_unsupported_characters_or",
                        "That display name contains unsupported characters or exceeds 160 characters. Nothing was added."))
                    return@confirm
                }
                if (LocalUniversalAddAdapter.alreadyPresentInFreshInventory(
                        add.preview.identity.legacyLocator(), transfers, inventory.confirmed && !inventoryStale)) {
                    localTorrentAddWitness("duplicate")
                    actions.noteProblem(if (add.preview.v2InfoHash != null)
                        tr("local_engine_screen.a_local_job_already_uses_this_transfer",
                            "A Local job already uses this transfer ID. Check its full hashes in Details. Nothing was added.")
                    else tr("local_engine_screen.this_exact_torrent_already_exists_on_this",
                        "This exact torrent already exists on this device. No second Add was sent. Open its transfer card instead."))
                    return@confirm
                }
                val selectedDraft = addFolderDraft
                val selectedPlace = place
                val autoStart = startAfterAdd
                val allowArtwork = automaticArtwork
                // Frozen at the click: native index -> reviewed path of each raised/lowered file.
                val frozenLevels = addFiles.orEmpty()
                    .filter { it.index !in skippedFiles && fileLevels[it.index] != null }
                    .associate { it.index to (it.path to fileLevels.getValue(it.index)) }
                // Finish in Order manages every file's priority itself: only without the
                // person's own Low/High choices.
                val orderAfterAdd = finishInOrderAfterAdd && frozenLevels.isEmpty()
                val orderAtClick = AddFinishOrder.shown(arrangedOrder, addFiles, skippedFiles)
                val inventoryReadyAtClick = addInventoryReady
                // Frozen at the click: only this exact reviewed offer may be renamed.
                val ruleAtClick = seedingRule
                var seedingNote: String? = null
                val reviewedRecovery = addRecovery?.takeIf { useRecovery && it.first == add.preview.identity.encode() }?.second
                if (useRecovery && (reviewedRecovery == null || reviewedRecovery.definition != add.preview.identity)) {
                    actions.noteProblem(tr("local_engine_screen.review_the_partial_files_again_the_torrent",
                        "Review the partial files again. The torrent definition changed."))
                    return@confirm
                }
                var recoveryNote: String? = null
                var orderNote: String? = null
                var verifyAfterAdd: String? = null
                // Frozen at the click: native index -> reviewed path of each file to skip.
                val frozenSkips = addFiles.orEmpty().filter { it.index in skippedFiles }.associate { it.index to it.path }
                var skipNote: String? = null
                var priorityNote: String? = null
                var skipConfirmed = true
                if (addFiles != null && frozenSkips.size >= addFiles.orEmpty().size && frozenSkips.isNotEmpty()) {
                    localTorrentAddWitness("no-wanted-files")
                    actions.noteProblem(tr("local_engine_screen.choose_at_least_one_file_to_download",
                        "Choose at least one file to download. Nothing was added."))
                    return@confirm
                }
                // Frozen with the Add click: only the reviewed user document, never a URL.
                val frozenOriginal = add.originalDocument
                val frozenHandling = if (frozenOriginal != null) originalHandling ?: OriginalTorrentHandling.KEEP
                    else OriginalTorrentHandling.KEEP
                val frozenDeletable = frozenOriginal != null && originalDeletable
                originalAddDocument.note = null
                var submittedBytes: ByteArray? = null
                actions.mutate(retainAddAfterNavigation = true,
                    onBlocked = { localTorrentAddWitness("mutation-blocked") }) localDocument@{
                    localTorrentAddWitness("operation-started")
                    val selected = selectedPlace ?: run {
                        localTorrentAddWitness("place-missing")
                        actions.noteProblem(tr("local_engine_screen.choose_a_verified_local_download_location_before",
                            "Choose a verified local download location before Add. Nothing was sent."))
                        return@localDocument
                    }
                    val session = localAddAttemptSession
                    val frozenIntent = if (session == null) null else try {
                        // Read-only validation can parse up to 10 MiB of metainfo.
                        // Keep it off the UI thread; authorization remains on
                        // the UI lane after one immutable byte snapshot is ready.
                        withContext(Dispatchers.Default) {
                            LocalUniversalAddAdapter.torrentIntent(add, selected,
                                selectedDraft, autoStart, allowArtwork)
                        }
                    } catch (_: IllegalArgumentException) {
                        localTorrentAddWitness("intent-refused")
                        actions.noteProblem(tr("local_engine_screen.this_torrent_source_or_subfolder_is_invalid",
                            "This .torrent source or subfolder is invalid. Nothing was sent."))
                        return@localDocument
                    }
                    // Set once by the shared submit step's freeze, before the native call.
                    var admitted: io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Ticket? = null
                    // The one shared Add lifecycle (as rTorrent and the protocol clients):
                    // Place/artwork/partial-file checks before the boundary are known
                    // no-writes; after the native call, any failure keeps the fence.
                    val nativeAdd: suspend (io.github.gamesbyian.chunks.model.UniversalAddWriteBoundary,
                        java.util.concurrent.atomic.AtomicReference<LocalAddResult?>) ->
                        Pair<LocalAddResult, io.github.gamesbyian.chunks.engine.LocalCommandResult?> =
                        { boundary, returned -> withContext(Dispatchers.IO) {
                            localTorrentAddWitness("place-and-artwork-check")
                            val verifiedRoot = LocalDownloadPlaces.materialize(selected) { failure ->
                                localTorrentAddWitness("place-root-detail kind=${selected.kind.name} reason=${failure.name}")
                            }
                            val preflight = prepareLocalAddPlaceAndArtwork(
                                root = verifiedRoot,
                                subfolder = selectedDraft, allowArtwork = allowArtwork,
                                persistExactExclusion = {
                                    val key = localAddedKey(add.preview.identity.legacyLocator(), add.preview.identity)
                                    key != null && mediaController?.prepareForAdd(key, false) == true
                                })
                            when (preflight) {
                                LocalAddArtworkPreflight.InvalidPlace -> {
                                    localTorrentAddWitness(
                                        if (verifiedRoot == null) "place-root-refused" else "place-subfolder-refused"
                                    )
                                    LocalAddResult.Refused(
                                        tr("local_engine_screen.the_download_location_or_subfolder_is_unavailable",
                                            "The download location or subfolder is unavailable, nonempty or unsafe. Nothing was " +
                                            "added.")) to null
                                }
                                LocalAddArtworkPreflight.PreferenceNotSaved -> {
                                    localTorrentAddWitness("artwork-check-refused")
                                    LocalAddResult.Refused(
                                        tr("common.the_artwork_exclusion_could_not_be_saved",
                                            "The artwork exclusion could not be saved. Nothing was added. Try again or change Artwork " +
                                            "& metadata.")) to null
                                }
                                is LocalAddArtworkPreflight.Ready -> {
                                    localTorrentAddWitness("place-and-artwork-ready")
                                    val engine = LocalEngineHolder.get(context, requireSpeedReadback = autoStart)
                                    // The shared ticket freezes the exact reviewed
                                    // bytes: never execute with the mutable screen
                                    // holder after authorization and a suspend gap.
                                    val authorizedBytes = admitted?.intent?.source?.metainfoForSubmission()
                                        ?: add.bytes
                                    // Explicitly approved foreign partial files are renamed
                                    // (never replaced) before the checked Add verifies pieces.
                                    val adoption = engine.adoptPartialsBeforeAdd(authorizedBytes, preflight.folder, reviewedRecovery)
                                    if (adoption is io.github.gamesbyian.chunks.engine.ForeignPartialAddPlan.Adoption.Refused) {
                                        localTorrentAddWitness("partial-adoption-refused")
                                        return@withContext LocalAddResult.Refused(
                                            tr("local_engine_screen.partial_files_were_not_reused_nothing_was",
                                                "Partial files were not reused: {problem}. Nothing was added. Review the folder and " +
                                                "try again.",
                                                adoption.problem)) to null
                                    }
                                    if (scheduledDestination != null && !WatchedAddSchedule.destinationClear(
                                            scheduledDestination, preflight.folder, add.preview.name))
                                        return@withContext LocalAddResult.Refused(
                                            tr("local_engine_screen.scheduled_location_changed_or_is_in_use",
                                                "Scheduled location changed or is in use. Nothing added.")) to null
                                    boundary.enter()
                                    localTorrentAddWitness("native-boundary-entered")
                                    submittedBytes = authorizedBytes
                                    // The ONE native Local Add sequence (shared with the
                                    // shared-port LocalTorrentClient): checked stopped Add →
                                    // reviewed skips matched to the job's own index and path →
                                    // Finish in Order while stopped → Start only if confirmed,
                                    // else "Stopped after verification" of existing files.
                                    val execution = LocalAddExecution.torrent(
                                        engine, authorizedBytes, preflight.folder,
                                        reviewedFileIdentity = add.preview.identity,
                                        skipsRequested = frozenSkips.isNotEmpty(),
                                        reviewedSkips = { files -> AddFileChoices.reviewedSkips(files, frozenSkips) },
                                        startNow = autoStart,
                                        reviewedPriorities = frozenLevels.takeIf { it.isNotEmpty() }?.let { levels ->
                                            { files ->
                                                AddFileChoices.reviewedSkips(files, levels.mapValues { it.value.first })
                                                    ?.associate { file -> file.index to
                                                        LocalTorrentClient.nativePriority(levels.getValue(file.index).second) }
                                            }
                                        },
                                        beforeStart = { registration ->
                                            if (orderAfterAdd) orderNote = enableFinishInOrderAfterAdd(context, engine, registration, orderAtClick)
                                        },
                                        onAdded = { result ->
                                            returned.set(result)
                                            connectNamedPeers(engine, result, add)
                                            // Before any Start, under the key the seeding owner will read.
                                            if (ruleAtClick != null && result is LocalAddResult.AddedStopped)
                                                seedingNote = io.github.gamesbyian.chunks.seeding.SeedingAddChoice.assign(
                                                    context, io.github.gamesbyian.chunks.seeding.LocalSeeding.ENVIRONMENT,
                                                    result.status.seedingIdentity().takeIf {
                                                        add.preview.identity.v2 == null || result.status.verifiedV2Identity != null
                                                    }, ruleAtClick)
                                        })
                                    val added = execution.added
                                    if (adoption is io.github.gamesbyian.chunks.engine.ForeignPartialAddPlan.Adoption.Renamed) {
                                        val count = adoption.receipt.count
                                        recoveryNote = if (added is LocalAddResult.Refused) {
                                            if (io.github.gamesbyian.chunks.engine.ForeignPartialAddPlan.undo(preflight.folder, adoption))
                                                tr("local_engine_screen.the_partial_files_were_given_back_their",
                                                    "The partial files were given back their original names.")
                                            else tr("local_engine_screen.some_partial_files_keep_the_torrents_file",
                                                "Some partial files keep the torrent's file names; nothing was deleted.")
                                        } else tr("local_engine_screen.reusing_partial_file_from_another_app_chunks",
                                            "Reusing {count}{count, plural, one { partial file} other { partial files}} from another " +
                                            "app. Chunks checks every piece and downloads only what is missing.",
                                            count)
                                    }
                                    if (frozenSkips.isNotEmpty() && added is LocalAddResult.AddedStopped) {
                                        skipConfirmed = execution.skipsConfirmed
                                        skipNote = AddFileChoices.outcomeNote(execution.skipOutcome, frozenSkips.size, autoStart)
                                    }
                                    if (frozenLevels.isNotEmpty() && added is LocalAddResult.AddedStopped) {
                                        if (!AddFileChoices.confirmed(execution.priorityOutcome)) skipConfirmed = false
                                        priorityNote = AddFileChoices.priorityNote(
                                            execution.priorityOutcome, frozenLevels.size, autoStart)
                                    }
                                    if (execution.verifyingExisting) verifyAfterAdd = added.let {
                                        (it as LocalAddResult.AddedStopped).status.infoHash
                                    }
                                    added to execution.start
                                }
                            }
                        } }
                    var wroteNative = false
                    var ticket: io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Ticket? = null
                    try {
                        val result = if (session != null && frozenIntent != null) {
                            localTorrentAddWitness("admission-requested")
                            val submitted = UniversalAddSubmission.admitAndRun(localAttemptController,
                                session.coordinator, frozenIntent, localAddCapabilities(),
                                localAddAvailability(inventoryReadyAtClick), acquireMutationGate = { true },
                                submittedAtEpochMillis = System.currentTimeMillis(),
                                freeze = { minted ->
                                    session.bindPlace(minted, selected)
                                    localTorrentAddWitness("ticket-frozen")
                                    admitted = minted
                                    LocalNativeAddExecutor(session, selected, { it.first }, nativeAdd)
                                },
                                followUp = LocalNativeAddObserver(session))
                            val run = when (submitted) {
                                is UniversalAddSubmission.RunResult.Refused -> {
                                    localTorrentAddWitness("admission-refused")
                                    noteLocalAdmissionRefused(submitted.decision); return@localDocument
                                }
                                is UniversalAddSubmission.RunResult.ClientBusy -> {
                                    localTorrentAddWitness("admission-client-busy")
                                    actions.noteProblem(tr("local_engine_screen.another_local_add_is_still_settling_nothing",
                                        "Another local Add is still settling. Nothing was sent."))
                                    return@localDocument
                                }
                                is UniversalAddSubmission.RunResult.Ran -> { ticket = submitted.ticket; submitted.run }
                            }
                            when (run) {
                                is io.github.gamesbyian.chunks.model.UniversalAddRun.Completed -> {
                                    wroteNative = run.writeMayHaveHappened; run.result
                                }
                                is io.github.gamesbyian.chunks.model.UniversalAddRun.Failed -> {
                                    localTorrentAddWitness(if (run.writeMayHaveHappened) "unverified-native-result" else "prewrite-failure")
                                    inventory.markStale()
                                    actions.noteProblem(if (run.writeMayHaveHappened)
                                        tr("local_engine_screen.torrent_add_may_have_reached_the_native",
                                            "Torrent Add may have reached the native engine. Check the next fresh exact transfer " +
                                            "list; no retry occurred.")
                                        else tr("local_engine_screen.the_torrent_could_not_be_prepared_for",
                                            "The .torrent could not be prepared for Add. Nothing was sent."))
                                    return@localDocument
                                }
                            }
                        } else LocalNativeAddExecutor.unfenced(nativeAdd).let { (r, entered) -> wroteNative = entered; r }
                        val enteredNative = java.util.concurrent.atomic.AtomicBoolean(wroteNative)
                        val (added, started) = result
                        message = when (added) {
                            is LocalAddResult.Refused -> if (enteredNative.get())
                                tr("local_engine_screen.the_native_local_engine_did_not_confirm",
                                    "The native local engine did not confirm this torrent Add after entering its write boundary. " +
                                    "Check the exact local transfer list; no retry occurred.")
                                else added.reason
                            is LocalAddResult.FetchingMetadata -> tr("local_engine_screen.metadata_is_still_loading",
                                "Metadata is still loading.")
                            is LocalAddResult.AddedStopped -> when (started?.outcome) {
                                LocalCommandOutcome.VERIFIED -> {
                                    val serviceOk = try {
                                        LocalEngineService.start(context)
                                        true
                                    } catch (_: Exception) { false }
                                    if (serviceOk) tr("local_engine_screen.added_and_started_check_peer_availability_and",
                                        "Added and started. Check peer availability and downloaded bytes in the transfer list.")
                                    else tr("local_engine_screen.added_and_started_but_android_refused_background",
                                        "Added and started, but Android refused background service. Keep Chunks open.")
                                }
                                LocalCommandOutcome.REFUSED ->
                                    localAddStartRefusal(started)
                                LocalCommandOutcome.UNCERTAIN -> {
                                    inventory.markStale()
                                    tr("local_engine_screen.added_but_start_was_not_confirmed_check",
                                        "Added, but Start was not confirmed. Check the next local transfer list before trying again.")
                                }
                                LocalCommandOutcome.NOT_FOUND ->
                                    tr("local_engine_screen.added_but_could_not_locate_the_torrent",
                                        "Added but could not locate the torrent for Start. Inspect the list before retrying.")
                                null -> if (verifyAfterAdd != null)
                                    tr("local_engine_screen.added_stopped_checking_the_files_already_in",
                                        "Added stopped. Checking the files already in this folder; it stops by itself when the check " +
                                        "ends and downloads nothing until you press Start.")
                                else tr("local_engine_screen.added_stopped_start_manually_from_its_transfer",
                                    "Added stopped. Start manually from its transfer card.")
                            }
                        }
                        recoveryNote?.let { note -> message = listOfNotNull(message, note).joinToString(" ") }
                        orderNote?.let { note -> message = listOfNotNull(message, note).joinToString(" ") }
                        skipNote?.let { note -> message = listOfNotNull(message, note).joinToString(" ") }
                        priorityNote?.let { note -> message = listOfNotNull(message, note).joinToString(" ") }
                        seedingNote?.let { note -> message = listOfNotNull(message, note).joinToString(" ") }
                        if (added is LocalAddResult.Refused || (added is LocalAddResult.AddedStopped &&
                                started != null && started.outcome != LocalCommandOutcome.VERIFIED) ||
                            (added is LocalAddResult.AddedStopped && !skipConfirmed))
                            problemOutcome = message
                        if (added is LocalAddResult.AddedStopped && (session == null ||
                            (ticket != null && session.announceNativeRegistrationOnce(ticket)))) {
                            val exact = added.status.infoHash == add.preview.identity.legacyLocator() &&
                                added.status.verifiedV2Identity == add.preview.identity.takeIf { it.v2 != null } &&
                                added.status.nativeReviewToken.isNotBlank()
                            val verifiedAlias = frozenAlias?.takeIf { exact }
                            if (verifiedAlias != null) {
                                val full = added.status.verifiedV2Identity
                                val saved = if (full != null) aliasStore.saveVerifiedLocalBep52Alias(full, verifiedAlias)
                                    else aliasStore.saveVerifiedNewAddAlias(TransferCollectionStore.LOCAL_ENGINE_SCOPE,
                                        added.status.localRecordIdentity(), verifiedAlias)
                                if (saved) {
                                    aliasRevision++
                                    addAliasState?.let { aliasDraft ->
                                        if (aliasDraft.value == frozenAlias) aliasDraft.value = ""
                                    }
                                } else message = tr("local_engine_screen.the_transfer_was_added_but_its_chunks",
                                    "{message} The transfer was added but its Chunks display name was not saved.",
                                    message.orEmpty())
                            }
                            // Source file handling only after THIS ticket's positively read-back
                            // new native registration; a refused, duplicate or uncertain Add keeps it.
                            val original = frozenOriginal
                            val verifiedBytes = submittedBytes
                            if (original != null && verifiedBytes != null && session != null && ticket != null &&
                                frozenHandling != OriginalTorrentHandling.KEEP &&
                                exact && !added.status.identityUnresolved && add.stillMatchesReviewedSource(verifiedBytes)) {
                                val retired = OriginalSourceRetirement.afterAdd(context,
                                    RemoteAddSession.FrozenOriginalHandling(original, frozenHandling,
                                        frozenDeletable, verifiedBytes),
                                    io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL.value,
                                    added.status.infoHash, verifiedIdentity = add.preview.identity)
                                originalAddDocument.deletion = retired.deletion
                                originalAddDocument.note = retired.note
                                originalAddDocument.problem = retired.problem
                            }
                            rememberAdded(added.status.infoHash, message, LocalAddNotice.from(added, add.preview.identity), added.status.verifiedV2Identity)
                        }
                        if (added !is LocalAddResult.Refused) {
                            automaticArtwork = true
                            pending = null
                            addFolderDraft = ""
                            currentAddPlaceId = null
                            addExpanded = false
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        localTorrentAddWitness("operation-cancelled")
                        throw cancel
                    } catch (_: Exception) {
                        localTorrentAddWitness("operation-failed")
                        // The owner still reconciles from a fresh exact inventory after an
                        // exception outside the lifecycle result.
                        inventory.markStale()
                        actions.noteProblem(tr("local_engine_screen.torrent_add_may_have_reached_the_native",
                            "Torrent Add may have reached the native engine. Check the next fresh exact transfer list; no retry " +
                            "occurred."))
                    }
                }
            }
            val hasMagnetDraft = magnet.isNotEmpty() && !isLink && !isBrowserPeerInput(magnet)
            // Expose the actual admission prerequisite, not raw source, path or engine detail.
            val magnetUnavailable = LocalAddAvailability.magnetUnavailableReason(
                busy = busy, sourceReading = sourceReading, inventoryReady = addInventoryReady,
                settingsSaving = deviceSettings.dhtSaving || placeSaving, hasVerifiedPlace = proposedAddDestination != null,
                draft = magnetCheck,
                aliasValid = validUniversalAddAlias(addAliasState?.value.orEmpty()),
                previousAttemptUnresolved = localAddAttemptSession?.attemptedTicket != null)
            val disabledReason = when {
                localAddAttemptSession?.attemptedTicket != null -> tr("common.finish_the_previous_add_before_adding_another",
                    "Finish the previous Add before adding another.")
                peerSource != null && peerSource.requiredV1 == null -> tr("local_engine_screen.review_metadata_from_peers_or_choose_a",
                    "Review metadata from peers or choose a matching .torrent first.")
                isBrowserPeerInput(magnet) && add != null -> tr("local_engine_screen.clear_the_field_and_cancel_the_previous",
                    "Clear the field and cancel the previous review before using a browser definition.")
                isBrowserPeerInput(magnet) -> tr("local_engine_screen.review_the_browser_definition_offline_first",
                    "Review the browser definition offline first.")
                isLink -> tr("common.get_the_torrent_from_this_link_first",
                    "Get the .torrent from this link first (Get torrent from link above).")
                else -> tr("common.add_a_magnet_or_torrent_link_or", "Add a magnet or torrent link, or open a .torrent, to continue.")
            }
            val peerReview: @Composable () -> Unit = {
                if (peerSource != null) {
                    val candidate = magnet
                    LocalPeerMetadataReview(peerSource, sourceEnabled && !sourceReading && !deviceSettings.dhtSaving, deviceSettings.dht,
                        begin = {
                            initialTorrentUri?.let(onTorrentConsumed)
                            sourceRead.begin()
                        },
                        finish = { read -> sourceRead.finished(read) }
                    ) { read, reviewed ->
                        if (sourceRead.current(read) && magnet == candidate && !busy &&
                            localAddAttemptSession?.attemptedTicket == null) {
                            if (reviewed == null) actions.noteProblem(tr("local_engine_screen.no_complete_public_definition_could_be_verified",
                                "No complete public definition could be verified. Check discovery, Local conditions and existing " +
                                "transfers, or open the .torrent file."))
                            else {
                                pending = reviewed
                                clipboardFilled = null
                                magnet = ""
                                message = if (reviewed.proposedFiles == null) tr("local_engine_screen.metadata_verified_review_the_files_and_destination",
                                    "Metadata verified. Review the files and destination before adding.")
                                    else tr("local_engine_screen.magnet_file_choices_applied_to_this_draft",
                                        "Magnet file choices applied to this draft. Check the selected files and destination before " +
                                        "adding.")
                            }
                        }
                    }
                }
            }
            UniversalAddForm(
                capabilities = UniversalAddClientCapabilities.LOCAL,
                footer = addFooter,
                displayName = addAliasState,
                statusKey = listOf(localAddAttemptSession?.attemptedTicket, message, busy && localAddAttemptSession?.attemptedTicket != null)
                    .takeIf { localAddAttemptSession?.attemptedTicket != null || message != null },
                chosen = when {
                    add != null && magnet.isBlank() -> UniversalAddChosen.torrent(add, add.preview.name, add.preview.sizeBytes,
                        add.preview.fileCount, sourceEnabled && !sourceReading, onClear = cancel@{
                            if (busy || (pending !== add && sourceRead.job == null)) return@cancel
                            sourceRead.cancel()
                            pending = null
                            initialTorrentUri?.let(onTorrentConsumed)
                            currentAddPlaceId = null
                            addFolderDraft = ""
                        })
                    add == null && !isLink && magnetCheck is MagnetDraftCheck.Valid &&
                        (peerSource == null || peerSource.requiredV1 != null) ->
                        UniversalAddChosen.magnet(magnet, magnetCheck.displayName, sourceEnabled && !sourceReading)
                    else -> null
                },
                source = {
                    val expected = magnet
                    val browserReview: ((PendingLocalAdd) -> Unit)? =
                        if (add != null || !sourceEnabled || sourceReading || linkFetching) null
                        else { reviewed ->
                            if (isQrSourceOwnerCurrent() && pending == null && magnet == expected && !busy &&
                                sourceRead.job == null && !linkFetching && localAddAttemptSession?.attemptedTicket == null) {
                                initialTorrentUri?.let(onTorrentConsumed)
                                clipboardFilled = null
                                magnet = ""
                                pending = reviewed
                                message = tr("local_engine_screen.compare_the_v1_hash_with_the_sender",
                                    "Compare the V1 hash with the sender. Local needs native peers and cannot connect to WebRTC " +
                                    "browsers. Nothing has been added.")
                            }
                        }
                    // The one shared source-first intake (as rTorrent and the protocol clients).
                    UniversalAddSourceSection(
                        localDraft = true,
                        onBrowserDefinition = browserReview,
                        text = magnet,
                        sourceLink = sourceLink,
                        textIsSelectedSource = peerSource == null || peerSource.requiredV1 != null,
                        onDiscover = onDiscover,
                        onTextChange = { selectTextSource(it.trim()) },
                        enabled = sourceEnabled,
                        onOpenTorrent = { picker.launch(arrayOf("*/*")) },
                        readingTorrent = sourceReading,
                        linkFetching = linkFetching,
                        // Read-only source validation does not require a local Place.
                        // Actual Add still requires the existing fresh inventory/Place gates.
                        // An existing verified review remains selected until the replacement fetch
                        // succeeds and validates; refusal must never require discarding it first.
                        onFetchLink = fetch@{ link ->
                            if (!sourceEnabled || sourceReading || link != LocalTorrentLink.forDraft(magnet)) return@fetch
                            initialTorrentUri?.let(onTorrentConsumed)
                            linkFetching = true
                            scope.launch {
                                val read = sourceRead.begin()
                                try {
                                    androidx.compose.runtime.snapshotFlow { busy }.first { !it }
                                    val result = withContext(Dispatchers.IO) {
                                        LocalTorrentLink.fetchForDraft(link, fetchTorrentDocument)
                                    }
                                    if (sourceRead.job !== read || link != LocalTorrentLink.forDraft(magnet)) return@launch
                                    when (result) {
                                        is TorrentLinkResult.Fetched -> {
                                            // The same reviewed .torrent Add as the picker and Android share.
                                            pending = PendingLocalAdd(result.preview, result.bytes, proposedFiles = result.proposedFiles)
                                            magnet = ""
                                            clipboardFilled = null
                                            message = tr("local_engine_screen.torrent_from_is_ready_to_review_below",
                                                "Torrent from {resultDisplay} is ready to review below. Nothing has been added.",
                                                result.display)
                                        }
                                        is TorrentLinkResult.Refused -> actions.noteProblem(result.message)
                                    }
                                } finally {
                                    sourceRead.finished(read)
                                    linkFetching = false
                                }
                            }
                        },
                        onPaste = { selectTextSource(it) },
                        onNothingToPaste = { message = UniversalAddSourceText.NOTHING_TO_PASTE },
                        captureQrSource = {
                            val expectedText = magnet
                            val expectedDocument = pending
                            val stillCurrent = {
                                isQrSourceOwnerCurrent() && !busy && localAddAttemptSession?.attemptedTicket == null &&
                                    sourceRead.job == null && !linkFetching &&
                                    magnet == expectedText && pending === expectedDocument
                            }
                            stillCurrent
                        },
                        modifier = Modifier.bringIntoViewRequester(addRequester)
                    ) {
                        // Until a link has complete metadata it isn't an accepted source.
                        if (peerSource?.requiredV1 == null) peerReview()
                    }
                    if (add != null && magnet.isNotBlank()) {
                        Text(tr("local_engine_screen.a_newer_torrent_source_is_entered_resolve",
                            "A newer torrent source is entered. Resolve or clear it to add {previewName} instead.",
                            add.preview.name),
                            style = MaterialTheme.typography.bodySmall)
                    }
                },
                destination = { addDestinationPicker?.invoke() },
                warnings = {
                        if (clipboardFilled != null && magnet == clipboardFilled) ClipboardPrefillNote(
                            onClear = { magnet = ""; clipboardFilled = null },
                            enabled = !busy && !sourceReading && localAddAttemptSession?.attemptedTicket == null)
                    if (magnet.isNotEmpty() && !isLink) LocalMagnetDiscoveryPrompt(
                        magnet = magnet,
                        dhtEnabled = deviceSettings.dht,
                        applying = deviceSettings.dhtSaving,
                        blocked = busy || inventoryStale,
                        onEnable = {
                            if (onOpenOptions != null) {
                                localOptionsSearch = "dht"
                                onOpenOptions()
                            } else deviceSettings.requestDht(true)
                        },
                        opensOptions = onOpenOptions != null
                    )
                    if (add != null && magnet.isBlank()) LocalAddCautions(add.preview, addStorage,
                        recovery = addRecovery?.takeIf { it.first == add.preview.identity.encode() }?.second,
                        useRecovery = useRecovery, enabled = canAddTorrent, onUseRecovery = { useRecovery = it })
                    if (add?.watchedOrigin != null && place != null && proposedAddDestination != null &&
                        canAddTorrent && localAddAttemptSession != null && !useRecovery && !finishInOrderAfterAdd &&
                        skippedFiles.isEmpty() && fileLevels.isEmpty() && addAliasState?.value.isNullOrEmpty()) {
                        val start = startAfterAdd
                        val artwork = automaticArtwork
                        val folder = addFolderDraft
                        WatchedAddTimer(add, place, proposedAddDestination, start, artwork, current = {
                            isQrSourceOwnerCurrent() && pending === add && !busy && !placeSaving &&
                                sourceRead.job == null && magnet.isBlank() && localAddAttemptSession.attemptedTicket == null &&
                                startAfterAdd == start && automaticArtwork == artwork && addFolderDraft == folder &&
                                !useRecovery && !finishInOrderAfterAdd && skippedFiles.isEmpty() && fileLevels.isEmpty() &&
                                addAliasState?.value.isNullOrEmpty() &&
                                placeResolution?.let { LocalAddPlacePolicy.resolve(it, currentAddPlaceId).selected } == place
                        }, submit = addTorrent)
                    }
                },
                place = when {
                    addPlaceResolution == null -> UniversalAddPlaceLine(tr("local_engine_screen.checking_where_this_device_can_save_downloads",
                        "Checking where this device can save downloads…"))
                    place == null || (placeResolution != null && destination == null) ->
                        UniversalAddPlaceLine(tr("local_engine_screen.no_local_download_location_is_available",
                            "No local download location is available"), problem = true)
                    addFolderNameInvalid -> UniversalAddPlaceLine(tr("local_engine_screen.check_the_subfolder_name",
                        "Check the subfolder name"), problem = true)
                    else -> UniversalAddPlaceLine(place.title + (if (addFolderDraft.isBlank()) "" else " / " + addFolderDraft.trim()) +
                        if (addPlaceResolution.provenance == LocalPlaceResolution.Provenance.FALLBACK)
                            tr("local_engine_screen.your_saved_location_is_unavailable", " (your saved location is unavailable)") else "")
                },
                changePlace = {
                    LocalAddPlaceShortcutsPicker(
                        resolution = addPlaceResolution,
                        enabled = !busy && !inventoryStale && !placeSaving &&
                            localAddAttemptSession?.attemptedTicket == null,
                        defaultResolution = placeResolution,
                        onChoose = { choice -> currentAddPlaceId = LocalAddPlacePolicy.identity(choice.place) },
                        onUseDefault = { currentAddPlaceId = null },
                        onSaveDefault = { choice ->
                            placeSaving = true
                            scope.launch {
                                val saved = withContext(Dispatchers.IO) {
                                    try {
                                        // Recheck the exact root, including removable-volume identity.
                                        LocalDownloadPlaces.choice(context, choice.place.kind)?.takeIf {
                                            LocalAddPlacePolicy.identity(it.place) == LocalAddPlacePolicy.identity(choice.place)
                                        }?.let { LocalDownloadPlaces.remember(context, it) } == true
                                    } catch (_: Exception) { false }
                                }
                                if (saved) {
                                    placeCheck++
                                    message = tr("local_engine_screen.local_default_saved_for_future_adds_existing",
                                        "Local default saved for future Adds. Existing transfers keep their files where they are.")
                                } else actions.noteProblem(tr("local_engine_screen.that_download_location_could_not_be_saved",
                                    "That download location could not be saved. Check local download locations before trying again."))
                                placeSaving = false
                            }
                        },
                        onUseAutomatic = {
                            placeSaving = true
                            scope.launch {
                                val forgotten = withContext(Dispatchers.IO) {
                                    try { LocalDownloadPlaces.forget(context) } catch (_: Exception) { false }
                                }
                                if (forgotten) {
                                    placeCheck++
                                    message = tr("local_engine_screen.new_local_downloads_use_the_automatic_location",
                                        "New local downloads use the automatic location. Existing transfers keep their files where " +
                                        "they are.")
                                } else actions.noteProblem(tr("local_engine_screen.the_saved_download_location_could_not_be",
                                    "The saved download location could not be cleared. Check local download locations before trying " +
                                    "again."))
                                placeSaving = false
                            }
                        },
                        onRequestStoragePermission = {
                            storagePermission.launch(LocalDownloadPlaces.ANDROID_10_STORAGE_PERMISSIONS)
                        }
                    )
                    OutlinedTextField(
                        value = addFolderDraft,
                        onValueChange = { addFolderDraft = it },
                        label = { Text(tr("local_engine_screen.new_subfolder_optional", "New subfolder (optional)")) },
                        singleLine = true,
                        // A folder name is typed exactly: no autocorrect or auto-capitalisation.
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                        // Only the typed name can be wrong; an unresolved download location is
                        // reported separately ("Checking where this device can save…").
                        isError = addFolderNameInvalid,
                        enabled = !busy && !inventoryStale && localAddAttemptSession?.attemptedTicket == null,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(tr("local_engine_screen.created_when_you_add_a_folder_that",
                        "Created when you add. A folder that already has files is refused."),
                        style = MaterialTheme.typography.bodySmall)
                    if (addFolderNameInvalid)
                        SelectableMessage(tr("local_engine_screen.use_one_plain_folder_name_without_slashes",
                            "Use one plain folder name, without slashes, dot-prefixed names, control characters or path traversal."),
                            color = MaterialTheme.colorScheme.error)
                    else if (proposedAddDestination != null)
                        Text(proposedAddDestination.absolutePath,
                            style = MaterialTheme.typography.bodySmall)
                },
                start = UniversalAddToggle(startAfterAdd, sourceEnabled && !inventoryStale) { startAfterAdd = it },
                files = { capabilities ->
                    if (peerSource == null || peerSource.v1Only) LocalPendingSelectionNote(magnetCheck)
                    if (capabilities.fileChoices && magnet.isBlank() && add != null && destination != null && declaredFiles != null && declaredFiles.size >= 2)
                        AddFileChoice(declaredFiles, skippedFiles, fileChoiceOpen, snapshotSource = add, localStorage = addStorage, filterLocalFiles = true,
                            enabled = !busy && !inventoryStale && localAddAttemptSession?.attemptedTicket == null,
                            onExpanded = { fileChoiceOpen = it },
                            localOnlyNote = canReviewOnConnectedServer && onPrepareRemoteTorrent != null,
                            // This device stores every level.
                            priorityLevels = listOf(io.github.gamesbyian.chunks.rpc.ClientFilePriority.HIGH,
                                io.github.gamesbyian.chunks.rpc.ClientFilePriority.LOW).filter { it in capabilities.priorityLevels },
                            priorities = fileLevels.filterKeys { it !in skippedFiles },
                            onPriorityChange = { index, level ->
                                fileLevels = if (level == null) fileLevels - index else fileLevels + (index to level)
                            },
                            onSkippedChange = { skippedFiles = it; fileLevels = fileLevels - it })
                },
                artwork = UniversalAddToggle(automaticArtwork, sourceEnabled) { automaticArtwork = it },
                disclosures = addDisclosures,
                originalHandling = originalHandling?.takeIf {
                    magnet.isBlank() && add?.originalDocument != null && destination != null
                },
                onBack = onLeaveAdd,
                options = {
                    if (magnetCheck is MagnetDraftCheck.Valid) Text(
                        tr("local_engine_screen.seeding_your_device_seeding_rules_choose_a",
                            "Seeding: your device Seeding rules choose a policy when this magnet's metadata arrives (its trackers and " +
                            "private flag are known then); otherwise the local device default applies."),
                        style = MaterialTheme.typography.bodySmall)
                    val ruleChoiceEnabled = !busy && !inventoryStale && localAddAttemptSession?.attemptedTicket == null
                    if (magnetRuleOffered) AddSeedingRuleChoice(io.github.gamesbyian.chunks.seeding.LocalSeeding.ENVIRONMENT,
                        magnetSeedingRule, ruleChoiceEnabled) { magnetSeedingRule = it }
                    if (add != null && magnet.isBlank()) AddSeedingRuleChoice(
                        io.github.gamesbyian.chunks.seeding.LocalSeeding.ENVIRONMENT, seedingRule, ruleChoiceEnabled,
                        torrent = add.bytes) {
                        seedingRule = it
                    }
                    if (magnet.isNotEmpty() && destination != null) {
                        FinishInOrderAddChoice(
                            tr("common.finish_in_order_2", "Finish in Order"), detail = tr("local_engine_screen.episodes_or_numbered_files_once_the_file",
                                "Episodes or numbered files, once the file list arrives."),
                            checked = magnetFinishInOrder,
                            enabled = !busy && !inventoryStale && localAddAttemptSession?.attemptedTicket == null,
                            onChecked = { magnetFinishInOrder = it },
                            defaultOn = finishInOrderDefault,
                            onDefault = { on -> if (finishInOrderStore.setDefaultForNewAdds(on)) finishInOrderDefault = on }
                        )
                        Text(tr("local_engine_screen.magnets_first_discover_metadata_via_peers_trackers",
                            "Magnets first discover metadata via peers/trackers; Start after Add checks queue capacity when metadata " +
                            "arrives. If the queue is full, review Start in Transfers. Without peers, downloading cannot begin."),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (add != null && magnet.isBlank() && destination != null && add.preview.fileCount >= 2) {
                        FinishInOrderAddChoice(
                            tr("common.finish_in_order_2", "Finish in Order"), detail = tr("local_engine_screen.prioritises_the_first_episode_or_numbered_file",
                                "Prioritises the first episode or numbered file, then the next. Change it later in Files."),
                            checked = finishInOrderAfterAdd,
                            enabled = !busy && !inventoryStale && localAddAttemptSession?.attemptedTicket == null,
                            onChecked = { finishInOrderAfterAdd = it },
                            defaultOn = finishInOrderDefault,
                            onDefault = { on -> if (finishInOrderStore.setDefaultForNewAdds(on)) finishInOrderDefault = on }
                        )
                        FinishCategoryChoice(finishInOrderStore, orderCategory,
                            !busy && !inventoryStale && localAddAttemptSession?.attemptedTicket == null)
                        val orderLayout = addFiles
                        if (finishInOrderAfterAdd && fileLevels.isNotEmpty())
                            Text(tr("common.finish_in_order_will_not_be_set",
                                "Finish in Order will not be set up because you chose file priorities."),
                                style = MaterialTheme.typography.bodySmall)
                        else if (finishInOrderAfterAdd && orderLayout != null) AddFinishOrderChoice(orderLayout, skippedFiles,
                            arrangedOrder, !busy && !inventoryStale && localAddAttemptSession?.attemptedTicket == null,
                            twoBands = false, sequentialSupported = true) { arrangedOrder = it }
                    }
                    if (add != null && proposedAddDestination != null && magnet.isBlank()) {
                        androidx.compose.runtime.key(add.preview.identity, proposedAddDestination) {
                            PartialSuffixReview(partialSuffix, !busy, addRecovery != null) {
                                useRecovery = false
                                addRecovery = null
                                partialSuffix = it
                            }
                        }
                    }
                    if (add == null && magnetCheck is MagnetDraftCheck.Valid) MagnetDraftSummary(magnetCheck)
                    if (peerSource?.requiredV1 != null) peerReview()
                    if (add != null && magnet.isBlank()) {
                        add.preview.v2InfoHash?.let { v2 ->
                            // Both verified digests, never a v2 value presented as v1. Selection and
                            // copying follow this exact review through the shared clipboard owner.
                            val identityClipboard = rememberInformationClipboard(add, sensitive = true) { pending === add }
                            SelectableInformation(identityClipboard) {
                                Text(add.preview.infoHashV1?.let { hybridAddReviewText(it, v2) }
                                    ?: tr("local_engine_screen.bittorrent_v2_only_sha_256_local_add",
                                        "BitTorrent v2 only · SHA-256 {v2}. Local Add keeps the original document.",
                                        v2),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (add != null && destination != null && magnet.isBlank()) LocalAddReview(
                        add.preview, proposedAddDestination ?: destination, startAfterAdd = startAfterAdd,
                        storagePreflight = addStorage, seeding = seedingPreview)
                    if (add != null && add.preview.v2InfoHash == null && canReviewOnConnectedServer &&
                        onPrepareRemoteTorrent != null) {
                        ReviewedTorrentTargetChooser(
                            verifiedTorrentBytes = add.bytes,
                            localPlaceAvailable = destination != null,
                            enabled = !busy && !sourceReading && localAddAttemptSession?.attemptedTicket == null,
                            onPrepareRemoteReview = prepare@{ original ->
                                if (sourceRead.job != null || pending !== add) return@prepare
                                // The parent only enables this action for an authenticated,
                                // independently privacy-gated remote target.
                                if (onPrepareRemoteTorrent(original, add)) pending = null
                                else message = tr("local_engine_screen.the_current_add_review_changed_or_is",
                                    "The current Add review changed or is still in progress. Review again.")
                            }
                        )
                    }
                    LocalEngineAbout()
                },
                submit = when {
                    hasMagnetDraft -> UniversalAddAction(magnetUnavailable == null,
                        onSubmit = addMagnet, unavailableReason = magnetUnavailable)
                    add != null && magnet.isBlank() -> UniversalAddAction(canAddTorrent,
                        onSubmit = { addTorrent(null) }, unavailableReason = torrentUnavailable)
                    else -> UniversalAddAction(false, onSubmit = {}, unavailableReason = disabledReason)
                },
                status = {
                    localAddAttemptSession?.attemptedTicket?.let { ticket ->
                        val phase = localAddAttemptSession.coordinator.phase
                        // The same client-neutral receipt vocabulary is used by rTorrent.
                        // A local registration token is positive new-Add evidence; a matching
                        // hash seen after an uncertain write is not.
                        val display = UniversalAddDisplayProjector.from(
                            phase = phase,
                            clientLabel = tr("common.local", "Local"),
                            submitting = busy,
                            registrationFromThisSubmission = localAddAttemptSession.registrationFromThisSubmission
                        )
                        if (display != null) UniversalAddReceiptCard(
                            receipt = display,
                            needsAttention = display.stage in setOf(
                                io.github.gamesbyian.chunks.model.UniversalAddDisplayStage.UNCONFIRMED,
                                io.github.gamesbyian.chunks.model.UniversalAddDisplayStage.START_UNVERIFIED
                            )
                        )
                        if (phase == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.VERIFIED &&
                            onViewAddTransfer != null) {
                            UniversalAddContinuationAction(ChunksSemantics.ADD_VIEW_TRANSFER, tr("common.view_transfer", "View transfer")) {
                                onViewAddTransfer(ticket.intent.source.expectedInfoHash)
                            }
                        }
                        // The same read-only Check status as the protocol clients: one exact
                        // native list read of this ticket, never a second Add.
                        val localEnvironment = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL
                        if (!busy && phase.writeUnresolved) {
                            val checkingNow = localAttemptController.isChecking(localEnvironment)
                            OutlinedButton(onClick = {
                                localAttemptController.recheck(localAddAttemptSession.coordinator,
                                    LocalNativeAddObserver(localAddAttemptSession)) { readback ->
                                    if (readback == null) actions.noteProblem(
                                        tr("local_engine_screen.the_local_transfer_list_could_not_be",
                                            "The local transfer list could not be read. Nothing was sent; check again later."))
                                    else if (readback == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Readback.NOT_OBSERVED)
                                        actions.noteProblem(tr("local_engine_screen.local_does_not_list_this_transfer_yet",
                                            "Local does not list this transfer yet. Nothing was resent."))
                                }
                            }, enabled = !checkingNow,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .testTag(ChunksSemantics.ADD_CHECK_STATUS)) {
                                Text(if (checkingNow) tr("local_engine_screen.checking_local", "Checking Local…") else tr("common.check_status", "Check status"))
                            }
                        }
                        if (phase == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.VERIFIED ||
                            phase == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.SESSION_CONFIRMED ||
                            phase == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.JOB_CONFIRMED_START_UNVERIFIED) {
                            if (phase == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.JOB_CONFIRMED_START_UNVERIFIED)
                                Text(tr("local_engine_screen.acknowledging_does_not_confirm_payload_start_or",
                                    "Acknowledging does not confirm payload Start or repeat Add. Inspect the existing transfer before " +
                                    "starting it separately."),
                                    style = MaterialTheme.typography.bodySmall)
                            UniversalAddNextAction(phase, enabled = !busy && !originalAddDocument.deleting) {
                                val done = if (phase ==
                                    io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.JOB_CONFIRMED_START_UNVERIFIED)
                                    localAddAttemptSession.acknowledgeObservedJob()
                                else localAddAttemptSession.finishReviewedAttempt()
                                if (done) {
                                    pending = null
                                    magnet = ""
                                    addFolderDraft = ""
                                    currentAddPlaceId = null
                                    addExpanded = true
                                    message = if (phase ==
                                        io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.JOB_CONFIRMED_START_UNVERIFIED)
                                        tr("local_engine_screen.existing_local_job_acknowledged_with_start_unverified",
                                            "Existing local job acknowledged with Start unverified. No retry was sent; review a new " +
                                            "source explicitly.")
                                    else tr("local_engine_screen.previous_local_add_review_closed_choose_your",
                                        "Previous local Add review closed. Choose your next source explicitly.")
                                }
                            }
                        }
                    }
                    // Outcomes include successes ("Added and started…") as well as refusals,
                    // so present them as a neutral, politely announced status rather than
                    // colouring every result as an error. The wording carries the outcome.
                    message?.let { text ->
                        // Only an Add outcome whose exact hash is in the observed
                        // inventory can offer to show it; refusals never do.
                        val newHash = observedAdd?.takeIf { addedOutcome == text }?.let { it.identity.v2 ?: it.infoHash }
                        LocalOutcomeNotice(text,
                            needsAttention = problemOutcome == text,
                            actionLabel = if (newHash != null && onViewAddTransfer == null) tr("local_engine_screen.show_new_transfer",
                                "Show new transfer") else null,
                            onAction = {
                                if (newHash != null) {
                                    // View only: search for the exact hash and show all states.
                                    listSettings.query = newHash
                                    listSettings.chooseFilter(LocalQueueFilter.ALL)
                                    scope.launch { scrollTargets.transfersRequester.bringIntoView() }
                                }
                            })
                    }
                    if (pane == LocalPane.ADD && lastAddedMayCopyLater && lateCopyTargets.isNotEmpty())
                        observedAdd?.let { added ->
                            transfers.singleOrNull { it.infoHash == added.infoHash }?.let {
                                LateRouteAfterAdd(it, lateCopyTargets, enabled = !busy && !inventoryStale)
                            }
                        }
                    inventory.restoreNotice?.let {
                        SelectableMessage(it, color = MaterialTheme.colorScheme.error)
                        LocalReturnedMagnetRecovery(!inventoryStale && !busy) { engine, review ->
                            actions.mutate {
                                message = restoreReturnedMagnet(engine, review)
                            }
                        }
                    }
                    if (inventoryStale) {
                        SelectableMessage(tr("local_engine_screen.local_torrent_status_unavailable_showing_the_last",
                            "Local torrent status unavailable. Showing the last confirmed transfers. Start, Stop, Remove, file " +
                            "selection, new Adds and library publication are disabled until a fresh engine status read succeeds."),
                            color = MaterialTheme.colorScheme.error)
                    }

                    OriginalAddDocumentStatus(originalAddDocument, addAttemptScope ?: scope)
                }
            )
            repairReview?.let { prepared ->
                val (chosen, source) = prepared
                val hash = chosen.infoHash
                val observed = transfers.singleOrNull { it.infoHash == hash }
                val eligible = observed?.matchesTrackerRepair(chosen) == true && !inventoryStale && !busy &&
                    !repairSelectionBusy
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(tr("local_engine_screen.review_missing_tracker_repair", "Review missing-tracker repair"),
                            style = MaterialTheme.typography.titleMedium)
                        Text(tr("local_engine_screen.original_usable_tracker_s",
                            "Original: {previewName} · {trackerCount} usable tracker(s)",
                            source.preview.name, source.preview.trackerCount))
                        Text(source.preview.trackerHosts.joinToString(" · "))
                        Text(tr("local_engine_screen.matching_topics_folder",
                            "Matching topics · {encode}\nFolder · {savePath}",
                            source.preview.identity.encode(), chosen.savePath),
                            style = MaterialTheme.typography.bodySmall)
                        Text(tr("local_engine_screen.only_the_missing_tracker_list_in_this",
                            "Only the missing tracker list in this stopped local torrent will be restored, then saved to its existing " +
                            "resume record. No downloaded files, destination, file priorities, or running state are changed. Tracker " +
                            "addresses may contain private passkeys and can disclose your IP if you later Start. Repair never starts " +
                            "a torrent or makes an rTorrent request."),
                            style = MaterialTheme.typography.bodySmall)
                        if (!eligible) {
                            SelectableMessage(tr("local_engine_screen.the_local_queue_changed_became_stale_or",
                                "The local queue changed, became stale, or the transfer already has trackers or is running. The " +
                                "repair cannot proceed."),
                                color = MaterialTheme.colorScheme.error)
                        }
                        Row(Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    // One confirmed native operation. The engine repeats
                                    // all identity/stop/empty-tracker checks atomically.
                                    repairReview = null
                                    actions.mutate {
                                        try {
                                            val result = withContext(Dispatchers.IO) {
                                                LocalEngineHolder.current()
                                                    ?.repairMissingTrackers(chosen, source.bytes)
                                                    ?: LocalTrackerRepairOutcome.NOT_FOUND
                                            }
                                            message = when (result) {
                                                LocalTrackerRepairOutcome.VERIFIED ->
                                                    tr("local_engine_screen.missing_trackers_restored_and_verified_in_the",
                                                        "Missing trackers restored and verified in the saved local session. The " +
                                                        "torrent is still stopped; press Start separately when ready.")
                                                LocalTrackerRepairOutcome.REFUSED ->
                                                    tr("local_engine_screen.tracker_repair_refused_the_original_or_current",
                                                        "Tracker repair refused: the original or current stopped transfer did not " +
                                                        "satisfy the safety checks.")
                                                LocalTrackerRepairOutcome.NOT_FOUND ->
                                                    tr("local_engine_screen.that_torrent_is_no_longer_in_the",
                                                        "That torrent is no longer in the local device engine.")
                                                LocalTrackerRepairOutcome.UNCERTAIN -> {
                                                    inventory.markStale()
                                                    tr("local_engine_screen.tracker_repair_or_resume_persistence_was_not",
                                                        "Tracker repair or resume persistence was not verified. Refresh the local " +
                                                        "device list before making another change; do not blindly retry.")
                                                }
                                            }
                                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                                            throw cancel
                                        } catch (_: Exception) {
                                            inventory.markStale()
                                            actions.noteProblem(tr("local_engine_screen.tracker_repair_was_not_confirmed_check_a",
                                                "Tracker repair was not confirmed. Check a fresh local status before any other " +
                                                "change."))
                                        }
                                    }
                                },
                                enabled = eligible, modifier = Modifier.weight(1f)
                                    .heightIn(min = 48.dp)
                            ) { Text(tr("local_engine_screen.confirm_repair", "Confirm repair")) }
                            OutlinedButton(
                                onClick = { repairReview = null },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                            ) { Text(tr("common.cancel", "Cancel")) }
                        }
                    }
                }
            }

        reviews.restore?.let { draft ->
            val eligible = inventory.confirmed && !inventoryStale && !busy && !sourceReading &&
                pending == null && place != null &&
                draft.frozenHashes == transfers.map { it.infoHash } &&
                LocalMutationFence.revision.snapshot() == draft.frozenGeneration
            LocalSnapshotStoppedRestoreReview(
                draft = draft,
                selectedPlace = place?.title ?: tr("local_engine_screen.no_verified_local_download_location",
                    "No verified local download location"),
                eligible = eligible,
                onCancel = { if (reviews.restore === draft) reviews.clearRestore() },
                onConfirm = {
                    val selected = place
                    if (selected == null || !eligible || sourceRead.job != null || reviews.restore !== draft) {
                        actions.noteProblem(tr("local_engine_screen.the_destination_or_transfer_list_changed_reopen",
                            "The destination or transfer list changed. Reopen the snapshot."))
                    } else {
                        reviews.clearRestore()
                        actions.mutate {
                            val result = withContext(Dispatchers.IO) {
                                try {
                                    // Checking an interrupted restore must not
                                    // lazily create directories or write-probe
                                    // the destination. Only the explicit Add
                                    // journey may materialize a Place.
                                    val folder = (if (draft.recoveryOnly) {
                                        selected.root.takeIf { it.isDirectory &&
                                            !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                                    } else LocalDownloadPlaces.materialize(selected))
                                        ?: return@withContext SnapshotRestoreOnceV1.Outcome.REFUSED
                                    val targetIdentity = LocalSnapshotRestoreFingerprint.of(
                                        "chunks-local-v1:" + context.filesDir.canonicalPath)
                                    val placeIdentity = SnapshotRestoreOnceV1.placeFingerprint(folder.canonicalPath)
                                    val store = AndroidSnapshotRestoreJournalStore(context)
                                    val itemArchive = SnapshotRestoreOnceV1.itemArchiveFingerprint(
                                        draft.archiveFingerprint, draft.original.infoHashV1)
                                    val hashes = listOf(draft.original.infoHashV1)
                                    // A recovery check must NEVER create a
                                    // missing new REVIEW journal or re-enter Add.
                                    val journal = if (draft.recoveryOnly)
                                        SnapshotRestoreJournalV1.openExisting(
                                            store, itemArchive, targetIdentity, hashes)
                                    else SnapshotRestoreJournalV1.open(
                                        store, itemArchive, targetIdentity, hashes)
                                    val target = SnapshotRestoreOnceV1.localEngine(
                                        LocalEngineHolder.get(context))
                                    if (draft.recoveryOnly) SnapshotRestoreOnceV1.reconcilePending(
                                        journal, draft.original.infoHashV1, folder,
                                        placeIdentity, target)
                                    else SnapshotRestoreOnceV1.execute(
                                        journal = journal,
                                        reviewed = draft.original,
                                        chosenPlace = folder,
                                        verifiedPlaceFingerprint = placeIdentity,
                                        frozenHashes = draft.frozenHashes,
                                        userApproved = true,
                                        target = target
                                    )
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    SnapshotRestoreOnceV1.Outcome.JOURNAL_BLOCKED
                                }
                            }
                            message = if (draft.recoveryOnly) when (result) {
                                SnapshotRestoreOnceV1.Outcome.VERIFIED_PRESENT_STOPPED ->
                                    tr("local_engine_screen.the_previous_stopped_restore_is_confirmed_at",
                                        "The previous stopped restore is confirmed at the selected local destination. No Add, Start " +
                                        "or payload transfer occurred.")
                                SnapshotRestoreOnceV1.Outcome.JOURNAL_BLOCKED ->
                                    tr("local_engine_screen.no_matching_pending_restore_journal_was_found",
                                        "No matching pending restore journal was found for this snapshot and local destination. No " +
                                        "transfer was changed.")
                                SnapshotRestoreOnceV1.Outcome.REFUSED ->
                                    tr("local_engine_screen.that_local_folder_is_unavailable_choose_the",
                                        "That local folder is unavailable. Choose the previously reviewed destination before checking " +
                                        "again.")
                                else ->
                                    tr("local_engine_screen.the_previous_restore_remains_unconfirmed_the_transfer",
                                        "The previous restore remains unconfirmed. The transfer must be present, stopped and at the " +
                                        "reviewed destination. No Add or Start was repeated.")
                            } else when (result) {
                                SnapshotRestoreOnceV1.Outcome.VERIFIED_PRESENT_STOPPED ->
                                    tr("local_engine_screen.snapshot_definition_restored_on_this_device_confirmed",
                                        "Snapshot definition restored on this device, confirmed stopped. No downloaded data was " +
                                        "moved. Press Start separately.")
                                SnapshotRestoreOnceV1.Outcome.REFUSED ->
                                    tr("local_engine_screen.restore_refused_verify_the_current_local_download",
                                        "Restore refused: verify the current local download Place and original torrent before another " +
                                        "review.")
                                SnapshotRestoreOnceV1.Outcome.STALE_TARGET ->
                                    tr("local_engine_screen.local_inventory_changed_nothing_was_submitted_compare",
                                        "Local inventory changed. Nothing was submitted; compare again.")
                                SnapshotRestoreOnceV1.Outcome.JOURNAL_BLOCKED ->
                                    tr("local_engine_screen.restore_journal_is_already_pending_invalid_or",
                                        "Restore journal is already pending, invalid, or could not be durably committed. No new Add " +
                                        "was authorized. Review the existing transfer list; never blindly repeat an uncertain Add.")
                                SnapshotRestoreOnceV1.Outcome.UNCERTAIN ->
                                    tr("local_engine_screen.restore_add_may_have_reached_the_local",
                                        "Restore Add may have reached the local device engine, but independent stopped-state " +
                                        "confirmation failed. Check a fresh transfer list and journal status before any explicit " +
                                        "recovery action.")
                            }
                        }
                    }
                }
            )
        }

        reviews.batch?.let { draft ->
            val eligible = inventory.confirmed && !inventoryStale && !busy &&
                !sourceReading && sourceRead.job == null && pending == null &&
                place != null && draft.frozenHashes == transfers.map { it.infoHash } &&
                LocalMutationFence.revision.snapshot() == draft.frozenGeneration
            LocalSnapshotBatchStoppedRestoreReview(
                draft = draft,
                selectedPlace = place?.title ?: tr("local_engine_screen.no_verified_local_download_location",
                    "No verified local download location"),
                eligible = eligible,
                onCancel = {
                    if (reviews.batch === draft) reviews.clearBatch()
                },
                onConfirm = {
                    val selected = place
                    if (selected == null || !eligible ||
                        reviews.batch !== draft || sourceRead.job != null) {
                        actions.noteProblem(tr("local_engine_screen.the_local_destination_or_transfer_list_changed",
                            "The local destination or transfer list changed. Reopen the snapshot and review the batch again."))
                    } else {
                        reviews.clearBatch()
                        actions.mutate {
                            val result = withContext(Dispatchers.IO) {
                                try {
                                    val folder = LocalDownloadPlaces.materialize(selected)
                                        ?: return@withContext SnapshotLocalBatchRestoreV1.Result(
                                            draft.originals.size, 0, null,
                                            SnapshotRestoreOnceV1.Outcome.REFUSED)
                                    val targetIdentity = LocalSnapshotRestoreFingerprint.of(
                                        "chunks-local-v1:" + context.filesDir.canonicalPath)
                                    val placeIdentity = SnapshotRestoreOnceV1.placeFingerprint(folder.canonicalPath)
                                    val restoreJob = kotlinx.coroutines.currentCoroutineContext()[
                                        kotlinx.coroutines.Job]
                                    SnapshotLocalBatchRestoreV1.execute(
                                        reviewed = draft.originals,
                                        archiveFingerprint = draft.archiveFingerprint,
                                        targetFingerprint = targetIdentity,
                                        chosenPlace = folder,
                                        verifiedPlaceFingerprint = placeIdentity,
                                        frozenHashes = draft.frozenHashes,
                                        userApproved = true,
                                        store = AndroidSnapshotRestoreJournalStore(context),
                                        target = SnapshotRestoreOnceV1.localEngine(
                                            LocalEngineHolder.get(context)),
                                        mayContinue = { restoreJob?.isActive != false }
                                    )
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    SnapshotLocalBatchRestoreV1.Result(
                                        draft.originals.size, 0, null,
                                        SnapshotRestoreOnceV1.Outcome.JOURNAL_BLOCKED)
                                }
                            }
                            message = if (result.complete) {
                                tr("local_engine_screen.all_snapshot_definitions_were_verified_on_this",
                                    "All {verified} snapshot definitions were verified on this device at the selected folder, " +
                                    "stopped. No payload was moved. Press Start separately.",
                                    result.verified)
                            } else {
                                val why = when (result.stop) {
                                    SnapshotRestoreOnceV1.Outcome.REFUSED ->
                                        tr("local_engine_screen.the_selected_folder_or_source_was_refused",
                                            "the selected folder or source was refused")
                                    SnapshotRestoreOnceV1.Outcome.STALE_TARGET ->
                                        tr("local_engine_screen.the_local_inventory_changed", "the Local inventory changed")
                                    SnapshotRestoreOnceV1.Outcome.JOURNAL_BLOCKED ->
                                        tr("local_engine_screen.the_durable_restore_journal_blocked_another_add",
                                            "the durable restore journal blocked another Add")
                                    SnapshotRestoreOnceV1.Outcome.UNCERTAIN ->
                                        tr("local_engine_screen.the_last_add_could_not_be_independently",
                                            "the last Add could not be independently confirmed")
                                    else -> tr("local_engine_screen.the_next_restore_could_not_be_verified",
                                        "the next restore could not be verified")
                                }
                                val consequence = when (result.stop) {
                                    SnapshotRestoreOnceV1.Outcome.UNCERTAIN ->
                                        tr("local_engine_screen.the_last_add_may_have_reached_the",
                                            "The last Add may have reached the engine but is not confirmed. ")
                                    SnapshotRestoreOnceV1.Outcome.JOURNAL_BLOCKED ->
                                        tr("local_engine_screen.an_earlier_pending_add_may_need_read",
                                            "An earlier pending Add may need read-only recovery. ")
                                    else -> tr("local_engine_screen.the_blocked_item_was_not_submitted_by",
                                        "The blocked item was not submitted by this batch. ")
                                }
                                val blocked = result.stoppedAtInfoHash?.take(12)?.let {
                                    tr("local_engine_screen.affected_infohash", " Affected infohash: {value}.", it)
                                }.orEmpty()
                                tr("local_engine_screen.batch_stopped_of_verified_stopped_chunks_halted",
                                    "Batch stopped: {verified} of {total} verified stopped. Chunks halted because {why}.{blocked} " +
                                    "{consequence}No later Add was attempted. Refresh and review before taking another action.",
                                    result.verified, result.total, why, blocked, consequence)
                            }
                        }
                    }
                }
            )
        }

        reviews.batchRecovery?.let { draft ->
            val eligible = inventory.confirmed && !inventoryStale && !busy &&
                !sourceReading && pending == null && place != null &&
                draft.frozenHashes == transfers.map { it.infoHash } &&
                LocalMutationFence.revision.snapshot() == draft.frozenGeneration
            LocalSnapshotBatchRecoveryReview(
                draft = draft,
                selectedPlace = place?.title ?: tr("local_engine_screen.no_previously_reviewed_local_destination",
                    "No previously reviewed local destination"),
                eligible = eligible,
                onCancel = {
                    if (reviews.batchRecovery === draft) reviews.clearBatchRecovery()
                },
                onConfirm = {
                    val selected = place
                    if (!eligible || selected == null ||
                        sourceRead.job != null || reviews.batchRecovery !== draft) {
                        actions.noteProblem(tr("local_engine_screen.the_local_inventory_or_selected_destination_changed",
                            "The Local inventory or selected destination changed. Refresh the snapshot comparison before checking " +
                            "again."))
                    } else {
                        reviews.clearBatchRecovery()
                        scope.launch {
                            val read = sourceRead.begin()
                            try {
                                val report = withContext(Dispatchers.IO) {
                                    val folder = selected.root.takeIf {
                                        it.isDirectory &&
                                            !java.nio.file.Files.isSymbolicLink(it.toPath())
                                    }
                                    if (folder == null) {
                                        SnapshotLocalBatchRecoveryV1.Report(
                                            emptyList(),
                                            SnapshotLocalBatchRecoveryV1.Blocker.DESTINATION_UNAVAILABLE)
                                    } else {
                                        try {
                                            val targetIdentity = LocalSnapshotRestoreFingerprint.of(
                                                "chunks-local-v1:" + context.filesDir.canonicalPath)
                                            val placeIdentity = SnapshotRestoreOnceV1.placeFingerprint(folder.canonicalPath)
                                            SnapshotLocalBatchRecoveryV1.inspect(
                                                hashes = draft.hashes,
                                                archiveFingerprint = draft.archiveFingerprint,
                                                targetFingerprint = targetIdentity,
                                                chosenPlace = folder,
                                                verifiedPlaceFingerprint = placeIdentity,
                                                frozenTargetHashes = draft.frozenHashes,
                                                store = AndroidSnapshotRestoreJournalStore(context),
                                                target = SnapshotRestoreOnceV1.localEngine(
                                                    LocalEngineHolder.get(context)),
                                                mayContinue = { read.isActive }
                                            )
                                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                                            throw cancel
                                        } catch (_: Exception) {
                                            SnapshotLocalBatchRecoveryV1.Report(
                                                emptyList(),
                                                SnapshotLocalBatchRecoveryV1.Blocker.INVALID_REVIEW)
                                        }
                                    }
                                }
                                if (!sourceRead.current(read)) return@launch
                                message = if (!report.completed) {
                                    val explanation = when (report.blocker) {
                                        SnapshotLocalBatchRecoveryV1.Blocker.DESTINATION_UNAVAILABLE ->
                                            tr("local_engine_screen.the_original_local_folder_is_unavailable",
                                                "the original local folder is unavailable")
                                        SnapshotLocalBatchRecoveryV1.Blocker.TARGET_CHANGED ->
                                            tr("local_engine_screen.the_local_inventory_changed_during_the_check",
                                                "the Local inventory changed during the check")
                                        SnapshotLocalBatchRecoveryV1.Blocker.CANCELLED ->
                                            tr("local_engine_screen.the_check_was_interrupted", "the check was interrupted")
                                        else -> tr("local_engine_screen.the_saved_archive_or_review_identity_did",
                                            "the saved archive or review identity did not match")
                                    }
                                    tr("local_engine_screen.previous_restores_could_not_be_confirmed_because",
                                        "Previous restores could not be confirmed because {explanation}. Nothing was added or " +
                                        "retried. Refresh the snapshot comparison and check again.",
                                        explanation)
                                } else {
                                    val unresolvedHash = report.items.firstOrNull {
                                        it.state in setOf(
                                            SnapshotLocalBatchRecoveryV1.State.UNRESOLVED,
                                            SnapshotLocalBatchRecoveryV1.State.JOURNAL_UNAVAILABLE,
                                            SnapshotLocalBatchRecoveryV1.State.DIFFERENT_REVIEWED_PLACE)
                                    }?.infoHashV1?.take(12)
                                    tr("local_engine_screen.previous_stopped_restore_check_confirmed_at_this",
                                        "Previous stopped restore check: {verifiedCount} confirmed at this folder; {unresolvedCount} " +
                                        "unresolved or unavailable journals; {reviewOnlyCount} review-only records.{unresolvedHash} " +
                                        "No torrent Add, Start or Stop was sent. Unresolved attempts require separate review; none " +
                                        "was retried.",
                                        report.verifiedCount, report.unresolvedCount, report.reviewOnlyCount, (unresolvedHash?.let {
                                            tr("local_engine_screen.first_unresolved_infohash", " First unresolved infohash: {value}.", it)
                                        } ?: ""))
                                }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                if (sourceRead.current(read))
                                    actions.noteProblem(tr("local_engine_screen.the_previous_batch_check_could_not_complete",
                                        "The previous batch check could not complete. Nothing was added or retried."))
                            } finally {
                                sourceRead.finished(read)
                            }
                        }
                    }
                }
            )
        }

        } // Add presentation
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
    if (pane == LocalPane.ADD) UniversalAddFooter(addFooter.submit)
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
private class LocalTransferListSettings(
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
