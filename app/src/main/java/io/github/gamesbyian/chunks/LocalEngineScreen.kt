package io.github.gamesbyian.chunks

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
    var aliasRevision by remember { mutableStateOf(0) }
    val nameRegistry = remember(context) { CollectionNameRegistry(context) }
    var registeredNames by remember {
        mutableStateOf(nameRegistry.names(TransferCollectionStore.LOCAL_ENGINE_SCOPE))
    }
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
    var showLocalTools by rememberSaveable { mutableStateOf(false) }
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
    var snapshotRestoreDraft by remember { mutableStateOf<LocalSnapshotStoppedRestoreDraft?>(null) }
    var snapshotBatchDraft by remember { mutableStateOf<LocalSnapshotBatchStoppedRestoreDraft?>(null) }
    var snapshotBatchRecoveryDraft by remember {
        mutableStateOf<LocalSnapshotBatchRecoveryDraft?>(null)
    }
    var snapshotPreparationRevision by remember { mutableIntStateOf(0) }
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
    var message by remember { mutableStateOf<String?>(null) }
    // The latest outcome that needs attention (refused, uncertain, failed).
    // Tone is chosen where the outcome is known, never guessed from text.
    var problemOutcome by remember { mutableStateOf<String?>(null) }
    fun noteProblem(text: String) {
        message = text
        problemOutcome = text
    }
    var busy by remember { mutableStateOf(false) }
    val originalAddDocument = localAddAttemptSession?.originalDocument ?: remember { OriginalAddDocumentState() }
    // Parent-owned private source is available to all intake callbacks, including
    // the asynchronous picker. Keep it in RAM rather than Android SavedState.
    val magnetHolder = magnetDraftState ?: remember { mutableStateOf("") }
    var magnet by magnetHolder
    // One cancellable source-read owner, shared by picker, Android handoff and
    // HTTPS intake. Cancellation is read-only; it never consumes a queued URI.
    var sourceReadJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val sourceReading = sourceReadJob != null || externalSourceReading
    fun cancelSourceRead() {
        val obsolete = sourceReadJob
        sourceReadJob = null
        obsolete?.cancel()
    }
    suspend fun beginSourceRead(): kotlinx.coroutines.Job {
        val current = requireNotNull(kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job])
        sourceReadJob?.takeUnless { it === current }?.cancel()
        sourceReadJob = current
        return current
    }
    suspend fun reviewDocument(uri: Uri, shared: Boolean): Boolean? {
        val read = beginSourceRead()
        message = if (shared) tr("local_engine_screen.opening_shared_torrent_for_review_no_download",
            "Opening shared .torrent for review. No download has started.")
            else tr("local_engine_screen.opening_torrent_for_review_your_current_draft",
                "Opening .torrent for review. Your current draft is kept until validation finishes.")
        try {
            androidx.compose.runtime.snapshotFlow { busy }.first { !it }
            val reviewed = SharedTorrentDocument.readPickedLocal(context.contentResolver, uri)
            if (sourceReadJob !== read) return null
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
            if (sourceReadJob !== read) return null
            val error = if (shared)
                tr("local_engine_screen.the_shared_file_was_unavailable_invalid_or",
                    "The shared file was unavailable, invalid or not supported .torrent metadata. No torrent was added.")
            else tr("local_engine_screen.this_document_is_not_a_supported_torrent",
                "This document is not a supported .torrent file, was inaccessible or exceeds 10 MiB.")
            noteProblem(error + if (pending != null) tr("local_engine_screen.your_previous_torrent_remains_selected",
                " Your previous .torrent remains selected.") else "")
            return false
        } finally {
            if (sourceReadJob === read) sourceReadJob = null
        }
    }

    fun localTorrentAddWitness(stage: String) {
        if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            android.util.Log.i("ChunksLocalAdd", "CHUNKS_LOCAL_ADD_STAGE $stage")
        }
    }

    // The admission/observation gate is process-wide: navigating away and back
    // must not revive controls before a post-command native read succeeds.
    fun performLocalMutation(
        retainAddAfterNavigation: Boolean = false,
        onBlocked: (() -> Unit)? = null,
        operation: suspend () -> Unit
    ) {
        // Accepted Add keeps its retained scope. Other changes belong to this screen.
        val executionScope = if (retainAddAfterNavigation)
            UniversalAddExecutionScope.select(addAttemptScope, scope) else scope
        val adding = localAddAttemptSession?.takeIf { retainAddAfterNavigation }
        executionScope.launchMutation(
            admit = {
                if (busy || inventory.frame.stale || !LocalMutationFence.revision.beginMutation()) {
                    message = tr("local_engine_screen.a_prior_native_action_needs_a_fresh",
                        "A prior native action needs a fresh confirmed transfer list before another change.")
                    onBlocked?.invoke()
                    false
                } else true
            },
            settle = {
                LocalMutationFence.revision.settledMutation()
                inventory.markStale()
                adding?.attention = problemOutcome != null && problemOutcome == message
                adding?.working = false
                busy = false
            }
        ) {
            // A new native mutation invalidates cross-command growth attribution.
            inventory.invalidateForMutation()
            busy = true
            adding?.working = true
            adding?.attention = false
            operation()
        }
    }
    val localAttemptController = addAttemptController ?: remember(addAttemptScope, scope) {
        UniversalAddAttemptController { UniversalAddExecutionScope.select(addAttemptScope, scope) }
    }
    val addKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    fun selectTextSource(value: String) {
        cancelSourceRead()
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
    var clipboardPrefillOn by remember { mutableStateOf<Boolean?>(null) }
    var clipboardPrefillSaving by remember { mutableStateOf(false) }
    var clipboardPrefillError by remember { mutableStateOf<String?>(null) }
    var clipboardFilled by remember { mutableStateOf<String?>(null) }
    var linkFetching by remember { mutableStateOf(false) }
    val offeredClips = remember { HashSet<String>() }
    LaunchedEffect(Unit) {
        clipboardPrefillOn = withContext(Dispatchers.IO) { ClipboardMagnetPrefill.enabled(context) }
    }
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
    var dht by remember { mutableStateOf(LocalEngineHolder.dhtPreferred(context)) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        DevicePreferences.revision.collect { dht = withContext(Dispatchers.IO) { LocalEngineHolder.dhtPreferred(context) } }
    }
    var dhtSaving by remember { mutableStateOf(false) }
    var dhtError by remember { mutableStateOf<String?>(null) }
    // Both the preferences switch and a trackerless-magnet shortcut use this
    // same readback-gated transaction. Never flip the UI state optimistically.
    fun requestDhtSetting(wanted: Boolean) {
        if (dhtSaving) return
        dhtSaving = true
        dhtError = null
        scope.launch {
            if (wanted && withContext(Dispatchers.IO) { LocalEngineHolder.peerProxySaved(context) }) {
                dhtError = tr("local_engine_screen.dht_stays_off_while_a_peer_proxy",
                    "DHT stays off while a peer proxy is set, because DHT cannot go through the proxy. Stop using the proxy first.")
                dhtSaving = false
                return@launch
            }
            val confirmed = withContext(Dispatchers.IO) {
                try { LocalEngineHolder.setDhtPreferred(context, wanted) }
                catch (_: Exception) { false }
            }
            dht = LocalEngineHolder.dhtPreferred(context)
            dhtError = if (confirmed) null else
                tr("local_engine_screen.dht_setting_could_not_be_confirmed_the",
                    "DHT setting could not be confirmed. The live network state may be uncertain; do not assume discovery is enabled " +
                    "or disabled until you check again.")
            dhtSaving = false
        }
    }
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
                noteProblem(tr("local_engine_screen.this_torrent_exists_on_the_local_device",
                    "This torrent exists on the local device at the reviewed location, but its Add origin is uncertain. No retry " +
                    "occurred."))
            io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.JOB_CONFIRMED_START_UNVERIFIED ->
                noteProblem(if (ticket.intent.source.proposedHybrid != null)
                    tr("local_engine_screen.the_magnet_is_registered_at_the_reviewed",
                        "The magnet is registered at the reviewed location. Full metadata and payload status are not yet confirmed. " +
                        "No retry occurred.")
                else tr("local_engine_screen.the_local_job_exists_at_the_reviewed",
                    "The local job exists at the reviewed location, but the requested payload Start is unverified. No retry occurred."))
            io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.OBSERVED_UNCERTAIN ->
                noteProblem(tr("local_engine_screen.a_matching_local_torrent_was_observed_but",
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
    // This is invoked *only* inside performLocalMutation after the existing
    // local mutation gate has been acquired, before any IO/native call.
    // Null sessions are used only by standalone UI test harnesses until the
    // app owner injects its one process-only local coordinator.
    // performLocalMutation already acquired the process-wide native gate; the
    // shared UniversalAddSubmission.admitAndRun step makes the same pure
    // admission decision as for every client, from Local's own evidence.
    fun localAddCapabilities() = io.github.gamesbyian.chunks.model.EnvironmentCapabilities.local()
    fun localAddAvailability(inventoryReadyAtClick: Boolean) = if (inventoryReadyAtClick)
        io.github.gamesbyian.chunks.model.EnvironmentAvailability.LIVE
        else io.github.gamesbyian.chunks.model.EnvironmentAvailability.STALE
    fun noteLocalAdmissionRefused(decision: io.github.gamesbyian.chunks.model.UniversalAddAdmission.Decision) =
        noteProblem(tr("local_engine_screen.this_local_add_cannot_be_authorized",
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
                    noteProblem(tr("local_engine_screen.this_torrent_has_a_different_infohash_the",
                        "This .torrent has a different infohash. The existing local transfer was untouched."))
                } else if (reviewed.preview.trackerCount < 1) {
                    noteProblem(tr("local_engine_screen.that_torrent_contains_no_usable_tracker_announce",
                        "That .torrent contains no usable tracker announce endpoints. Nothing changed."))
                } else {
                    repairReview = selectedRepair to reviewed
                    message = tr("local_engine_screen.original_identity_verified_review_the_tracker_repair",
                        "Original identity verified. Review the tracker repair below before confirming.")
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                noteProblem(tr("local_engine_screen.this_torrent_was_unavailable_invalid_or_unsupported",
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
                if (sourceReadJob != null) return@addMagnet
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
                    noteProblem(tr("local_engine_screen.that_display_name_contains_unsupported_characters_or",
                        "That display name contains unsupported characters or exceeds 160 characters. Nothing was added."))
                    return@addMagnet
                }
                if (LocalUniversalAddAdapter.alreadyPresentInFreshInventory(
                        checkedMagnet.infoHash, transfers, inventory.confirmed && !inventoryStale)) {
                    noteProblem(tr("local_engine_screen.this_exact_torrent_already_exists_on_this",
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
                performLocalMutation(retainAddAfterNavigation = true) localMagnet@{
                    val selected = selectedPlace ?: run {
                        noteProblem(tr("local_engine_screen.choose_a_verified_local_download_location_before",
                            "Choose a verified local download location before Add. Nothing was sent."))
                        return@localMagnet
                    }
                    val session = localAddAttemptSession
                    val frozenIntent = if (session == null) null else try {
                        LocalUniversalAddAdapter.magnetIntent(checkedMagnet, selected,
                            selectedDraft, autoStart, allowArtwork)
                    } catch (_: IllegalArgumentException) {
                        noteProblem(tr("local_engine_screen.this_local_add_source_or_subfolder_is",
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
                                    noteProblem(tr("local_engine_screen.another_local_add_is_still_settling_nothing",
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
                                    noteProblem(if (run.writeMayHaveHappened)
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
                                    noteProblem(tr("local_engine_screen.magnet_admitted_but_android_did_not_start",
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
                        noteProblem(tr("local_engine_screen.magnet_add_may_have_reached_the_native",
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
                    noteProblem(tr("local_engine_screen.that_display_name_contains_unsupported_characters_or",
                        "That display name contains unsupported characters or exceeds 160 characters. Nothing was added."))
                    return@confirm
                }
                if (LocalUniversalAddAdapter.alreadyPresentInFreshInventory(
                        add.preview.identity.legacyLocator(), transfers, inventory.confirmed && !inventoryStale)) {
                    localTorrentAddWitness("duplicate")
                    noteProblem(if (add.preview.v2InfoHash != null)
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
                    noteProblem(tr("local_engine_screen.review_the_partial_files_again_the_torrent",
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
                    noteProblem(tr("local_engine_screen.choose_at_least_one_file_to_download",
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
                performLocalMutation(retainAddAfterNavigation = true,
                    onBlocked = { localTorrentAddWitness("mutation-blocked") }) localDocument@{
                    localTorrentAddWitness("operation-started")
                    val selected = selectedPlace ?: run {
                        localTorrentAddWitness("place-missing")
                        noteProblem(tr("local_engine_screen.choose_a_verified_local_download_location_before",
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
                        noteProblem(tr("local_engine_screen.this_torrent_source_or_subfolder_is_invalid",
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
                                    noteProblem(tr("local_engine_screen.another_local_add_is_still_settling_nothing",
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
                                    noteProblem(if (run.writeMayHaveHappened)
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
                        noteProblem(tr("local_engine_screen.torrent_add_may_have_reached_the_native",
                            "Torrent Add may have reached the native engine. Check the next fresh exact transfer list; no retry " +
                            "occurred."))
                    }
                }
            }
            val hasMagnetDraft = magnet.isNotEmpty() && !isLink && !isBrowserPeerInput(magnet)
            // Expose the actual admission prerequisite, not raw source, path or engine detail.
            val magnetUnavailable = LocalAddAvailability.magnetUnavailableReason(
                busy = busy, sourceReading = sourceReading, inventoryReady = addInventoryReady,
                settingsSaving = dhtSaving || placeSaving, hasVerifiedPlace = proposedAddDestination != null,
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
                    LocalPeerMetadataReview(peerSource, sourceEnabled && !sourceReading && !dhtSaving, dht,
                        begin = {
                            initialTorrentUri?.let(onTorrentConsumed)
                            beginSourceRead()
                        },
                        finish = { read -> if (sourceReadJob === read) sourceReadJob = null }
                    ) { read, reviewed ->
                        if (sourceReadJob === read && magnet == candidate && !busy &&
                            localAddAttemptSession?.attemptedTicket == null) {
                            if (reviewed == null) noteProblem(tr("local_engine_screen.no_complete_public_definition_could_be_verified",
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
                            if (busy || (pending !== add && sourceReadJob == null)) return@cancel
                            cancelSourceRead()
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
                                sourceReadJob == null && !linkFetching && localAddAttemptSession?.attemptedTicket == null) {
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
                                val read = beginSourceRead()
                                try {
                                    androidx.compose.runtime.snapshotFlow { busy }.first { !it }
                                    val result = withContext(Dispatchers.IO) {
                                        LocalTorrentLink.fetchForDraft(link, fetchTorrentDocument)
                                    }
                                    if (sourceReadJob !== read || link != LocalTorrentLink.forDraft(magnet)) return@launch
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
                                        is TorrentLinkResult.Refused -> noteProblem(result.message)
                                    }
                                } finally {
                                    if (sourceReadJob === read) sourceReadJob = null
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
                                    sourceReadJob == null && !linkFetching &&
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
                        dhtEnabled = dht,
                        applying = dhtSaving,
                        blocked = busy || inventoryStale,
                        onEnable = {
                            if (onOpenOptions != null) {
                                localOptionsSearch = "dht"
                                onOpenOptions()
                            } else requestDhtSetting(true)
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
                                sourceReadJob == null && magnet.isBlank() && localAddAttemptSession.attemptedTicket == null &&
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
                                } else noteProblem(tr("local_engine_screen.that_download_location_could_not_be_saved",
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
                                } else noteProblem(tr("local_engine_screen.the_saved_download_location_could_not_be",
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
                                if (sourceReadJob != null || pending !== add) return@prepare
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
                                    if (readback == null) noteProblem(
                                        tr("local_engine_screen.the_local_transfer_list_could_not_be",
                                            "The local transfer list could not be read. Nothing was sent; check again later."))
                                    else if (readback == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Readback.NOT_OBSERVED)
                                        noteProblem(tr("local_engine_screen.local_does_not_list_this_transfer_yet",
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
                            performLocalMutation {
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
                                    performLocalMutation {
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
                                            noteProblem(tr("local_engine_screen.tracker_repair_was_not_confirmed_check_a",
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

        snapshotRestoreDraft?.let { draft ->
            val eligible = inventory.confirmed && !inventoryStale && !busy && !sourceReading &&
                pending == null && place != null &&
                draft.frozenHashes == transfers.map { it.infoHash } &&
                LocalMutationFence.revision.snapshot() == draft.frozenGeneration
            LocalSnapshotStoppedRestoreReview(
                draft = draft,
                selectedPlace = place?.title ?: tr("local_engine_screen.no_verified_local_download_location",
                    "No verified local download location"),
                eligible = eligible,
                onCancel = { if (snapshotRestoreDraft === draft) snapshotRestoreDraft = null },
                onConfirm = {
                    val selected = place
                    if (selected == null || !eligible || sourceReadJob != null || snapshotRestoreDraft !== draft) {
                        noteProblem(tr("local_engine_screen.the_destination_or_transfer_list_changed_reopen",
                            "The destination or transfer list changed. Reopen the snapshot."))
                    } else {
                        snapshotRestoreDraft = null
                        performLocalMutation {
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

        snapshotBatchDraft?.let { draft ->
            val eligible = inventory.confirmed && !inventoryStale && !busy &&
                !sourceReading && sourceReadJob == null && pending == null &&
                place != null && draft.frozenHashes == transfers.map { it.infoHash } &&
                LocalMutationFence.revision.snapshot() == draft.frozenGeneration
            LocalSnapshotBatchStoppedRestoreReview(
                draft = draft,
                selectedPlace = place?.title ?: tr("local_engine_screen.no_verified_local_download_location",
                    "No verified local download location"),
                eligible = eligible,
                onCancel = {
                    if (snapshotBatchDraft === draft) snapshotBatchDraft = null
                },
                onConfirm = {
                    val selected = place
                    if (selected == null || !eligible ||
                        snapshotBatchDraft !== draft || sourceReadJob != null) {
                        noteProblem(tr("local_engine_screen.the_local_destination_or_transfer_list_changed",
                            "The local destination or transfer list changed. Reopen the snapshot and review the batch again."))
                    } else {
                        snapshotBatchDraft = null
                        performLocalMutation {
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

        snapshotBatchRecoveryDraft?.let { draft ->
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
                    if (snapshotBatchRecoveryDraft === draft)
                        snapshotBatchRecoveryDraft = null
                },
                onConfirm = {
                    val selected = place
                    if (!eligible || selected == null ||
                        sourceReadJob != null || snapshotBatchRecoveryDraft !== draft) {
                        noteProblem(tr("local_engine_screen.the_local_inventory_or_selected_destination_changed",
                            "The Local inventory or selected destination changed. Refresh the snapshot comparison before checking " +
                            "again."))
                    } else {
                        snapshotBatchRecoveryDraft = null
                        scope.launch {
                            val read = beginSourceRead()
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
                                if (sourceReadJob !== read) return@launch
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
                                if (sourceReadJob === read)
                                    noteProblem(tr("local_engine_screen.the_previous_batch_check_could_not_complete",
                                        "The previous batch check could not complete. Nothing was added or retried."))
                            } finally {
                                if (sourceReadJob === read) sourceReadJob = null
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
                    performLocalMutation {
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
                performLocalMutation {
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
                performLocalMutation {
                    val results = withContext(Dispatchers.IO) {
                        val engine = LocalEngineHolder.get(context)
                        if (start && !LocalEngineHolder.verifySpeedForStart(context, engine)) return@withContext null
                        engine.runReviewedBatch(reviewed, ids, start)
                    }
                    if (results == null) {
                        noteProblem(tr("common.the_local_speed_limits_could_not_be",
                            "The Local speed limits could not be verified. Review Speed limits before starting."))
                        return@performLocalMutation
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
            LocalTransferCard(transfer, busy || inventoryStale, dhtEnabled = dht,
                requestTrackers = { inventory.RequestTrackers(transfer) },
                definitionReview = {
                    if (!busy && !inventoryStale && LocalDefinitionBinding.eligible(transfer)) {
                        LocalDefinitionBindingPanel(transfer) { review ->
                            performLocalMutation {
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
                    performLocalMutation {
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
                                noteProblem(tr("common.the_local_speed_limits_could_not_be",
                                    "The Local speed limits could not be verified. Review Speed limits before starting."))
                                return@performLocalMutation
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
                            noteProblem(tr("local_engine_screen.start_stop_was_not_confirmed_wait_for",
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
                    performLocalMutation {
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
                            noteProblem(tr("local_engine_screen.file_selection_or_readback_failed_wait_for",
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
                    performLocalMutation {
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
                            noteProblem(tr("local_engine_screen.episode_priority_change_is_uncertain_refresh_first",
                                "Episode-priority change is uncertain. Refresh first."))
                        }
                    }
                },
                onFilePriority = { reviewed, newPriority ->
                    performLocalMutation {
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
                            noteProblem(tr("local_engine_screen.file_priority_outcome_is_uncertain_refresh_before",
                                "File priority outcome is uncertain. Refresh before another change."))
                        }
                    }
                },
                onBatchFileWanted = { reviewed, want ->
                    performLocalMutation {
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
                            noteProblem(tr("local_engine_screen.native_batch_file_selection_was_not_confirmed",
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
                    performLocalMutation {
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
                    performLocalMutation {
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
                            noteProblem(tr("local_engine_screen.session_removal_was_not_confirmed_wait_for",
                                "Session removal was not confirmed. Wait for fresh status before trying again. Downloaded files were " +
                                "not requested for deletion."))
                        }
                    }
                })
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
        // App-wide settings live behind a real Options destination.
        optionsCategory?.let { OptionsCategoryTitle(it, Modifier.padding(top = 12.dp)
            .bringIntoViewRequester(scrollTargets.optionsRequester)) }
        if (optionsCategory != null) OutlinedButton(onClick = optionsNavigation::returnToIndex,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("local_engine_screen.all_options", "All options")) }
        ClearableTransferSearchField(value = localOptionsSearch, onValueChange = { localOptionsSearch = it },
            // The Options root names itself once (MainActivity's section pane title);
            // a second "Options" pane here made TalkBack/tests see two panes.
            label = tr("local_engine_screen.search_options", "Search options"), modifier = Modifier.bringIntoViewRequester(scrollTargets.optionsRequester))
        optionsLaunchError?.let {
            SelectableMessage(it, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
        }
        val (matchingCategories, matchingShortcuts) = remember(localOptionsSearch) {
            if (localOptionsSearch.isBlank()) OptionsCategory.entries to emptyList()
            else {
                val query = LocalSearchQuery(localOptionsSearch, LocalSearchQuery.Domain.OPTIONS)
                OptionsCategory.entries.filter { it.matches(query) } to LocalOptionsShortcut.search(localOptionsSearch, query)
            }
        }
        if (optionsNavigation.showsIndex()) {
            matchingCategories.forEach { category ->
                OptionsCategoryCard(category) {
                    when (category) {
                        OptionsCategory.CONNECTIONS -> onConnections?.invoke()
                        OptionsCategory.ARTWORK -> onMediaSettings?.invoke()
                        else -> optionsNavigation.openCategory(category)
                    }
                }
            }
        }
        val privacyControlsHosted = io.github.gamesbyian.chunks.privacy.LocalPrivacyControls.current != null
        if (localOptionsSearch.isNotBlank()) {
            // Only entries whose screen or panel exists here; a result never changes a value.
            val results = matchingShortcuts.filter {
                when (it.shortcut) {
                    LocalOptionsShortcut.SEEDING_RULES -> onSeedingRules != null
                    LocalOptionsShortcut.MEDIA -> onMediaSettings != null
                    LocalOptionsShortcut.CREATE_TORRENT -> onCreateTorrent != null
                    LocalOptionsShortcut.ZIP_REVIEW -> onZipReview != null
                    LocalOptionsShortcut.DISCOVER -> onDiscover != null
                    LocalOptionsShortcut.WATCHED_FOLDER -> onReviewFolderTorrent != null
                    LocalOptionsShortcut.PRIVACY, LocalOptionsShortcut.DOWNLOAD_EXPORT_RECEIPTS -> privacyControlsHosted
                    LocalOptionsShortcut.CONNECTIONS, LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS -> onConnections != null
                    LocalOptionsShortcut.SERVER_PLACES -> onRemotePlaces != null
                    LocalOptionsShortcut.SERVER_ORGANIZE -> onRemoteOrganize != null
                    LocalOptionsShortcut.SERVER_NAMES -> onRemoteNames != null
                    LocalOptionsShortcut.SERVER_BACKUP -> onRemoteSnapshot != null
                    else -> true
                }
            }
            val clientMatch = results.any { it.shortcut == LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS }
            val savedSettingsResults = if (onSavedClientSettings == null) emptyList() else savedClientSettings
                .filter { it.matches(localOptionsSearch, clientMatch) }
            if (results.isEmpty() && savedSettingsResults.isEmpty() && matchingCategories.isEmpty())
                Text(tr("local_engine_screen.no_matching_option_clear_search_to_see",
                    "No matching option. Clear search to see all settings and tools."),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
            LocalOptionsShortcutResults(results) { shortcut ->
                val external = shortcut in setOf(LocalOptionsShortcut.CONNECTIONS, LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS,
                    LocalOptionsShortcut.SEEDING_RULES, LocalOptionsShortcut.MEDIA,
                    LocalOptionsShortcut.CREATE_TORRENT, LocalOptionsShortcut.ZIP_REVIEW,
                    LocalOptionsShortcut.DISCOVER,
                    LocalOptionsShortcut.DOWNLOAD_LOCATION, LocalOptionsShortcut.FINISH_IN_ORDER, LocalOptionsShortcut.SERVER_PLACES,
                    LocalOptionsShortcut.SERVER_ORGANIZE, LocalOptionsShortcut.SERVER_NAMES,
                    LocalOptionsShortcut.SERVER_BACKUP)
                if (!external || shortcut in setOf(LocalOptionsShortcut.SEEDING_RULES,
                        LocalOptionsShortcut.CREATE_TORRENT, LocalOptionsShortcut.ZIP_REVIEW, LocalOptionsShortcut.DISCOVER))
                    optionsNavigation.openCategory(shortcut.category,
                        resetScroll = shortcut != LocalOptionsShortcut.COLLECTION_NAMES)
                when (shortcut) {
                    LocalOptionsShortcut.SEEDING_RULES -> onSeedingRules?.invoke()
                    LocalOptionsShortcut.MEDIA -> onMediaSettings?.invoke()
                    LocalOptionsShortcut.CONNECTIONS -> onConnections?.invoke()
                    LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS -> {
                        requestedClientSetting.value = ClientSettings.destination(localOptionsSearch)
                        (onRemoteClientSettings ?: onConnections)?.invoke()
                    }
                    LocalOptionsShortcut.SERVER_PLACES -> onRemotePlaces?.invoke()
                    LocalOptionsShortcut.SERVER_ORGANIZE -> onRemoteOrganize?.invoke()
                    LocalOptionsShortcut.SERVER_NAMES -> onRemoteNames?.invoke()
                    LocalOptionsShortcut.TRANSFER_NAMES, LocalOptionsShortcut.APP_THEME, LocalOptionsShortcut.LANGUAGE, LocalOptionsShortcut.CLIENT_COLOURS,
                    LocalOptionsShortcut.TRANSFER_CARDS, LocalOptionsShortcut.NAVIGATION_FOOTER, LocalOptionsShortcut.INTERFACE_COLOURS -> Unit // Opens Appearance, where they live.
                    LocalOptionsShortcut.SERVER_BACKUP -> onRemoteSnapshot?.invoke()
                    LocalOptionsShortcut.CREATE_TORRENT -> onCreateTorrent?.invoke()
                    LocalOptionsShortcut.ZIP_REVIEW -> onZipReview?.invoke()
                    LocalOptionsShortcut.DISCOVER -> onDiscover?.invoke()
                    LocalOptionsShortcut.WATCHED_FOLDER -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.watchedFolderRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.STORAGE_AND_DATA -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.storageLimitsRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.TRANSFER_CONDITIONS -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.transferConditionsRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.DHT -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.dhtRequester.bringIntoView() }
                    LocalOptionsShortcut.CLIPBOARD_PREFILL -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }; scrollTargets.clipboardRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.PEER_EXCHANGE -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.exchangeRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.PEER_TRANSPORTS -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.transportRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.WEB_SEED_LIMIT -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.webSeedRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.TRACKER_POLICY -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }; scrollTargets.trackerRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.PEER_LISTEN_PORT -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.listenPortRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.PEER_BLOCKLIST, LocalOptionsShortcut.PEER_PROXY, LocalOptionsShortcut.VPN_REQUIRED,
                    LocalOptionsShortcut.ANONYMOUS_MODE, LocalOptionsShortcut.DOWNLOAD_SIGNINS -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }; scrollTargets.blocklistRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.DOWNLOAD_LOCATION, LocalOptionsShortcut.FINISH_IN_ORDER -> {
                        // These controls still live with the existing Add workflow.
                        // Navigating cannot authorize or submit a transfer.
                        if (onOpenAdd != null) onOpenAdd.invoke()
                        else { addExpanded = true; addNavigationRevision++ }
                    }
                    LocalOptionsShortcut.AUTOMATION -> Unit
                    LocalOptionsShortcut.QUEUE_ACTIVITY -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.queueRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.SPEED_LIMITS, LocalOptionsShortcut.CONNECTION_PRESET ->
                        scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.speedRequester.bringIntoView() }
                    LocalOptionsShortcut.PRIVACY -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.privacyRequester.bringIntoView() }
                    LocalOptionsShortcut.REMOTE_INVENTORY_REFRESH -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.remoteInventoryRefreshRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.COMMAND_HISTORY -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.actionHistoryRequester.bringIntoView() }
                    LocalOptionsShortcut.SNAPSHOT_RESTORE -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.restoreRequester.bringIntoView() }
                    LocalOptionsShortcut.DEVICE_PREFERENCES -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.devicePreferencesRequester.bringIntoView() }
                    LocalOptionsShortcut.EXPORTS -> { showLocalTools = true; scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.exportsRequester.bringIntoView() } }
                    LocalOptionsShortcut.COLLECTION_NAMES -> {
                        focusManager.clearFocus()
                        optionsNavigation.requestCollectionNames()
                    }
                    LocalOptionsShortcut.AUTOMATIC_ARCHIVES -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.archiveRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.SWARM_COMPARISON -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.swarmRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.DOWNLOAD_EXPORT_RECEIPTS -> scope.launch {
                        androidx.compose.runtime.withFrameNanos { }
                        scrollTargets.downloadReceiptsRequester.bringIntoView()
                    }
                    LocalOptionsShortcut.ORIGINAL_TORRENT_FILES -> scope.launch { androidx.compose.runtime.withFrameNanos { }; scrollTargets.originalFilesRequester.bringIntoView() }
                }
            }
            if (onSavedClientSettings != null) SavedClientSettingsResults(savedSettingsResults) { profileId ->
                requestedClientSetting.value = ClientSettings.destination(localOptionsSearch)
                onSavedClientSettings(profileId)
            }
        }
        // Search is a filtered destination view: unrelated settings and their
        // duplicate headings must not remain below matching shortcut cards.
        // Clearing search restores the existing controls without saving new state.
        // Keep long-lived, process-memory-only review state (notably snapshot
        // comparisons) composed while filtering. Only the presentation and
        // accessibility tree are hidden; searching never destroys a draft.
        Column(
            modifier = Modifier.fillMaxWidth().then(if (localOptionsSearch.isBlank() && optionsCategory != null) Modifier
                else Modifier.height(0.dp).clipToBounds().focusProperties { canFocus = false }
                    .clearAndSetSemantics { })
        ) {
        OptionsSettingsGroup(optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()) {
        if (optionsCategory == OptionsCategory.DOWNLOADS)
SettingsCard {
            LocalArchiveOptions(Modifier.bringIntoViewRequester(scrollTargets.archiveRequester),
                reviewVisible = { localOptionsSearch.isBlank() })
}
        if (remoteEnvironmentLabel != null && onRemotePlaces != null &&
            onRemoteOrganize != null && onRemoteNames != null && onRemoteSnapshot != null) {
            // The local Options route is independently privacy-gated from
            // remote profiles. Do not speak the server host/username here.
SettingsCard {
            Text(tr("local_engine_screen.connected_remote_client_tools", "Connected remote client tools"), style = MaterialTheme.typography.titleMedium)
            Text(tr("local_engine_screen.these_tools_operate_only_on_the_currently",
                "These tools operate only on the currently authenticated remote client. Opening a tool does not submit an Add or " +
                "change any torrent."),
                style = MaterialTheme.typography.bodySmall)
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = onRemotePlaces,
                    modifier = place) {
                    GlyphLabel(R.drawable.chunks_glyph_folder, tr("common.remote_folders_destinations", "Remote folders & destinations"))
                }
                OutlinedButton(onClick = onRemoteOrganize,
                    modifier = place) {
                    GlyphLabel(R.drawable.chunks_glyph_collection, tr("common.remote_collections", "Remote collections"))
                }
            }
}
        }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.APPEARANCE && localOptionsSearch.isBlank()) {
        if (remoteEnvironmentLabel != null && onRemoteNames != null) {
            OutlinedButton(onClick = onRemoteNames,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                GlyphLabel(R.drawable.chunks_glyph_rename, tr("common.remote_transfer_names", "Remote transfer names"))
            }
        }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.ABOUT && localOptionsSearch.isBlank()) {
        if (remoteEnvironmentLabel != null && onRemoteSnapshot != null) {
            OutlinedButton(onClick = onRemoteSnapshot,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                GlyphLabel(R.drawable.chunks_glyph_save, tr("common.remote_inventory_backup", "Remote inventory backup"))
            }
        }
        } // server tools remain scoped to the authenticated account
        OptionsSettingsGroup(optionsCategory == OptionsCategory.SEEDING && localOptionsSearch.isBlank()) {
        if (onSeedingRules != null) OutlinedButton(onClick = onSeedingRules,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).bringIntoViewRequester(toolReturnTargets.seedingReturnIntoView).focusRequester(toolReturnTargets.seedingFocus)) {
            GlyphLabel(R.drawable.chunks_glyph_speed, tr("common.seeding_rules", "Seeding rules…"))
        }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.PRIVACY && localOptionsSearch.isBlank()) {
        io.github.gamesbyian.chunks.privacy.LocalPrivacyControls.current?.let { controls ->
            Column(Modifier.fillMaxWidth().bringIntoViewRequester(scrollTargets.privacyRequester), verticalArrangement = Arrangement.spacedBy(12.dp)) { controls() }
        }
SettingsCard {
        RemoteInventoryRefreshOptions(Modifier.bringIntoViewRequester(scrollTargets.remoteInventoryRefreshRequester))
}
SettingsCard {
        TransferActionHistoryOptions(Modifier.bringIntoViewRequester(scrollTargets.actionHistoryRequester))
}
        // Settings first, then occasional tools: the person looking for a
        // speed limit does not have to scroll past snapshot and export panels.
SettingsCard {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .bringIntoViewRequester(scrollTargets.dhtRequester)
            .toggleable(value = dht, enabled = !dhtSaving, role = Role.Switch,
                onValueChange = ::requestDhtSetting), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(tr("local_engine_screen.find_peers_without_trackers_dht", "Find peers without trackers (DHT)"))
                Text(tr("local_engine_screen.needed_for_most_magnet_links_off_by",
                    "Needed for most magnet links. Off by default: when on, this device's IP address is shared with the public DHT " +
                    "network."),
                    style = MaterialTheme.typography.bodySmall)
                SettingScopeNote(LOCAL_ENVIRONMENT_LABEL)
                if (dhtSaving) Text(tr("local_engine_screen.applying_dht_setting", "Applying DHT setting…"), style = MaterialTheme.typography.bodySmall)
                dhtError?.let { SelectableMessage(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error) }
            }
            ChunksSwitch(identity = "dht", checked = dht, enabled = !dhtSaving, onCheckedChange = null)
        }
}
        // Clipboard suggestions can only fill an empty foreground Add draft.
        // The durable preference is configured here in Options, not on each Add.
        SettingsCard(Modifier.bringIntoViewRequester(scrollTargets.clipboardRequester)) {
            clipboardPrefillOn?.let { current ->
                ClipboardPrefillToggle(checked = current,
                    enabled = !clipboardPrefillSaving, onChange = { requested ->
                        if (!clipboardPrefillSaving) {
                            clipboardPrefillSaving = true
                            clipboardPrefillError = null
                            scope.launch {
                                val saved = withContext(Dispatchers.IO) {
                                    runCatching { ClipboardMagnetPrefill.setEnabled(context, requested) }
                                        .getOrDefault(false)
                                }
                                if (saved) clipboardPrefillOn = requested
                                else clipboardPrefillError =
                                    tr("local_engine_screen.clipboard_preference_could_not_be_saved_your",
                                        "Clipboard preference could not be saved. Your setting is unchanged.")
                                clipboardPrefillSaving = false
                            }
                        }
                    })
                Text(tr("local_engine_screen.only_when_add_opens_in_the_foreground",
                    "Only when Add opens in the foreground with an empty source. A suggestion remains a draft and cannot start a " +
                    "transfer."),
                    style = MaterialTheme.typography.bodySmall)
            }
            clipboardPrefillError?.let {
                SelectableMessage(it, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        // F04.12: an opt-in blocklist from a file the person chooses.
        Column(Modifier.fillMaxWidth().bringIntoViewRequester(scrollTargets.blocklistRequester),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingsCard { LocalPeerBlocklistOptions() }
            SettingsCard { LocalPeerFilterOverrides() }
            SettingsCard { LocalPeerProxyOptions() }
            SettingsCard { WebProxyOptions() }
            SettingsCard { LocalVpnRequiredOptions() }
            ReloadedAfterPreferenceChange {
            SettingsCard { LocalAnonymousModeOptions() }
            SettingsCard { LocalTrackerPolicyOptions(Modifier.bringIntoViewRequester(scrollTargets.trackerRequester)) }
            SettingsCard { LocalPeerExchangeOptions(Modifier.bringIntoViewRequester(scrollTargets.exchangeRequester)) }
            SettingsCard { LocalPeerTransportOptions(Modifier.bringIntoViewRequester(scrollTargets.transportRequester)) }
            SettingsCard { LocalWebSeedLimitOptions(Modifier.bringIntoViewRequester(scrollTargets.webSeedRequester)) }
            SettingsCard { LocalPeerListenPortOptions(Modifier.bringIntoViewRequester(scrollTargets.listenPortRequester)) }
            }
            SettingsCard { DownloadSignInOptions(showSiteCopy = { localOptionsSearch.isBlank() }) }
        }
        } // privacy and network
        OptionsSettingsGroup(optionsCategory == OptionsCategory.SEEDING && localOptionsSearch.isBlank()) {
            Column(Modifier.fillMaxWidth().bringIntoViewRequester(scrollTargets.speedRequester), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ReloadedAfterPreferenceChange {
                    SettingsCard { LocalSpeedLimits() }
                    SettingsCard { LocalConnectionPresetOptions(reviewVisible = { localOptionsSearch.isBlank() }) }
                    SettingsCard { LocalQueueActivityOptions(Modifier.bringIntoViewRequester(scrollTargets.queueRequester)) }
                }
            }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()) {
            ResponsiveActionGroup(maxColumns = 2) { place ->
                if (onOpenAdd != null) OutlinedButton(onClick = onOpenAdd,
                    modifier = place) { GlyphLabel(R.drawable.chunks_glyph_folder, tr("local_engine_screen.download_location_and_save_to",
                        "Download location and Save to…")) }
                if (onSmartRouting != null) OutlinedButton(onClick = onSmartRouting,
                    modifier = place
                        .testTag("chunks.options.smart_routing")) { GlyphLabel(R.drawable.chunks_glyph_connections, tr("local_engine_screen.smart_routing",
                            "Smart Routing…")) }
            }
        Column(Modifier.fillMaxWidth().bringIntoViewRequester(scrollTargets.restoreRequester), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        var bep52Notice by remember(place) { mutableStateOf<String?>(null) }
        bep52Notice?.let { Text(it) }
        LocalSnapshotRestorePreviewPanel(
            transfers = transfers,
            restorePlace = place,
            onBep52Alias = { review ->
                val engine = LocalEngineHolder.current()
                if (engine == null || busy || sourceReading || inventoryStale || !inventory.confirmed ||
                    !LocalMutationFence.revision.isCurrent(review.generation) || pending != null ||
                    transfers.map(SnapshotRestorePreviewV1::observe) != review.inventory) {
                    bep52Notice = tr("local_engine_screen.the_transfer_list_changed_compare_the_snapshot",
                        "The transfer list changed. Compare the snapshot again.")
                } else performLocalMutation {
                    val saved = withContext(Dispatchers.IO) {
                        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                        try {
                            LocalBep52Restore.applyAlias(review, engine,
                                { job?.isActive == true && LocalEngineHolder.current() === engine },
                                aliasStore::saveVerifiedLocalBep52Alias)
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) { false }
                    }
                    aliasRevision++
                    bep52Notice = if (saved) tr("common.saved_alias_verified_on_this_device", "Saved alias verified on this device.")
                        else tr("local_engine_screen.could_not_confirm_a_new_alias_existing",
                            "Could not confirm a new alias. Existing labels are kept. Check transfer Details.")
                }
            },
            onBep52Group = { group, checkOnly ->
                val selected = place
                if (selected == null || busy || sourceReading || inventoryStale || !inventory.confirmed ||
                    !LocalMutationFence.revision.isCurrent(group.generation) || pending != null ||
                    transfers.map(SnapshotRestorePreviewV1::observe) != group.before) {
                    bep52Notice = tr("local_engine_screen.the_transfer_list_or_add_review_changed",
                        "The transfer list or Add review changed. Compare the snapshot again.")
                } else performLocalMutation {
                    bep52Notice = withContext(Dispatchers.IO) {
                        val live = LocalEngineHolder.current() ?: return@withContext tr("local_engine_screen.the_local_engine_is_unavailable_2",
                            "The Local engine is unavailable.")
                        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                        val current = { job?.isActive == true && LocalEngineHolder.current() === live }
                        try {
                            val target = LocalSnapshotRestoreFingerprint.of("chunks-local-v1:" + context.filesDir.canonicalPath)
                            val journal = AndroidSnapshotRestoreJournalStore(context)
                            if (checkOnly) {
                                val findings = LocalBep52Restore.inspectGroup(group, live, journal::read,
                                    target, selected.root, current)
                                findings?.mapIndexed { index, finding ->
                                    tr("local_engine_screen.definition_v2",
                                        "Definition {index} · {findingLabel}\nv2 {v2}",
                                        index + 1, finding.label, group.definitions[index].identity.v2)
                                }?.joinToString("\n", prefix = tr("local_engine_screen.previous_restores",
                                    "Previous restores · {path}\n",
                                    selected.root.path),
                                    postfix = tr("local_engine_screen.no_add_sent_payload_files_were_not",
                                        "\nNo Add sent. Payload files were not checked."))
                                    ?: tr("local_engine_screen.could_not_confirm_the_inventory_folder_or",
                                        "Could not confirm the inventory, folder or records. Compare again. No Add sent.")
                            } else {
                                val folder = LocalDownloadPlaces.materialize(selected)
                                    ?: return@withContext tr("local_engine_screen.the_selected_folder_is_unavailable_no_add",
                                        "The selected folder is unavailable. No Add sent.")
                                LocalBep52Restore.restoreGroup(group, live, journal, target, folder, current).message
                            }
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            tr("local_engine_screen.could_not_confirm_the_group_compare_again",
                                "Could not confirm the group. Compare again and check each previous restore.")
                        }
                    }
                }
            },
            onBep52 = { review, checkOnly ->
                val selected = place
                if (selected == null || busy || sourceReading || inventoryStale || !inventory.confirmed ||
                    !LocalMutationFence.revision.isCurrent(review.generation) || pending != null ||
                    transfers.map(SnapshotRestorePreviewV1::observe) != review.inventory) {
                    bep52Notice = tr("local_engine_screen.the_transfer_list_or_add_review_changed",
                        "The transfer list or Add review changed. Compare the snapshot again.")
                } else performLocalMutation(retainAddAfterNavigation = !checkOnly) {
                    bep52Notice = withContext(Dispatchers.IO) {
                        val live = LocalEngineHolder.current() ?: return@withContext tr("local_engine_screen.the_local_engine_is_unavailable_2",
                            "The Local engine is unavailable.")
                        try {
                            val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                            val folder = if (checkOnly) selected.root else LocalDownloadPlaces.materialize(selected)
                                ?: return@withContext tr("local_engine_screen.the_selected_folder_is_unavailable_no_add",
                                    "The selected folder is unavailable. No Add sent.")
                            val target = LocalSnapshotRestoreFingerprint.of("chunks-local-v1:" + context.filesDir.canonicalPath)
                            LocalBep52Restore.execute(review, live, AndroidSnapshotRestoreJournalStore(context),
                                target, folder, checkOnly,
                                current = { job?.isActive == true && LocalEngineHolder.current() === live }).message
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            LocalBep52Restore.Outcome.UNKNOWN.message
                        }
                    }
                }
            },
            inventoryConfirmed = inventory.confirmed,
            inventoryStale = inventoryStale,
            busyEngine = busy || sourceReading,
            mutationGeneration = LocalMutationFence.revision.snapshot(),
            onApplyAlias = { entry, generation, report ->
                if (inventoryStale || !inventory.confirmed || busy || sourceReading ||
                    !LocalMutationFence.revision.isCurrent(generation)) {
                    report(tr("local_engine_screen.the_local_inventory_changed_compare_the_snapshot",
                        "The local inventory changed. Compare the snapshot again."))
                } else performLocalMutation {
                    val outcome = withContext(Dispatchers.IO) {
                        val observed = runCatching {
                            LocalEngineHolder.current()?.status(entry.infoHashV1)
                        }.getOrNull()
                        applyLocalSnapshotAlias(aliasStore, entry, observed)
                    }
                    aliasRevision++
                    report(outcome)
                }
            },
            readBep52Priorities = { review ->
                withContext(Dispatchers.IO) {
                    val owner = review.row.identity
                    val hash = owner.legacyLocator()
                    val engine = LocalEngineHolder.current()
                    if (engine == null || finishInOrderStore.holdsSnapshotPriorities(hash, owner)) null
                    else LocalSnapshotPriorityRestore.plan(review, engine.readStoppedFilePriorities(hash, owner))
                }
            },
            readPriorityReview = { entry ->
                withContext(Dispatchers.IO) {
                    val hash = entry.infoHashV1
                    val engine = LocalEngineHolder.current()
                    if (engine == null || finishInOrderStore.get(hash) != null ||
                        hash in finishInOrderStore.afterMetadataRequests()) null
                    else LocalSnapshotPriorityRestore.plan(entry, engine.readStoppedFilePriorities(hash))
                }
            },
            onApplyPriorities = { review, generation, report ->
                if (inventoryStale || !inventory.confirmed || busy || sourceReading ||
                    !LocalMutationFence.revision.isCurrent(generation)) {
                    report(tr("common.the_local_inventory_changed_compare_the_snapshot",
                        "The Local inventory changed. Compare the snapshot again."))
                } else performLocalMutation {
                    val outcome = withContext(Dispatchers.IO) {
                        FinishInOrderController.exclusive {
                            val hash = review.target.infoHash
                            val target = LocalEngineHolder.current()
                            if (target == null || finishInOrderStore.holdsSnapshotPriorities(hash,
                                    review.target.verifiedV2Identity)) {
                                LocalFileBatchOutcome.STALE_REVIEW
                            } else runCatching {
                                target.applyStoppedFilePriorities(review.target, review.desiredByIndex)
                            }.getOrDefault(LocalFileBatchOutcome.UNCERTAIN)
                        }
                    }
                    report(when (outcome) {
                        LocalFileBatchOutcome.VERIFIED ->
                            tr("local_engine_screen.file_priorities_verified_and_saved_the_local",
                                "File priorities verified and saved. The Local transfer is stopped.")
                        LocalFileBatchOutcome.UNCHANGED ->
                            tr("common.the_stopped_local_transfer_already_has_these",
                                "The stopped Local transfer already has these file priorities.")
                        LocalFileBatchOutcome.STALE_REVIEW, LocalFileBatchOutcome.NOT_FOUND ->
                            tr("local_engine_screen.the_stopped_transfer_or_its_file_choices",
                                "The stopped transfer or its file choices changed. No priorities were submitted.")
                        LocalFileBatchOutcome.UNCERTAIN ->
                            tr("local_engine_screen.could_not_verify_saved_priorities_check_the",
                                "Could not verify saved priorities. Check the Local transfer’s current files before another review.")
                    })
                }
            },
            onPrepareAdd = { originalBytes ->
                check(!busy && sourceReadJob == null) { tr("local_engine_screen.another_source_review_is_in_progress",
                    "Another source review is in progress") }
                initialTorrentUri?.let(onTorrentConsumed)
                // This callback changes only the local Add DRAFT, not the
                // engine, destination folder, existing transfers or data.
                try {
                    val bytes = originalBytes.copyOf()
                    pending = PendingLocalAdd(TorrentMetainfoReader.preview(bytes), bytes)
                    snapshotRestoreDraft = null
                    snapshotBatchDraft = null
                    snapshotBatchRecoveryDraft = null
                    message = tr("local_engine_screen.original_snapshot_torrent_is_ready_for_manual",
                        "Original snapshot .torrent is ready for manual local Add review. Check the destination and Start choice " +
                        "before confirming; no Add occurred.")
                    if (onOpenAdd != null) onOpenAdd.invoke()
                    else scope.launch { scrollState.animateScrollTo(0) }
                } catch (_: Exception) {
                    noteProblem(tr("local_engine_screen.snapshot_definition_could_not_populate_add_review",
                        "Snapshot definition could not populate Add review.{pending, select, yes { Your previous .torrent remains " +
                        "selected.} other {}}",
                        pending != null))
                }
            },
            onReviewBatchRecovery = { verified, entries, frozen, generation ->
                check(!busy && sourceReadJob == null) {
                    tr("local_engine_screen.another_source_review_is_in_progress", "Another source review is in progress")
                }
                initialTorrentUri?.let(onTorrentConsumed)
                val request = ++snapshotPreparationRevision
                scope.launch {
                    val read = beginSourceRead()
                    try {
                        androidx.compose.runtime.snapshotFlow { busy }.first { !it }
                        val draft = withContext(Dispatchers.IO) {
                            require(entries.size in 2..512)
                            val originalHashes = entries.map { it.infoHashV1 }.sorted()
                            require(originalHashes.size == originalHashes.toSet().size)
                            require(originalHashes.all { hash ->
                                verified.manifest.items.any {
                                    it.infoHashV1 == hash &&
                                        it.recovery == SnapshotManifestV1.Recovery.METAINFO
                                }
                            })
                            LocalSnapshotBatchRecoveryDraft(
                                originalHashes,
                                SnapshotManifestV1.definitionArchiveFingerprint(verified),
                                frozen.toList(), generation)
                        }
                        if (sourceReadJob !== read) return@launch
                        if (request == snapshotPreparationRevision &&
                            LocalMutationFence.revision.snapshot() == generation &&
                            !LocalMutationFence.revision.blocksMutations()) {
                            snapshotRestoreDraft = null
                            snapshotBatchDraft = null
                            snapshotBatchRecoveryDraft = draft
                            pending = null
                            message = tr("local_engine_screen.choose_the_original_local_folder_to_check",
                                "Choose the original Local folder to check prior stopped restores. Existing journals are read; no " +
                                "transfer will be added.")
                            val showReview = onShowLocalSnapshotReview ?: onOpenAdd
                            if (showReview != null) showReview.invoke()
                            else scrollState.animateScrollTo(0)
                        } else {
                            noteProblem(tr("local_engine_screen.the_local_inventory_changed_before_the_previous",
                                "The Local inventory changed before the previous group check. Reopen the snapshot."))
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (sourceReadJob === read)
                            noteProblem(tr("local_engine_screen.cannot_prepare_the_previous_batch_check_refresh",
                                "Cannot prepare the previous batch check. Refresh the verified snapshot comparison."))
                    } finally {
                        if (sourceReadJob === read) sourceReadJob = null
                    }
                }
            },
            onReviewBatchRestore = { verified, entries, frozen, generation ->
                check(!busy && sourceReadJob == null) { tr("local_engine_screen.another_source_review_is_in_progress",
                    "Another source review is in progress") }
                initialTorrentUri?.let(onTorrentConsumed)
                val request = ++snapshotPreparationRevision
                scope.launch {
                    val read = beginSourceRead()
                    try {
                        androidx.compose.runtime.snapshotFlow { busy }.first { !it }
                        val draft = withContext(Dispatchers.IO) {
                            // Keep a bounded verified snapshot from exhausting
                            // the device before any local native Add. Every
                            // definition is prepared before the batch review.
                            require(entries.size in 2..512)
                            require(entries.sumOf {
                                verified.metainfoByHash[it.infoHashV1]?.size?.toLong() ?: 0L
                            } <= SnapshotLocalBatchRestoreV1.MAX_TOTAL_METAINFO_BYTES)
                            val originals = entries.map { entry ->
                                SnapshotVerifiedTorrentDocumentV1.prepare(
                                    verified, entry.infoHashV1)
                            }.sortedBy { it.infoHashV1 }
                            require(originals.map { it.infoHashV1 }.toSet().size == originals.size)
                            LocalSnapshotBatchStoppedRestoreDraft(
                                originals, SnapshotManifestV1.definitionArchiveFingerprint(verified),
                                frozen.toList(), generation)
                        }
                        if (sourceReadJob !== read) return@launch
                        if (request == snapshotPreparationRevision &&
                            LocalMutationFence.revision.snapshot() == generation &&
                            !LocalMutationFence.revision.blocksMutations()) {
                            snapshotRestoreDraft = null
                            snapshotBatchRecoveryDraft = null
                            snapshotBatchDraft = draft
                            pending = null
                            message = tr("local_engine_screen.review_the_shared_destination_and_confirm_each",
                                "Review the shared destination and confirm each stopped restore as one batch. No transfer has been " +
                                "added.")
                            val showReview = onShowLocalSnapshotReview ?: onOpenAdd
                            if (showReview != null) showReview.invoke()
                            else scrollState.animateScrollTo(0)
                        } else {
                            noteProblem(tr("local_engine_screen.the_local_inventory_changed_before_batch_review",
                                "The local inventory changed before batch review. Reopen the snapshot."))
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (sourceReadJob === read)
                            noteProblem(tr("local_engine_screen.the_batch_source_could_not_be_prepared",
                                "The batch source could not be prepared. Check its torrent definitions and the 24 MiB batch size " +
                                "limit."))
                    } finally {
                        if (sourceReadJob === read) sourceReadJob = null
                    }
                }
            },
            onReviewOneRestore = { verified, original, frozen, generation ->
                check(!busy && sourceReadJob == null) { tr("local_engine_screen.another_source_review_is_in_progress",
                    "Another source review is in progress") }
                initialTorrentUri?.let(onTorrentConsumed)
                // Assemble a canonical source fingerprint off the Compose lane.
                // No journal mutation or engine Add happens at this stage.
                val request = ++snapshotPreparationRevision
                scope.launch {
                    val read = beginSourceRead()
                    try {
                        androidx.compose.runtime.snapshotFlow { busy }.first { !it }
                        val draft = withContext(Dispatchers.IO) {
                            require(original.matchesOriginalBytes(verified.metainfoByHash[original.infoHashV1])) {
                                tr("local_engine_screen.original_torrent_bytes_changed_after_the_stopped",
                                    "Original torrent bytes changed after the stopped restore comparison")
                            }
                            LocalSnapshotStoppedRestoreDraft(
                                original,
                                SnapshotManifestV1.definitionArchiveFingerprint(verified),
                                frozen.toList(), generation)
                        }
                        if (sourceReadJob !== read) return@launch
                        if (request == snapshotPreparationRevision &&
                            LocalMutationFence.revision.snapshot() == generation &&
                            !LocalMutationFence.revision.blocksMutations()) {
                            snapshotBatchDraft = null
                            snapshotBatchRecoveryDraft = null
                            snapshotRestoreDraft = draft
                            pending = null
                            message = tr("local_engine_screen.review_the_new_local_destination_and_explicitly",
                                "Review the new local destination and explicitly confirm the stopped restore. No torrent has been " +
                                "added.")
                            // Restore review lives on the Add pane while the
                            // snapshot comparison lives in Options. Bring the
                            // review into view instead of leaving it invisible.
                            val showReview = onShowLocalSnapshotReview ?: onOpenAdd
                            if (showReview != null) showReview.invoke()
                            else scrollState.animateScrollTo(0)
                        } else {
                            noteProblem(tr("local_engine_screen.the_comparison_changed_before_restore_review_reopen",
                                "The comparison changed before restore review. Reopen the snapshot."))
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (sourceReadJob === read)
                            noteProblem(tr("local_engine_screen.the_verified_original_snapshot_definition_could_not",
                                "The verified original snapshot definition could not be prepared."))
                    } finally {
                        if (sourceReadJob === read) sourceReadJob = null
                    }
                }
            },
            onReviewPreviousRestore = { verified, entry, frozen, generation ->
                check(!busy && sourceReadJob == null) { tr("local_engine_screen.another_source_review_is_in_progress",
                    "Another source review is in progress") }
                initialTorrentUri?.let(onTorrentConsumed)
                // Assemble a canonical source fingerprint off the Compose lane.
                // No journal mutation or engine Add happens at this stage.
                val request = ++snapshotPreparationRevision
                scope.launch {
                    val read = beginSourceRead()
                    try {
                        androidx.compose.runtime.snapshotFlow { busy }.first { !it }
                        val draft = withContext(Dispatchers.IO) {
                            val original = SnapshotVerifiedTorrentDocumentV1.prepare(
                                verified, entry.infoHashV1)
                            LocalSnapshotStoppedRestoreDraft(
                                original,
                                SnapshotManifestV1.definitionArchiveFingerprint(verified),
                                frozen.toList(), generation, recoveryOnly = true)
                        }
                        if (sourceReadJob !== read) return@launch
                        if (request == snapshotPreparationRevision &&
                            LocalMutationFence.revision.snapshot() == generation &&
                            !LocalMutationFence.revision.blocksMutations()) {
                            snapshotBatchDraft = null
                            snapshotBatchRecoveryDraft = null
                            snapshotRestoreDraft = draft
                            pending = null
                            message = tr("local_engine_screen.choose_the_original_local_destination_to_check",
                                "Choose the original local destination to check the previous restore journal. This review never " +
                                "repeats Add.")
                            // Restore review lives on the Add pane while the
                            // snapshot comparison lives in Options. Bring the
                            // review into view instead of leaving it invisible.
                            val showReview = onShowLocalSnapshotReview ?: onOpenAdd
                            if (showReview != null) showReview.invoke()
                            else scrollState.animateScrollTo(0)
                        } else {
                            noteProblem(tr("local_engine_screen.the_comparison_changed_before_restore_review_reopen",
                                "The comparison changed before restore review. Reopen the snapshot."))
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (sourceReadJob === read)
                            noteProblem(tr("local_engine_screen.the_verified_original_snapshot_definition_could_not",
                                "The verified original snapshot definition could not be prepared."))
                    } finally {
                        if (sourceReadJob === read) sourceReadJob = null
                    }
                }
            }
        )
        } // restore anchor
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.ABOUT && localOptionsSearch.isBlank()) {
        if (onCreateTorrent != null) OutlinedButton(onClick = onCreateTorrent,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).bringIntoViewRequester(toolReturnTargets.createReturnIntoView).focusRequester(toolReturnTargets.createFocus)) {
            GlyphLabel(R.drawable.chunks_glyph_add_torrent, tr("local_engine_screen.create_a_torrent", "Create a torrent…"))
        }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()) {
        if (onZipReview != null) OutlinedButton(onClick = onZipReview,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).bringIntoViewRequester(toolReturnTargets.zipReturnIntoView).focusRequester(toolReturnTargets.zipFocus)) {
            GlyphLabel(R.drawable.chunks_glyph_archive, tr("common.review_zip_archives", "Review ZIP archives…"))
        }
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.ABOUT && localOptionsSearch.isBlank()) {
        SettingsCard { DevicePreferencesPanel(Modifier.bringIntoViewRequester(scrollTargets.devicePreferencesRequester)) }
        SettingsCard { PortableSettingsFilePanel() }
        OutlinedButton(
            onClick = { showLocalTools = !showLocalTools },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .semantics { stateDescription = if (showLocalTools) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }
        ) { GlyphLabel(R.drawable.chunks_glyph_settings, if (showLocalTools) tr("local_engine_screen.hide_local_tools", "Hide local tools") else tr("local_engine_screen.more_local_tools",
            "More local tools")) }
        if (showLocalTools) {
        Column(Modifier.fillMaxWidth().bringIntoViewRequester(scrollTargets.exportsRequester), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val snapshotEngine = LocalEngineHolder.current()
        LocalInventorySnapshotPanel(
            transfers = transfers,
            stale = inventoryStale,
            busyEngine = busy,
            settingsCapture = snapshotEngine?.let { engine ->
                SnapshotSettingsCapture(
                    readAlias = { hash -> aliasStore.get(TransferCollectionStore.LOCAL_ENGINE_SCOPE, hash) },
                    readFiles = { hash ->
                        val files = engine.snapshotPriorities(hash, transfers)
                        files?.map { row ->
                            SnapshotFilePriorities.Observation(
                                SnapshotFilePriorities.File(row.index, row.path, row.sizeBytes), row.priority)
                        }
                    }
                )
            },
            sourceGeneration = LocalMutationFence.revision.snapshot(),
            sourceStillCurrent = { generation ->
                LocalEngineHolder.current() === snapshotEngine &&
                    LocalMutationFence.revision.snapshot() == generation &&
                    !LocalMutationFence.revision.blocksMutations()
            }
        )
        LocalTransferHealthExportPanel(
            transfers = transfers,
            stale = inventoryStale || busy
        )
        BatchMagnetExportPanel(
            rows = displayedTransfers.map { it.magnetRow() },
            currentLocal = { row -> LocalEngineHolder.current()?.currentExport(row) == true },
            stale = inventoryStale || busy,
            sourceLabel = tr("common.local_2", "local")
        )
        } // exports anchor
        }
        }
        val showingDownloadSettings = optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()
        OptionsSettingsGroup(showingDownloadSettings) {
        SettingsCard {
        CollectionNameManager(
            scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE,
            registry = nameRegistry,
            registeredNames = registeredNames,
            createActionModifier = Modifier.onGloballyPositioned(optionsNavigation::onCollectionActionPlaced),
            onNamesChanged = { registeredNames = it }
        )
        } // names anchor
        // After the existing panels, so their scroll targets keep their place.
        if (localOptionsSearch.isBlank()) {
            var storageOpen by remember { mutableStateOf(false) }
            OutlinedButton(onClick = { storageOpen = !storageOpen },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                GlyphLabel(R.drawable.chunks_glyph_storage, if (storageOpen) tr("local_engine_screen.hide_local_device_storage",
                    "Hide local device storage") else tr("local_engine_screen.check_local_device_storage",
                    "Check local device storage"))
            }
            if (storageOpen) LocalStoragePanel()
        }
        Box(Modifier.bringIntoViewRequester(scrollTargets.storageLimitsRequester)) {
SettingsCard {
            LocalSpaceGuardOptions(visible = showingDownloadSettings, reviewVisible = { localOptionsSearch.isBlank() })
}
        }
        SettingsCard { LocalDataBudgetOptions(visible = showingDownloadSettings, reviewVisible = { localOptionsSearch.isBlank() }) }
        if (optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()) {
            DownloadsPublicationHistoryPanel(Modifier.bringIntoViewRequester(scrollTargets.downloadReceiptsRequester))
            SettingsCard { LocalStoppedSwarmOption(Modifier.bringIntoViewRequester(scrollTargets.swarmRequester)) }
        }
SettingsCard {
        LocalTransferConditionOptions(Modifier.fillMaxWidth()
            .bringIntoViewRequester(scrollTargets.transferConditionsRequester), visible = showingDownloadSettings)
}
        if (onReviewFolderTorrent != null && optionsCategory == OptionsCategory.DOWNLOADS && localOptionsSearch.isBlank()) {
            LocalWatchedFolderPanel(
                onReviewFolderTorrent,
                Modifier.bringIntoViewRequester(scrollTargets.watchedFolderRequester)
            )
        }
        if (onDiscover != null) OutlinedButton(onClick = onDiscover,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag("chunks.options.discover")) { GlyphLabel(R.drawable.chunks_glyph_search, tr("local_engine_screen.discover_feeds_and_enable_discovery",
                    "Discover: feeds and Enable Discovery…")) }
        var defaultHandling by remember { mutableStateOf<OriginalTorrentHandling?>(null) }
        LaunchedEffect(optionsCategory) {
            if (optionsCategory == OptionsCategory.DOWNLOADS) DevicePreferences.revision.collect {
                defaultHandling = withContext(Dispatchers.IO) { OriginalTorrentHandlingStore(context).default }
            }
        }
SettingsCard {
        defaultHandling?.let { shown ->
            Text(tr("local_engine_screen.add_files", "Add & files"), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold, modifier = Modifier.bringIntoViewRequester(scrollTargets.originalFilesRequester)
                    .semantics { heading() }
                    .testTag(ChunksSemantics.OPTIONS_ADD_AND_FILES))
            OriginalTorrentHandlingChoice(tr("common.original_torrent_file_after_a_verified_add",
                "Original .torrent file after a verified Add"),
                selected = shown, enabled = true,
                onSelect = { choice ->
                    scope.launch {
                        if (withContext(Dispatchers.IO) { OriginalTorrentHandlingStore(context).setDefault(choice) })
                            defaultHandling = choice
                        else message = tr("local_engine_screen.the_default_for_original_torrent_files_could",
                            "The default for original .torrent files could not be saved.")
                    }
                })
        }
        Text(tr("local_engine_screen.applies_to_every_torrent_file_you_open",
            "Applies to every .torrent file you open or share from another app. Only the original .torrent document is affected, " +
            "never downloaded files. Delete always asks again first."),
            style = MaterialTheme.typography.bodySmall)
}
        SettingsCard { LocalZipInterruptedExtractions() }
        }
        if (optionsCategory == OptionsCategory.AUTOMATION && localOptionsSearch.isBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { LocalCompletionAutomationOptions(onCombined, onConnections) }
        }
        val showingNotificationSettings = optionsCategory == OptionsCategory.NOTIFICATIONS && localOptionsSearch.isBlank()
        OptionsSettingsGroup(showingNotificationSettings) {
            AppNotificationOptions(resumeTick, onDiscover, visible = showingNotificationSettings)
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.APPEARANCE && localOptionsSearch.isBlank()) {
            SettingsCard { LanguageOptions() }
            SettingsCard { AppThemeOptions() }
            DisplayOptionsCard(tr("common.transfer_cards", "Transfer cards"), DisplayOption.CLIENT_STRIPE, DisplayOption.CLIENT_NAME)
            DisplayOptionsCard(tr("common.navigation_footer", "Navigation footer"), DisplayOption.FOOTER_COLOURED, DisplayOption.FOOTER_HIGHLIGHT)
            NamingOptionsCard()
            LocalNamesReviewPanel(transfers, inventoryStale || busy, aliasStore, aliasRevision) { aliasRevision++ }
            InterfaceColourOptions(onConnections)
            if (onMediaSettings != null) OutlinedButton(onClick = onMediaSettings,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_video, tr("local_engine_screen.artwork_size_and_display",
                    "Artwork size and display…")) }
            Text(tr("local_engine_screen.chunks_follows_androids_text_size", "Chunks follows Android's text size."),
                style = MaterialTheme.typography.bodySmall)
        }
        OptionsSettingsGroup(optionsCategory == OptionsCategory.ABOUT && localOptionsSearch.isBlank()) {
            val appVersion = remember(context) {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
            }
SettingsCard {
            Text(tr("local_engine_screen.chunks_torrent_client_remote", "Chunks Torrent Client & Remote"), style = MaterialTheme.typography.titleMedium)
            Text(tr("local_engine_screen.version", "Version {appVersion}", appVersion), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                try { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://github.com/gamesbyian/Chunks"))) }
                catch (_: android.content.ActivityNotFoundException) { optionsLaunchError = tr("local_engine_screen.no_browser_is_available_to_open_chunks",
                    "No browser is available to open Chunks help.") }
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_info, tr("local_engine_screen.help_and_project_information",
                "Help and project information")) }
}
            OfflineHelpPanel()
            WhatsNewPanel()
            ProjectReleaseNotes()
            DiagnosticSummaryPanel()
            SessionStatisticsPanel()
        }
        } // full Options controls retained but visually hidden while searching
        } // Options presentation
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
private class LocalOptionsNavigation(
    val search: MutableState<String>,
    val category: MutableState<OptionsCategory?>,
    val launchError: MutableState<String?>,
    private val returnQuery: MutableState<String>,
    private val indexScroll: MutableState<Int>,
    private val scroll: ScrollState,
    private val scope: CoroutineScope
) {
    private var collectionNamesPending = false
    /** When the action was first brought into view. Panels above it can still finish loading and push it away. */
    private var collectionNamesShownAt: Long? = null
    private var viewportCoordinates: LayoutCoordinates? = null

    fun showsIndex() = category.value == null || search.value.isNotBlank()

    fun requestCollectionNames() {
        collectionNamesPending = true
        collectionNamesShownAt = null
    }

    fun onViewportPlaced(coordinates: LayoutCoordinates) {
        viewportCoordinates = coordinates
    }

    fun onCollectionActionPlaced(coordinates: LayoutCoordinates) {
        if (!collectionNamesPending || category.value != OptionsCategory.DOWNLOADS || search.value.isNotBlank()) return
        val viewport = viewportCoordinates?.takeIf { it.isAttached } ?: return
        if (coordinates.size.height == 0 || viewport.size.height == 0) return
        val now = android.os.SystemClock.uptimeMillis()
        val shownAt = collectionNamesShownAt ?: now.also { collectionNamesShownAt = it }
        if (now - shownAt > COLLECTION_SETTLE_MS) { collectionNamesPending = false; return }
        // Use the measured action, including its position outside the clipped viewport.
        // Center it with room for the archive controls above it to finish loading.
        val actionCenter = coordinates.positionInRoot().y + coordinates.size.height / 2
        val viewportCenter = viewport.positionInRoot().y + viewport.size.height / 2
        val destination = scroll.value + (actionCenter - viewportCenter).toInt()
        if (destination.coerceIn(0, scroll.maxValue) == scroll.value) return
        scope.launch { scroll.scrollTo(destination.coerceIn(0, scroll.maxValue)) }
    }

    fun returnToIndex() {
        collectionNamesPending = false
        launchError.value = null
        category.value = null
        search.value = returnQuery.value
        scope.launch {
            androidx.compose.runtime.withFrameNanos { }
            scroll.scrollTo(indexScroll.value)
        }
    }

    fun openCategory(target: OptionsCategory, resetScroll: Boolean = true) {
        collectionNamesPending = false
        launchError.value = null
        indexScroll.value = scroll.value
        returnQuery.value = search.value
        search.value = ""
        category.value = target
        if (resetScroll) scope.launch { scroll.scrollTo(0) }
    }

    private companion object { const val COLLECTION_SETTLE_MS = 1_000L }
}

/** Search stays attached to the caller-provided state when Local is reached through Combined. */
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

@Composable
private fun rememberLocalOptionsNavigation(
    pane: LocalPane,
    scroll: ScrollState,
    scope: CoroutineScope,
    searchOverride: MutableState<String>?,
    categoryOverride: MutableState<OptionsCategory?>?,
    returnQueryOverride: MutableState<String>?,
    indexScrollOverride: MutableState<Int>?
): LocalOptionsNavigation {
    val search = searchOverride ?: rememberSaveable { mutableStateOf("") }
    val category = categoryOverride ?: rememberSaveable { mutableStateOf<OptionsCategory?>(null) }
    val returnQuery = returnQueryOverride ?: rememberSaveable { mutableStateOf("") }
    val indexScroll = indexScrollOverride ?: rememberSaveable { mutableStateOf(0) }
    val launchError = remember { mutableStateOf<String?>(null) }
    val navigation = remember(search, category, launchError, returnQuery, indexScroll, scroll, scope) {
        LocalOptionsNavigation(search, category, launchError, returnQuery, indexScroll, scroll, scope)
    }
    androidx.activity.compose.BackHandler(pane == LocalPane.OPTIONS && category.value != null) {
        navigation.returnToIndex()
    }
    return navigation
}

/** Navigation targets belong to this screen; no transfer or Add state is retained here. */
private class LocalScrollTargets {
    val transfersRequester = BringIntoViewRequester()
    val optionsRequester = BringIntoViewRequester()
    // Local options search targets: existing panels on this screen.
    val speedRequester = BringIntoViewRequester()
    val queueRequester = BringIntoViewRequester()
    val dhtRequester = BringIntoViewRequester()
    val clipboardRequester = BringIntoViewRequester()
    val blocklistRequester = BringIntoViewRequester()
    val listenPortRequester = BringIntoViewRequester()
    val exchangeRequester = BringIntoViewRequester()
    val transportRequester = BringIntoViewRequester()
    val webSeedRequester = BringIntoViewRequester()
    val trackerRequester = BringIntoViewRequester()
    val remoteInventoryRefreshRequester = BringIntoViewRequester()
    val actionHistoryRequester = BringIntoViewRequester()
    val privacyRequester = BringIntoViewRequester()
    val restoreRequester = BringIntoViewRequester()
    val exportsRequester = BringIntoViewRequester()
    val devicePreferencesRequester = BringIntoViewRequester()
    val originalFilesRequester = BringIntoViewRequester()
    val archiveRequester = BringIntoViewRequester()
    val swarmRequester = BringIntoViewRequester()
    val downloadReceiptsRequester = BringIntoViewRequester()
    val watchedFolderRequester = BringIntoViewRequester()
    val transferConditionsRequester = BringIntoViewRequester()
    val storageLimitsRequester = BringIntoViewRequester()
}

private class LocalToolReturnTargets {
    val seedingFocus = androidx.compose.ui.focus.FocusRequester()
    val createFocus = androidx.compose.ui.focus.FocusRequester()
    val zipFocus = androidx.compose.ui.focus.FocusRequester()
    val seedingReturnIntoView = BringIntoViewRequester()
    val createReturnIntoView = BringIntoViewRequester()
    val zipReturnIntoView = BringIntoViewRequester()
}

/** Restore keyboard focus only for the existing Options tool-return route. */
@Composable
private fun rememberLocalToolReturnTargets(
    returnFocusTool: String?,
    pane: LocalPane,
    onReturnFocusConsumed: () -> Unit
): LocalToolReturnTargets {
    val targets = remember { LocalToolReturnTargets() }
    LaunchedEffect(returnFocusTool, pane) {
        val target = when (returnFocusTool) {
            "SEEDING" -> targets.seedingFocus
            "CREATE" -> targets.createFocus
            "ARCHIVES" -> targets.zipFocus
            else -> null
        } ?: return@LaunchedEffect
        // Those tool entry buttons are mounted on Options, not Transfers.
        // A return to a different pane must not steal keyboard focus later.
        if (pane != LocalPane.OPTIONS) {
            onReturnFocusConsumed()
            return@LaunchedEffect
        }
        // Ensure the entry button is laid out and visible before keyboard focus
        // is restored. ZIP review may be far below the fold even when the
        // Options scroll state was retained. A focus request on a detached or
        // offscreen target can otherwise fail silently.
        val intoView = when (returnFocusTool) {
            "SEEDING" -> targets.seedingReturnIntoView
            "CREATE" -> targets.createReturnIntoView
            "ARCHIVES" -> targets.zipReturnIntoView
            else -> null
        }
        repeat(18) {
            androidx.compose.runtime.withFrameNanos { }
            if (intoView != null) runCatching { intoView.bringIntoView() }
            if (runCatching { target.requestFocus() }.getOrDefault(false)) {
                onReturnFocusConsumed()
                return@LaunchedEffect
            }
        }
        // Leave the in-process request pending if the options button never
        // became focusable. A future explicit pane mount can try again.
    }
    return targets
}

private val NOTHING_SENT: String get() = tr("local_engine_screen.nothing_was_sent", " Nothing was sent.")
