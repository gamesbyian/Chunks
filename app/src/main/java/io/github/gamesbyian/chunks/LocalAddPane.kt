package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.ForeignPartialAddPlan
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalDefinitionBinding
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalDeleteDataPreview
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReadback
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReceipt
import io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTrackerRepairOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.canRepairMissingTrackers
import io.github.gamesbyian.chunks.engine.matchesTrackerRepair
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.local.LocalActionState
import io.github.gamesbyian.chunks.local.LocalDeviceSettings
import io.github.gamesbyian.chunks.local.LocalOptionsNavigation
import io.github.gamesbyian.chunks.local.LocalOptionsPane
import io.github.gamesbyian.chunks.local.LocalOptionsRoutes
import io.github.gamesbyian.chunks.local.LocalScrollTargets
import io.github.gamesbyian.chunks.local.LocalSnapshotReviews
import io.github.gamesbyian.chunks.local.LocalSourceRead
import io.github.gamesbyian.chunks.local.LocalToolReturnTargets
import io.github.gamesbyian.chunks.local.rememberLocalOptionsNavigation
import io.github.gamesbyian.chunks.local.rememberLocalToolReturnTargets
import io.github.gamesbyian.chunks.media.TransferMediaController
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentCapabilitySnapshot
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.LocalAddStoragePreflight
import io.github.gamesbyian.chunks.model.LocalBatchLifecycle
import io.github.gamesbyian.chunks.model.LocalQueueFilter
import io.github.gamesbyian.chunks.model.LocalQueueOrder
import io.github.gamesbyian.chunks.model.LocalSearchQuery
import io.github.gamesbyian.chunks.model.ManualCollectionPager
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.TransferSortOrdering
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.model.UniversalAddAdmission
import io.github.gamesbyian.chunks.model.UniversalAddDisplayProjector
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.snapshots.AndroidSnapshotRestoreJournalStore
import io.github.gamesbyian.chunks.snapshots.LocalBep52Restore
import io.github.gamesbyian.chunks.snapshots.LocalInventorySnapshotPanel
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchRecoveryDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchRecoveryReview
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchStoppedRestoreDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchStoppedRestoreReview
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotPriorityRestore
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotRestoreFingerprint
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotRestorePreviewPanel
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotStoppedRestoreDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotStoppedRestoreReview
import io.github.gamesbyian.chunks.snapshots.SnapshotFilePriorities
import io.github.gamesbyian.chunks.snapshots.SnapshotLocalBatchRecoveryV1
import io.github.gamesbyian.chunks.snapshots.SnapshotLocalBatchRestoreV1
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import io.github.gamesbyian.chunks.snapshots.SnapshotRestoreJournalV1
import io.github.gamesbyian.chunks.snapshots.SnapshotRestoreOnceV1
import io.github.gamesbyian.chunks.snapshots.SnapshotRestorePreviewV1
import io.github.gamesbyian.chunks.snapshots.SnapshotSettingsCapture
import io.github.gamesbyian.chunks.snapshots.SnapshotVerifiedTorrentDocumentV1
import io.github.gamesbyian.chunks.snapshots.applyLocalSnapshotAlias
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where the Add pane can send the person, as the screen was given it. */
internal class LocalAddPaneRoutes(
    val onBack: (() -> Unit)?,
    val pane: LocalPane,
    val onDiscover: (() -> Unit)?,
    val isQrSourceOwnerCurrent: () -> Boolean,
    val onOpenOptions: (() -> Unit)?,
    val initialTorrentUri: Uri?,
    val canReviewOnConnectedServer: Boolean,
    val lateCopyTargets: List<ProtocolMoveTarget>,
    val onTorrentConsumed: (Uri) -> Unit,
    val onViewAddTransfer: ((String) -> Unit)?,
    val onPrepareRemoteTorrent: ((ByteArray, PendingLocalAdd?) -> Boolean)?,
    val addDisclosures: UniversalAddDisclosures?,
    val onLeaveAdd: (() -> Unit)?,
    val addDestinationPicker: (@Composable () -> Unit)?,
    val fetchTorrentDocument: (TorrentLinkCheck.Fetchable) -> TorrentLinkResult,
    val localTorrentAddWitness: (String) -> Unit,
    val selectTextSource: (String) -> Unit,
    val localAddCapabilities: () -> EnvironmentCapabilitySnapshot,
    val localAddAvailability: (Boolean) -> EnvironmentAvailability,
    val noteLocalAdmissionRefused: (UniversalAddAdmission.Decision) -> Unit,
    val rememberAdded: (String?, String?, LocalAddNotice?, TorrentIdentity?, Boolean) -> Unit
)

/** The stores, controllers and platform handles the screen already owns. */
internal class LocalAddPaneServices(
    val context: Context,
    val scope: CoroutineScope,
    val finishInOrderStore: FinishInOrderStore,
    val aliasStore: TransferAliasStore,
    val inventory: LocalDeviceInventory,
    val listSettings: LocalTransferListSettings,
    val actions: LocalActionState,
    val originalAddDocument: OriginalAddDocumentState,
    val sourceRead: LocalSourceRead,
    val reviews: LocalSnapshotReviews,
    val localAttemptController: UniversalAddAttemptController,
    val addKeyboard: SoftwareKeyboardController?,
    val focusManager: FocusManager,
    val deviceSettings: LocalDeviceSettings,
    val mediaController: TransferMediaController?,
    val storagePermission: ManagedActivityResultLauncher<Array<String>, Map<String, Boolean>>,
    val picker: ManagedActivityResultLauncher<Array<String>, Uri?>,
    val scrollTargets: LocalScrollTargets,
    val addRequester: BringIntoViewRequester,
    val addFooter: UniversalAddFooterHost,
    val localAddAttemptSession: LocalAddAttemptSession?,
    val addAttemptScope: CoroutineScope?
)

/** Everything the pane reads that changes, still owned by the screen: a write goes where it always did. */
internal class LocalAddPaneState(
    val addAliasState: MutableState<String>?,
    val aliasRevisionState: MutableState<Int>,
    val lastAddedMayCopyLaterState: MutableState<Boolean>,
    val addedOutcomeState: MutableState<String?>,
    val pendingState: MutableState<PendingLocalAdd?>,
    val repairSelectionBusyState: MutableState<Boolean>,
    val repairReviewState: MutableState<Pair<LocalTransferStatus, PendingLocalAdd>?>,
    val addRecoveryState: MutableState<Pair<String, ForeignPartialAddPlan.Offer>?>,
    val useRecoveryState: MutableState<Boolean>,
    val messageState: MutableState<String?>,
    val problemOutcomeState: MutableState<String?>,
    val busyState: MutableState<Boolean>,
    val magnetState: MutableState<String>,
    val addExpandedState: MutableState<Boolean>,
    val finishInOrderDefaultState: MutableState<Boolean>,
    val magnetFinishInOrderState: MutableState<Boolean>,
    val clipboardFilledState: MutableState<String?>,
    val linkFetchingState: MutableState<Boolean>,
    val startAfterAddState: MutableState<Boolean>,
    val automaticArtworkState: MutableState<Boolean>,
    val addFolderDraftState: MutableState<String>,
    val placeResolutionState: MutableState<LocalPlaceResolution?>,
    val placeCheckState: MutableIntState,
    val currentAddPlaceIdState: MutableState<String?>,
    val placeSavingState: MutableState<Boolean>,
    val partialSuffixState: MutableState<String?>,
    val localOptionsSearchState: MutableState<String>
)

/** Values the screen derived for this composition. */
internal class LocalAddPaneView(
    val transfers: List<LocalTransferStatus>,
    val inventoryStale: Boolean,
    val addInventoryReady: Boolean,
    val observedAdd: UnifiedTransferKey?,
    val sourceReading: Boolean,
    val addPlaceResolution: LocalPlaceResolution?,
    val place: LocalDownloadPlace?,
    val destination: File?,
    val proposedAddDestination: File?,
    val addFolderNameInvalid: Boolean,
    val addStorage: LocalAddStoragePreflight?
)

/** The Add presentation of [LocalEngineScreen]: the reviewed source, its choices, the one Add action and its outcome. */
@Composable
internal fun ColumnScope.LocalAddPane(
    routes: LocalAddPaneRoutes,
    services: LocalAddPaneServices,
    state: LocalAddPaneState,
    view: LocalAddPaneView
) {
    val onBack = routes.onBack
    val pane = routes.pane
    val onDiscover = routes.onDiscover
    val isQrSourceOwnerCurrent = routes.isQrSourceOwnerCurrent
    val onOpenOptions = routes.onOpenOptions
    val initialTorrentUri = routes.initialTorrentUri
    val canReviewOnConnectedServer = routes.canReviewOnConnectedServer
    val lateCopyTargets = routes.lateCopyTargets
    val onTorrentConsumed = routes.onTorrentConsumed
    val onViewAddTransfer = routes.onViewAddTransfer
    val onPrepareRemoteTorrent = routes.onPrepareRemoteTorrent
    val addDisclosures = routes.addDisclosures
    val onLeaveAdd = routes.onLeaveAdd
    val addDestinationPicker = routes.addDestinationPicker
    val addAliasState = state.addAliasState
    val localAddAttemptSession = services.localAddAttemptSession
    val addAttemptScope = services.addAttemptScope
    val fetchTorrentDocument = routes.fetchTorrentDocument
    val context = services.context
    val scope = services.scope
    val finishInOrderStore = services.finishInOrderStore
    val aliasStore = services.aliasStore
    var aliasRevision by state.aliasRevisionState
    val inventory = services.inventory
    val transfers = view.transfers
    val inventoryStale = view.inventoryStale
    val addInventoryReady = view.addInventoryReady
    val listSettings = services.listSettings
    var lastAddedMayCopyLater by state.lastAddedMayCopyLaterState
    var addedOutcome by state.addedOutcomeState
    val observedAdd = view.observedAdd
    var pending by state.pendingState
    var repairSelectionBusy by state.repairSelectionBusyState
    var repairReview by state.repairReviewState
    var addRecovery by state.addRecoveryState
    var useRecovery by state.useRecoveryState
    val actions = services.actions
    var message by state.messageState
    var problemOutcome by state.problemOutcomeState
    var busy by state.busyState
    val originalAddDocument = services.originalAddDocument
    var magnet by state.magnetState
    val sourceRead = services.sourceRead
    val sourceReading = view.sourceReading
    val reviews = services.reviews
    val localTorrentAddWitness = routes.localTorrentAddWitness
    val localAttemptController = services.localAttemptController
    val addKeyboard = services.addKeyboard
    val focusManager = services.focusManager
    val selectTextSource = routes.selectTextSource
    var addExpanded by state.addExpandedState
    var finishInOrderDefault by state.finishInOrderDefaultState
    var magnetFinishInOrder by state.magnetFinishInOrderState
    val deviceSettings = services.deviceSettings
    var clipboardFilled by state.clipboardFilledState
    var linkFetching by state.linkFetchingState
    var startAfterAdd by state.startAfterAddState
    var automaticArtwork by state.automaticArtworkState
    val mediaController = services.mediaController
    var addFolderDraft by state.addFolderDraftState
    var placeResolution by state.placeResolutionState
    var placeCheck by state.placeCheckState
    var currentAddPlaceId by state.currentAddPlaceIdState
    var placeSaving by state.placeSavingState
    val storagePermission = services.storagePermission
    val addPlaceResolution = view.addPlaceResolution
    val place = view.place
    val destination = view.destination
    val proposedAddDestination = view.proposedAddDestination
    var partialSuffix by state.partialSuffixState
    val localAddCapabilities = routes.localAddCapabilities
    val localAddAvailability = routes.localAddAvailability
    val noteLocalAdmissionRefused = routes.noteLocalAdmissionRefused
    val addFolderNameInvalid = view.addFolderNameInvalid
    val addStorage = view.addStorage
    val picker = services.picker
    val scrollTargets = services.scrollTargets
    var localOptionsSearch by state.localOptionsSearchState
    val addRequester = services.addRequester
    val addFooter = services.addFooter
    fun rememberAdded(hash: String?, outcome: String?, notice: LocalAddNotice?,
                      identity: TorrentIdentity? = null, mayCopyLater: Boolean = false) =
        routes.rememberAdded(hash, outcome, notice, identity, mayCopyLater)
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
            val preview = add?.preview?.takeIf { magnet.isBlank() }
            val suggestions = remember(preview, addPlaceResolution, transfers, inventoryStale) {
                if (inventoryStale) emptySet() else localEpisodePlaceSuggestions(preview, addPlaceResolution, transfers)
            }
            LocalAddPlaceShortcutsPicker(
                resolution = addPlaceResolution,
                enabled = !busy && !inventoryStale && !placeSaving &&
                    localAddAttemptSession?.attemptedTicket == null,
                defaultResolution = placeResolution,
                suggestedPlaces = suggestions,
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
            LocalSavingNotice(inventory.savingProblem)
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
}
