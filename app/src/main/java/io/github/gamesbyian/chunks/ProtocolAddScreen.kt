package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import androidx.activity.compose.rememberLauncherForActivityResult
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentMagnet
import io.github.gamesbyian.chunks.rpc.receiptHash
import io.github.gamesbyian.chunks.model.UniversalAddIntent
import io.github.gamesbyian.chunks.model.UniversalAddPlace
import io.github.gamesbyian.chunks.model.UniversalAddTarget
import io.github.gamesbyian.chunks.model.UniversalAddSource
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.UniversalAddCoordinator
import io.github.gamesbyian.chunks.model.UniversalAddRun
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BiglyBtAddPlan
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientHashes
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientOperations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One frozen Add attempt for a Transmission / qBittorrent / Deluge profile.
 * Held by the caller above navigation; an attempted Add is never replayed.
 */
internal class ProtocolAddAttempt {
    var attemptedHash by mutableStateOf<String?>(null)
        private set
    var outcome by mutableStateOf<ClientOperationOutcome?>(null)
        internal set
    var profileId: String? = null
        private set

    val busy: Boolean get() = attemptedHash != null && outcome == null

    // The displayed source can change after a write, including via Android
    // Share. Remember *which exact draft* was submitted, without retaining a
    // second plaintext magnet/passkey or serializing private metainfo.
    private var submittedTextDigest: ByteArray? = null
    private var submittedFile: PendingLocalAdd? = null
    private var submittedFileDigest: ByteArray? = null
    private fun digest(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun textDigest(value: String) = digest(value.toByteArray(Charsets.UTF_8))

    internal fun submittedTextStillSelected(current: String): Boolean =
        submittedTextDigest?.let { java.security.MessageDigest.isEqual(it, textDigest(current)) } == true

    internal fun submittedFileStillSelected(current: PendingLocalAdd?): Boolean =
        current != null && current === submittedFile && submittedFileDigest?.let {
            java.security.MessageDigest.isEqual(it, digest(current.bytes))
        } == true

    internal fun submittedDraftStillSelected(currentText: String, currentFile: PendingLocalAdd?): Boolean =
        submittedTextStillSelected(currentText) &&
            if (submittedFile == null) currentFile == null else submittedFileStillSelected(currentFile)

    private fun discardSubmittedDraftFingerprint() {
        submittedTextDigest = null
        submittedFile = null
        submittedFileDigest = null
    }

    /** Claims the single submission; false when another attempt owns it. */
    fun claim(profile: String, hash: String,
        sourceText: String = "", reviewedFile: PendingLocalAdd? = null): Boolean {
        if (busy) return false
        attemptedHash = hash
        profileId = profile
        outcome = null
        submittedTextDigest = textDigest(sourceText)
        submittedFile = reviewedFile
        submittedFileDigest = reviewedFile?.let { digest(it.bytes) }
        return true
    }

    /** A claim that never reached the write boundary (admission refused after the claim). */
    fun releaseUnwritten(profile: String, hash: String) {
        // Identical hashes on two clients do not grant cross-account authority:
        // only the holder of this *unwritten* claim may release the latch.
        if (profileId == profile && attemptedHash == hash && outcome == null) {
            attemptedHash = null
            profileId = null
            discardSubmittedDraftFingerprint()
        }
    }

    // The shared Universal Add review → approval → one-ticket fence, one per exact client.
    private val coordinators = mutableMapOf<String, io.github.gamesbyian.chunks.model.UniversalAddCoordinator>()
    fun coordinator(profile: String) =
        coordinators.getOrPut(profile) { io.github.gamesbyian.chunks.model.UniversalAddCoordinator() }

    /** The latest read-only Check status result, in fixed app vocabulary. */
    var checkNote by mutableStateOf<String?>(null)
    /** What the pre-Start order setup reported for this attempt. */
    var orderNote by mutableStateOf<String?>(null)
        internal set

    /** The fixed admission reason when an Add was refused before any write; null otherwise. */
    var admissionRefusal by mutableStateOf<String?>(null)
        internal set

    /** Keep/Archive/Delete frozen with the Add click; only a verified NEW job may act on it. */
    internal var frozenOriginal: RemoteAddSession.FrozenOriginalHandling? = null
    val originalDocument = OriginalAddDocumentState()
    var originalDeletion: OriginalDeletionRequest? by originalDocument::deletion
        internal set
    var originalNote: String? by originalDocument::note
        internal set

    fun canStartAnother(profile: String): Boolean {
        if (busy || profileId != profile || originalDeletion != null) return false
        return when (coordinator(profile).phase) {
            UniversalAddCoordinator.Phase.VERIFIED,
            UniversalAddCoordinator.Phase.SESSION_CONFIRMED,
            UniversalAddCoordinator.Phase.JOB_CONFIRMED_START_UNVERIFIED -> true
            UniversalAddCoordinator.Phase.REVIEWED -> outcome is ClientOperationOutcome.Refused
            else -> false
        }
    }

    fun clearSettled(profile: String): Boolean {
        if (!canStartAnother(profile)) return false
        val coordinator = coordinator(profile)
        coordinator.finishVerified() || coordinator.acknowledgeExactSession() || coordinator.acknowledgeObservedJob()
        attemptedHash = null
        outcome = null
        profileId = null
        admissionRefusal = null
        checkNote = null
        orderNote = null
        frozenOriginal = null
        originalNote = null
        discardSubmittedDraftFingerprint()
        return true
    }

}

/**
 * Source-first review for a remote protocol client: the same draft magnet or
 * reviewed .torrent as every other Add, the client's own default folder (or
 * an exact absolute folder), and the shared Start choice. Submission is one
 * [ClientOperations.add]: exact-absence precondition, ONE write, exact
 * readback of registration, folder and stopped/started state.
 */
@Composable
internal fun ProtocolAddScreen(
    profileId: String,
    clientLabel: String,
    createOperations: () -> ClientOperations,
    destinationPicker: @Composable () -> Unit,
    sourceDraft: MutableState<String>,
    reviewedTorrent: MutableState<PendingLocalAdd?>,
    startState: MutableState<Boolean>,
    artworkState: MutableState<Boolean>? = null,
    disclosures: UniversalAddDisclosures? = null,
    onBack: (() -> Unit)? = null,
    onDiscover: (() -> Unit)? = null,
    attempt: ProtocolAddAttempt,
    attemptScope: CoroutineScope,
    onViewTransfer: (String) -> Unit,
    /** The app-owned Add lifecycle owner; a standalone screen uses its own. */
    attemptController: UniversalAddAttemptController? = null,
    /** HTTPS .torrent links are fetched and validated on this device, never by the client. */
    fetchTorrentLink: (suspend (TorrentLinkCheck.Fetchable) -> TorrentLinkResult)? = null,
    /** The shared Add draft's optional Chunks display name (the destination picker edits it). */
    aliasState: MutableState<String>? = null,
    externalSourceReading: Boolean = false,
    /** Live Add route and exact credential revision that owns this form. */
    isSourceOwnerCurrent: () -> Boolean = { true },
    /**
     * Saves a Chunks-only display name for a verified NEW exact registration under this
     * exact profile's alias scope; never overwrites an existing name, never calls the client.
     */
    saveVerifiedAlias: ((hash: String, alias: String) -> Boolean)? = null,
    /** Device-only shortcuts for the verified saved client principal, if one owns this form. */
    placeShortcutScope: String? = null
) {
    val controller = attemptController ?: remember(attemptScope) { UniversalAddAttemptController { attemptScope } }
    val context = LocalContext.current
    val sourceScope = rememberCoroutineScope()
    val currentExternalRead = rememberUpdatedState(externalSourceReading)
    val environment = intentEnvironment(profileId)
    controller.observationRevision(environment)
    val mediaController = io.github.gamesbyian.chunks.media.LocalTransferMediaController.current
    val artworkHolder = artworkState ?: remember(profileId) { mutableStateOf(true) }
    var automaticArtwork by artworkHolder
    val operations = remember(profileId, createOperations) { createOperations() }
    var session by remember(operations) { mutableStateOf<ClientSessionInfo?>(null) }
    var probe by remember(operations) { mutableStateOf(0) }
    val currentOwner = rememberUpdatedState(isSourceOwnerCurrent)
    val currentOperations = rememberUpdatedState(operations)
    var sessionError by remember(operations) { mutableStateOf<String?>(null) }
    var customFolder by remember(operations) { mutableStateOf("") }
    val qbit = operations.client as? QBittorrentClient
    val pausedBigly = operations.client is BiglyBtRpc.AddClient
    var useCustom by remember(operations) { mutableStateOf(pausedBigly) }
    val placeOwner = RemoteAddPlaceCopyOwner(operations) { isSourceOwnerCurrent() }
    val shortcutStore = remember(context, placeShortcutScope) {
        placeShortcutScope?.let { RecentRemotePlaceStore(context) { path ->
            runCatching { ClientHashes.requireDirectory(path) }.isSuccess
        } }
    }
    var folderShortcutRevision by remember(operations) { mutableStateOf(0) }
    var recentFolders by remember(operations, placeShortcutScope, placeOwner.generation) { mutableStateOf<List<String>>(emptyList()) }
    var favoriteFolder by remember(operations, placeShortcutScope, placeOwner.generation) { mutableStateOf<String?>(null) }
    var showFolderShortcuts by remember(operations) { mutableStateOf(false) }
    LaunchedEffect(operations, placeShortcutScope, folderShortcutRevision, placeOwner.generation) {
        val shortcutScope = placeShortcutScope ?: return@LaunchedEffect
        val store = shortcutStore ?: return@LaunchedEffect
        val (recent, favorite) = withContext(Dispatchers.IO) {
            store.places(shortcutScope) to store.pinned(shortcutScope)
        }
        if (placeOwner.current()) {
            recentFolders = recent
            favoriteFolder = favorite
        }
    }
    var fileError by remember { mutableStateOf<String?>(null) }
    var readingTorrent by remember { mutableStateOf(false) }
    var linkFetching by remember { mutableStateOf(false) }
    var documentSelection by remember(profileId) { mutableStateOf<ProtocolAddSourceSelection?>(null) }
    fun sourceSelection(matchMagnet: Boolean = false) =
        ProtocolAddSourceSelection(sourceDraft.value, reviewedTorrent.value, matchMagnet) {
            currentOperations.value === operations && isSourceOwnerCurrent() && currentOwner.value()
        }
    fun stillSelected(witness: ProtocolAddSourceSelection): Boolean =
        witness.isOwnerCurrent() && !attempt.busy && !currentExternalRead.value &&
            witness.text == sourceDraft.value && witness.torrent === reviewedTorrent.value


    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(operations, probe, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (session != null) return@repeatOnLifecycle
            // A client that can't be reached for now is tried again, like a remembered rTorrent account. Reads only.
            ReconnectPolicy.repeat {
                if (!currentOwner.value()) return@repeat false
                try {
                    val observed = kotlinx.coroutines.withTimeoutOrNull(60_000) {
                        operations.session(refresh = probe > 0 || sessionError != null)
                    }
                    if (!currentOwner.value()) return@repeat false
                    if (observed == null) sessionError = tr("protocol_add_screen.the_connection_check_timed_out",
                        "The connection check timed out.")
                    else { session = observed; sessionError = null }
                    observed == null
                } catch (cancel: CancellationException) {
                    if (cancel !is kotlinx.coroutines.TimeoutCancellationException) throw cancel
                    if (currentOwner.value()) sessionError = tr("protocol_add_screen.the_connection_check_timed_out",
                        "The connection check timed out.")
                    true
                } catch (failure: Exception) {
                    if (currentOwner.value()) sessionError = if (pausedBigly)
                        tr("protocol_add_screen.check_the_connection_chunks_can_add_to",
                            "Check the connection. Chunks can add to BiglyBT while it lists only public v1 jobs with complete " +
                            "metadata.")
                    else RemoteProtocolConnect.explain(failure)
                    ReconnectPolicy.passing(failure)
                }
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val witness = documentSelection
        documentSelection = null
        if (uri == null || witness == null || !stillSelected(witness)) return@rememberLauncherForActivityResult
        readingTorrent = true
        sourceScope.launch {
            val read = try {
                if (witness.matchMagnet) {
                    requireNotNull(qbit)
                    val selected = SharedTorrentDocument.readPickedCandidate(context.contentResolver, uri) { stillSelected(witness) }
                    withContext(Dispatchers.Default) {
                        val bytes = requireNotNull(QBittorrentMagnet.matchPublicDocument(witness.text.trim(), selected))
                        PendingLocalAdd(io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewLocalFile(bytes), bytes)
                    }
                } else if (qbit != null) SharedTorrentDocument.readPickedLocal(context.contentResolver, uri) { stillSelected(witness) }
                else {
                    val reviewed = SharedTorrentDocument.read(context.contentResolver, uri)
                    PendingLocalAdd(reviewed.preview, reviewed.bytes, uri)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (stillSelected(witness)) fileError = if (witness.matchMagnet)
                    tr("protocol_add_screen.could_not_verify_a_supported_public_document",
                        "Could not verify a supported public document against every topic. The magnet is unchanged.")
                else tr("protocol_add_screen.this_document_could_not_be_read_as",
                    "This document could not be read as a supported .torrent file.")
                return@launch
            } finally {
                readingTorrent = false
            }
            if (!stillSelected(witness)) return@launch
            if (qbit == null && read.preview.v2InfoHash != null) fileError = SharedTorrentDocument.REMOTE_HYBRID_REFUSED
            else { reviewedTorrent.value = read; sourceDraft.value = ""; fileError = null }
        }
    }

    val draft = sourceDraft.value.trim()
    val torrent = reviewedTorrent.value
    val fullDocument = torrent?.takeIf { qbit != null && draft.isEmpty() && it.preview.v2InfoHash != null }
    val topics = fullDocument?.preview?.identity ?: remember(qbit, draft) { if (qbit == null) null else QBittorrentMagnet.parse(draft) }
    val magnetCheck = remember(draft) { MagnetDraftCheck.inspect(draft) }
    val source: ClientAddSource? = remember(draft, torrent, magnetCheck, qbit) {
        when {
            qbit != null && magnetCheck is MagnetDraftCheck.Valid &&
                io.github.gamesbyian.chunks.model.TorrentMagnetTopics.parse(magnetCheck.normalized).btmh != null -> null
            magnetCheck is MagnetDraftCheck.Valid ->
                runCatching { ClientAddSource.Magnet(magnetCheck.normalized) }.getOrNull()
            draft.isEmpty() && torrent != null && torrent.preview.v2InfoHash == null -> runCatching { ClientAddSource.TorrentFile(torrent.bytes) }.getOrNull()
            else -> null
        }
    }
    // Keep/Archive/Delete applies only to the person's own document behind the reviewed bytes.
    val pausedAria = operations.client is Aria2Rpc.AddClient
    val originalDocument = torrent?.originalDocument?.takeIf { draft.isEmpty() }
    val originalPolicy = rememberUniversalAddOriginalPolicy(originalDocument, torrent)
    val originalHandling = originalPolicy?.handling
    val originalDeletable = originalPolicy?.deletable == true
    val folder = if (!useCustom) null else if (pausedAria || topics != null) customFolder else customFolder.trim()
    val defaultFolder = session?.defaultDownloadDirectory?.let { directory ->
        runCatching { ClientHashes.requireDirectory(directory) }.getOrNull()
    }
    val canFetchMetadata = topics != null && fullDocument == null && session?.version in QBittorrentClient.fullIdentityVersions
    val lookupCredentials = RemoteCredentialLock.capture()
    val lookupPolicy = TransferPrivacyPolicyStore.revision
    val lookupLifecycle = TransferPrivacyRuntime.lifecycleRevision
    fun lookupCurrent() = RemoteCredentialLock.current(lookupCredentials) &&
        lookupPolicy == TransferPrivacyPolicyStore.revision && lookupLifecycle == TransferPrivacyRuntime.lifecycleRevision
    val metadataChoice = remember(operations, draft, folder, defaultFolder, canFetchMetadata,
        lookupCredentials, lookupPolicy, lookupLifecycle) {
        mutableStateOf(false)
    }
    val stopOnMetadata = canFetchMetadata && metadataChoice.value
    val currentMetadataChoice = rememberUpdatedState(metadataChoice)
    val folderValid = if (folder == null) defaultFolder != null
        else if (pausedAria) Aria2Rpc.validAddFolder(folder)
        else if (topics != null) QBittorrentMagnet.validFolder(folder)
        else runCatching { ClientHashes.requireDirectory(folder) }.isSuccess
    // The one engine-neutral capability descriptor decides what this form offers.
    val capabilities = UniversalAddClientCapabilities.protocol(session)
    val biglyDocument = remember(source, pausedBigly) {
        if (pausedBigly && source is ClientAddSource.TorrentFile) BiglyBtAddPlan.document(source) else null
    }
    val biglyPlan = biglyDocument?.invoke(folder)
    val sourceRefusal = when {
        topics != null -> when {
            fullDocument?.proposedFiles != null -> tr("protocol_add_screen.choose_the_document_again_without_pending_file",
                "Choose the document again without pending file choices.")
            session?.version !in QBittorrentClient.fullIdentityVersions -> tr("protocol_add_screen.use_qbittorrent_for_this_source",
                "Use qBittorrent {fullIDENTITYVERSIONSTEXT} for this source.",
                QBittorrentClient.FULL_IDENTITY_VERSIONS_TEXT)
            fullDocument != null && startState.value -> tr("protocol_add_screen.turn_off_start_to_add_this_document",
                "Turn off Start to add this document stopped.")
            startState.value -> tr("protocol_add_screen.turn_off_start_to_register_this_magnet",
                "Turn off Start to register this magnet stopped.")
            fullDocument == null && !aliasState?.value.isNullOrBlank() -> tr("protocol_add_screen.clear_the_chunks_display_name_before_registering",
                "Clear the Chunks display name before registering a v2 magnet.")
            else -> capabilities.refusal(fullDocument == null, false, clientLabel)
        }
        qbit != null && source == null && magnetCheck is MagnetDraftCheck.Valid ->
            tr("protocol_add_screen.use_a_v2_magnet_with_only_exact",
                "Use a v2 magnet with only exact topics, a display name and trackers.")
        pausedBigly && source != null -> when {
            source !is ClientAddSource.TorrentFile -> tr("protocol_add_screen.biglybt_needs_a_reviewed_public_v1_torrent",
                "BiglyBT needs a reviewed public v1 .torrent.")
            biglyPlan == null -> tr("protocol_add_screen.check_the_absolute_folder_and_document_biglybt",
                "Check the absolute folder and document. BiglyBT takes no padding files, names with a double quote or hidden " +
                "characters, or extra client fields here.")
            else -> null
        }
        pausedAria && source is ClientAddSource.Magnet -> Aria2Rpc.magnetRefusal(source)
            ?: capabilities.refusal(true, startState.value, clientLabel)
        pausedAria && source is ClientAddSource.TorrentFile -> Aria2Rpc.addRefusal(source)
        else -> source?.let {
            capabilities.refusal(isMagnet = it is ClientAddSource.Magnet,
                startNow = startState.value, clientLabel = clientLabel)
        }
    }
    val supported = (source != null || topics != null) && sourceRefusal == null
    // Files to download: the same shared component and reviewed-layout rule as
    // every Add; skips belong only to the exact reviewed .torrent identity.
    val layout = remember(torrent) {
        (torrent?.preview as? io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview)?.let {
            runCatching { AddFileChoices.declared(it) }.getOrNull()
        }
    }.takeIf { draft.isEmpty() && fullDocument == null }
    var skipped by remember(torrent?.preview?.infoHashV1) { mutableStateOf<Set<Int>>(emptySet()) }
    // Reviewed Low/High per wanted file, for exactly this reviewed identity.
    var levels by remember(torrent?.preview?.infoHashV1) {
        mutableStateOf<Map<Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority>>(emptyMap())
    }
    var fileChoiceOpen by remember(torrent?.preview?.infoHashV1) { mutableStateOf(false) }
    val canChooseFiles = capabilities.fileChoices
    val chosenSkips = if (layout != null && canChooseFiles) skipped.filter { i -> layout.any { it.index == i } }.toSet()
        else emptySet()
    val noFileChosen = layout != null && layout.none { it.index !in chosenSkips }
    // Finish in Order manages every file's priority, so it needs a reviewed multi-file document and no own choices.
    val orderStore = remember(profileId) {
        FinishInOrderStore(context, FinishInOrderScopes.protocol(profileId))
    }
    var orderDefault by remember(orderStore) { mutableStateOf(orderStore.defaultForNewAdds()) }
    val orderCategory = remember(torrent) {
        FinishOrderCategory.of(torrent?.preview as? io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview)
    }
    var finishInOrder by androidx.compose.runtime.saveable.rememberSaveable(profileId, torrent?.preview?.identity?.storedIdentity()) {
        mutableStateOf(orderStore.forReview(orderCategory, orderDefault))
    }
    val orderFits = capabilities.finishInOrderAtAdd &&
        if (fullDocument != null) fullDocument.preview.fileCount >= 2
        else source is ClientAddSource.TorrentFile && (layout?.size ?: 0) >= 2
    val orderOffered = orderFits && chosenSkips.isEmpty() && levels.isEmpty()
    var arrangedOrder by androidx.compose.runtime.saveable.rememberSaveable(profileId, torrent?.preview?.identity?.storedIdentity()) {
        mutableStateOf<String?>(null)
    }
    val orderLaterOffered = capabilities.finishInOrderAtAdd && fullDocument == null &&
        (source is ClientAddSource.Magnet || topics != null)
    var orderLater by androidx.compose.runtime.saveable.rememberSaveable(profileId, sourceDraft.value) {
        mutableStateOf(orderDefault)
    }
    // A v2 or hybrid job keeps its rule under the complete identity its registration reports.
    val seedingEnvironment = io.github.gamesbyian.chunks.seeding.RemoteSeeding.protocolEnvironment(profileId)
    var seedingRule by androidx.compose.runtime.saveable.rememberSaveable(profileId, sourceDraft.value,
        torrent?.preview?.identity?.storedIdentity()) { mutableStateOf<String?>(null) }
    val chosenLabel = androidx.compose.runtime.saveable.rememberSaveable(profileId, sourceDraft.value,
        torrent?.preview?.identity?.storedIdentity()) { mutableStateOf("") }
    val seedingRuleOffered = capabilities.seedingRuleAtAdd && (topics != null ||
        source != null && torrent?.preview?.v2InfoHash == null)
    // aria2 receives the limits with the Add and enforces them itself, so they are read before the click.
    val nativeSeeding by androidx.compose.runtime.produceState<Pair<String, io.github.gamesbyian.chunks.rpc.ClientSeedingLimits?>?>(
        null, seedingRule, seedingEnvironment, pausedAria) {
        value = seedingRule?.takeIf { pausedAria }?.let { rule ->
            rule to withContext(Dispatchers.IO) {
                io.github.gamesbyian.chunks.seeding.SeedingAddChoice.nativeLimits(context.applicationContext, seedingEnvironment, rule)
            }
        }
    }
    val mine = attempt.profileId == null || attempt.profileId == profileId
    // An unresolved earlier write on this client (uncertain, readback pending, Start
    // unverified) blocks a new Add until the person dismisses it: never a blind retry.
    // A session found by Check status also needs the person's acknowledgement first.
    val unresolved = attempt.coordinator(profileId).phase.needsResolution
    val unavailable = ProtocolAddAvailability.unavailableReason(
        hasSession = session != null, sessionProblem = sessionError != null,
        hasSource = source != null || topics != null, refusal = sourceRefusal, supported = supported,
        folderValid = folderValid, attemptBusy = attempt.busy, mine = mine,
        aliasValid = validUniversalAddAlias(aliasState?.value.orEmpty()), unresolved = unresolved,
        externalSourceReading = externalSourceReading, readingTorrent = readingTorrent || documentSelection != null,
        linkFetching = linkFetching, originalDeletionPending = attempt.originalDeletion != null,
        noFileChosen = noFileChosen)
    val canSubmit = unavailable == null

    fun chooseDocument(matchMagnet: Boolean) {
        if (!currentOwner.value() || !isSourceOwnerCurrent() || sourceDraft.value.trim() != draft ||
            reviewedTorrent.value !== torrent || documentSelection != null || attempt.busy || unresolved ||
            readingTorrent || linkFetching || currentExternalRead.value) return
        documentSelection = sourceSelection(matchMagnet)
        try {
            picker.launch(arrayOf("application/x-bittorrent", "application/octet-stream", "*/*"))
        } catch (_: android.content.ActivityNotFoundException) {
            documentSelection = null
            fileError = tr("common.no_document_picker_is_available", "No document picker is available.")
        }
    }

    UniversalAddForm(
        capabilities = capabilities,
        bodyTag = ChunksSemantics.ADD_BODY_PROTOCOL,
        displayName = aliasState,
        statusKey = attempt.takeIf { it.busy || it.profileId == profileId }
            ?.let { listOf(it.busy, it.outcome, it.admissionRefusal) }?.takeIf { it != listOf(false, null, null) },
        chosen = run {
            val canChange = !attempt.busy && !unresolved && !readingTorrent && !linkFetching && !externalSourceReading
            when {
                torrent != null && draft.isEmpty() && (source != null || topics != null) -> UniversalAddChosen.torrent(torrent,
                    torrent.preview.name, torrent.preview.sizeBytes, torrent.preview.fileCount, canChange)
                torrent == null && (source is ClientAddSource.Magnet || topics != null) ->
                    UniversalAddChosen.magnet(draft, (magnetCheck as? MagnetDraftCheck.Valid)?.displayName, canChange)
                else -> null
            }
        },
        source = {
        UniversalAddSourceSection(
            text = sourceDraft.value, reportedTopics = topics.takeIf { fullDocument == null },
            onDiscover = onDiscover,
            // A complete magnet replaces a reviewed .torrent; a typed link keeps it until fetched.
            onTextChange = { value ->
                sourceDraft.value = value
                if (MagnetDraftCheck.inspect(value.trim()) is MagnetDraftCheck.Valid ||
                    qbit != null && QBittorrentMagnet.parse(value.trim()) != null) reviewedTorrent.value = null
            },
            enabled = !attempt.busy && !unresolved && !linkFetching && !externalSourceReading,
            onOpenTorrent = { chooseDocument(matchMagnet = false) },
            readingTorrent = readingTorrent,
            linkFetching = linkFetching,
            onFetchLink = fetch@{ link ->
                val witness = sourceSelection()
                if (!stillSelected(witness) || unresolved || linkFetching || readingTorrent ||
                    witness.text.trim() != link.uri.toString()) return@fetch
                linkFetching = true
                sourceScope.launch {
                    try {
                        if (!stillSelected(witness)) return@launch
                        val fetched = fetchTorrentLink?.invoke(link) ?: withContext(Dispatchers.IO) {
                            TorrentLinkFetcher().fetch(link, qBittorrentDocument = qbit != null)
                        }
                        when (val result = fetched) {
                            is TorrentLinkResult.Fetched -> if (stillSelected(witness) && qbit == null && result.preview.v2InfoHash != null) {
                                fileError = SharedTorrentDocument.REMOTE_HYBRID_REFUSED
                            } else if (stillSelected(witness)) {
                                // Downloaded and validated on this device; a fetched link has no
                                // deletable or archivable original.
                                reviewedTorrent.value = PendingLocalAdd(result.preview, result.bytes, proposedFiles = result.proposedFiles)
                                sourceDraft.value = ""
                                fileError = null
                            } else if (witness.isOwnerCurrent()) {
                                fileError = tr("common.the_draft_changed_while_fetching_the_current",
                                    "The draft changed while fetching. The current source was kept.")
                            }
                            is TorrentLinkResult.Refused -> if (stillSelected(witness))
                                fileError = result.message
                        }
                    } finally { linkFetching = false }
                }
            },
            onNothingToPaste = { fileError = UniversalAddSourceText.NOTHING_TO_PASTE },
            captureQrSource = {
                val witness = sourceSelection()
                val stillCurrent = { stillSelected(witness) && !unresolved && !linkFetching && !readingTorrent }
                stillCurrent
            },
            textIsSelectedSource = draft.isNotEmpty() || torrent == null
        )
        torrent?.takeIf { draft.isEmpty() && source == null && topics == null }?.let {
            Text(tr("protocol_add_screen.using_file_s",
                "Using {previewName} · {fileCount} file(s)",
                it.preview.name, it.preview.fileCount.coerceAtLeast(1)),
                style = MaterialTheme.typography.bodyMedium)
        }
        },
        destination = {
            destinationPicker()
            sessionError?.let {
                Text(tr("protocol_add_screen.is_unavailable", "{clientLabel} is unavailable: {value}", clientLabel, it), color = ChunksColors.Yellow)
                OutlinedButton(enabled = !attempt.busy && mine && !unresolved,
                    modifier = Modifier.heightIn(min = 48.dp), onClick = {
                        if (sessionError != null && !attempt.busy && currentOwner.value()) {
                            sessionError = null
                            probe++
                        }
                    }) { Text(tr("protocol_add_screen.check_connection_again", "Check connection again")) }
            }
        },
        warnings = {
        (fileError ?: SharedTorrentDocument.REMOTE_HYBRID_REFUSED.takeIf { qbit == null && torrent?.preview?.v2InfoHash != null })
            ?.let { SelectableMessage(it, color = MaterialTheme.colorScheme.error) }
        if (session != null && sourceRefusal != null) Text(sourceRefusal,
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.Yellow)
        if ((pausedBigly || pausedAria || topics != null) && (source != null || topics != null))
            Text(tr("protocol_add_screen.chunks_cant_look_for_existing_files_on",
                "Chunks can't look for existing files on {clientLabel}. Check its folder first.",
                clientLabel),
                style = MaterialTheme.typography.bodySmall)
        },
        place = when {
            useCustom && customFolder.isBlank() -> UniversalAddPlaceLine(tr("protocol_add_screen.enter_a_folder_on",
                "Enter a folder on {clientLabel}",
                clientLabel), problem = true)
            useCustom -> UniversalAddPlaceLine(customFolder, problem = !folderValid)
            sessionError != null -> UniversalAddPlaceLine(tr("protocol_add_screen.default_folder_unavailable", "Default folder unavailable"))
            defaultFolder != null -> UniversalAddPlaceLine("$defaultFolder (default)")
            session != null -> UniversalAddPlaceLine(tr("protocol_add_screen.s_default_folder_could_not_be_confirmed",
                "{clientLabel}'s default folder could not be confirmed",
                clientLabel),
                problem = capabilities.customFolder)
            else -> UniversalAddPlaceLine(tr("protocol_add_screen.checking_s_default_folder",
                "Checking {clientLabel}'s default folder…",
                clientLabel))
        },
        changePlace = {
        if (capabilities.customFolder && session != null && !attempt.busy && mine && !unresolved && placeOwner.current()) {
            val preview = torrent?.preview?.takeIf { draft.isBlank() }
            val suggestions = remember(preview, folder, defaultFolder, favoriteFolder, recentFolders) {
                AddFolderSuggestions.rank(preview, folder ?: defaultFolder, favoriteFolder, recentFolders)
            }
            SuggestedRemoteAddFolders(suggestions, placeOwner, Triple(folder, draft, preview),
                verify = if (session?.browsesDirectories == true) ({ path ->
                    val parent = parentFolder(path)
                    parent != null && path in operations.client.childDirectories(parent)
                }) else null) { path ->
                if (placeOwner.current() && !attempt.busy && mine && !unresolved) {
                    customFolder = path
                    useCustom = true
                    disclosures?.place?.value = false
                }
            }
        }
        if (capabilities.customFolder || useCustom) OutlinedTextField(
            value = if (useCustom) customFolder else "",
            onValueChange = { customFolder = it; useCustom = pausedBigly || it.isNotEmpty() },
            label = { Text(tr("protocol_add_screen.absolute_folder_on", "Absolute folder on {clientLabel}", clientLabel)) },
            supportingText = if (pausedBigly) null else { { Text(tr("protocol_add_screen.leave_blank_for_the_default_folder",
                "Leave blank for the default folder.")) } },
            isError = useCustom && !folderValid, singleLine = true, enabled = !attempt.busy,
            modifier = Modifier.fillMaxWidth()
        ) else Text(tr("protocol_add_screen.saves_to_its_own_default_folder", "{clientLabel} saves to its own default folder.", clientLabel), style = MaterialTheme.typography.bodySmall)
        ResponsiveActionGroup(maxColumns = 2) { cell ->
            if (useCustom && !pausedBigly) OutlinedButton(onClick = { useCustom = false }, enabled = !attempt.busy,
                modifier = cell) { Text(tr("common.use_default", "Use default")) }
            if (capabilities.customFolder && defaultFolder != null &&
                protocolFolderSeed(if (useCustom) customFolder else "", defaultFolder) != null) OutlinedButton(
                enabled = !attempt.busy && mine && !unresolved, modifier = cell, onClick = {
                    if (placeOwner.current() && !attempt.busy && mine && !unresolved)
                        protocolFolderSeed(if (useCustom) customFolder else "", defaultFolder)?.let {
                            customFolder = it
                            useCustom = true
                        }
                }) { Text(tr("protocol_add_screen.edit_default_path", "Edit default path")) }
            if (!useCustom && defaultFolder != null)
                CopyRemoteAddDefaultPath(defaultFolder, placeOwner, !attempt.busy && mine && !unresolved, cell)
        }
        if (capabilities.customFolder && session != null && mine && !attempt.busy && !unresolved &&
            operations.client.kind in setOf(io.github.gamesbyian.chunks.rpc.TorrentClientKind.TRANSMISSION,
                io.github.gamesbyian.chunks.rpc.TorrentClientKind.QBITTORRENT,
                io.github.gamesbyian.chunks.rpc.TorrentClientKind.DELUGE,
                io.github.gamesbyian.chunks.rpc.TorrentClientKind.ARIA2,
                io.github.gamesbyian.chunks.rpc.TorrentClientKind.BIGLYBT)) {
            ReportedAddFolders(placeOwner, read = { operations.client.transferFolders() }) {
                if (placeOwner.current() && mine && !attempt.busy && !unresolved) { customFolder = it; useCustom = true }
            }
        }
        if (capabilities.customFolder && session?.browsesDirectories == true && mine &&
            !attempt.busy && !unresolved) {
            BrowseAddFolders(placeOwner, start = folder?.takeIf { it.isNotEmpty() && folderValid } ?: defaultFolder ?: "/",
                read = { operations.client.childDirectories(it) }) {
                if (placeOwner.current() && mine && !attempt.busy && !unresolved) { customFolder = it; useCustom = true }
            }
        }
        if (capabilities.customFolder && placeShortcutScope != null && shortcutStore != null &&
            (recentFolders.isNotEmpty() || favoriteFolder != null)) {
            OutlinedButton(onClick = { if (placeOwner.current()) showFolderShortcuts = !showFolderShortcuts },
                enabled = !attempt.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (showFolderShortcuts) tr("protocol_add_screen.hide_recent_and_pinned", "Hide recent and pinned") else tr("protocol_add_screen.recent_and_pinned_folders",
                    "Recent and pinned folders"))
            }
            if (showFolderShortcuts) RemoteAddFolderText(recentFolders, emptyList(), placeOwner,
                available = !attempt.busy, pinned = favoriteFolder) {
                fun choose(path: String) {
                    if (!placeOwner.current() || attempt.busy) return
                    customFolder = path
                    useCustom = true
                }
                RemotePlaceFavorite(favoriteFolder, folder?.takeIf { it in recentFolders }, !attempt.busy, placeOwner,
                    onChange = { expected, path, authorized ->
                        val saved = withContext(Dispatchers.IO) {
                            shortcutStore.replacePin(placeShortcutScope, expected, path, authorized)
                        }
                        if (saved && placeOwner.current()) folderShortcutRevision++
                        saved
                    }, onChoose = ::choose)
                if (recentFolders.isNotEmpty()) RecentRemotePlaces(recentFolders, !attempt.busy, onClear = {
                    val cleared = withContext(Dispatchers.IO) {
                        shortcutStore.clearRecent(placeShortcutScope, placeOwner.current)
                    }
                    if (cleared && placeOwner.current()) folderShortcutRevision++
                    cleared
                }, onChoose = ::choose)
            }
        }
        },
        start = UniversalAddToggle(startState.value, !attempt.busy) { startState.value = it },
        files = { options ->
        if (layout != null && options.fileChoices) AddFileChoice(
            files = layout, skipped = chosenSkips, expanded = fileChoiceOpen, snapshotSource = torrent, enabled = !attempt.busy,
            onExpanded = { fileChoiceOpen = it },
            // Only the levels this exact client stores (never a silent Low → Normal).
            priorityLevels = listOf(io.github.gamesbyian.chunks.rpc.ClientFilePriority.HIGH,
                io.github.gamesbyian.chunks.rpc.ClientFilePriority.LOW)
                .filter { it in options.priorityLevels },
            priorities = levels.filterKeys { it !in chosenSkips },
            onPriorityChange = { index, level -> levels = if (level == null) levels - index else levels + (index to level) },
            onSkippedChange = { skipped = it; levels = levels - it })
        else if (layout != null && session != null) Text(tr("protocol_add_screen.cannot_choose_files_at_add_all_files",
            "{clientLabel} cannot choose files at Add; all files are selected when you start.",
            clientLabel), style = MaterialTheme.typography.bodySmall)
        },
        artwork = UniversalAddToggle(automaticArtwork, !attempt.busy && mine && !unresolved) {
            automaticArtwork = it
        },
        disclosures = disclosures,
        originalHandling = originalHandling?.takeIf { originalDocument != null && !attempt.busy },
        onBack = onBack,
        options = {
            if (orderOffered) {
                FinishInOrderAddChoice(
                    tr("common.finish_in_order_2", "Finish in Order"), detail = tr("common.the_first_episode_or_numbered_file_gets",
                        "The first episode or numbered file gets High, then the next, while Chunks is open and connected."),
                    checked = finishInOrder, enabled = !attempt.busy && !unresolved,
                    onChecked = { finishInOrder = it },
                    defaultOn = orderDefault,
                    onDefault = { on -> if (orderStore.setDefaultForNewAdds(on)) orderDefault = on })
                FinishCategoryChoice(orderStore, orderCategory, !attempt.busy && !unresolved)
                if (finishInOrder && layout != null) AddFinishOrderChoice(layout, emptySet(), arrangedOrder,
                    !attempt.busy && !unresolved, twoBands = operations.client.kind ==
                        io.github.gamesbyian.chunks.rpc.TorrentClientKind.QBITTORRENT) { arrangedOrder = it }
            } else if (orderFits && finishInOrder) Text(
                tr("protocol_add_screen.finish_in_order_will_not_be_set",
                    "Finish in Order will not be set up because you chose files or priorities yourself."),
                style = MaterialTheme.typography.bodySmall)
            if (orderLaterOffered) FinishInOrderAddChoice(
                tr("common.finish_in_order_2", "Finish in Order"), detail = tr("common.episodes_or_numbered_files_once_the_file",
                    "Episodes or numbered files, once the file list arrives, while Chunks is open and connected."),
                checked = orderLater, enabled = !attempt.busy && !unresolved,
                onChecked = { orderLater = it },
                defaultOn = orderDefault,
                onDefault = { on -> if (orderStore.setDefaultForNewAdds(on)) orderDefault = on })
            if (seedingRuleOffered) AddSeedingRuleChoice(seedingEnvironment, seedingRule,
                !attempt.busy && !unresolved,
                torrent = remember(source) { (source as? ClientAddSource.TorrentFile)?.bytes }, native = pausedAria) { seedingRule = it }
            if (source != null || topics != null) AddClientLabelChoice(operations.client, clientLabel, chosenLabel.value,
                !attempt.busy && !unresolved) { chosenLabel.value = it }
            if (pausedBigly) {
                Text(tr("protocol_add_screen.biglybt_accepts_public_v1_documents_of_up",
                    "BiglyBT accepts public v1 documents of up to {maxFILES} files. Enter an absolute Unix folder. BiglyBT receives " +
                    "the full document including trackers and may create directories or ask for confirmation on its own screen. Check " +
                    "for existing files there first. Start is sent once the job is confirmed stopped.",
                    BiglyBtRpc.MAX_FILES),
                    style = MaterialTheme.typography.bodySmall)
                if (biglyPlan != null) Text(tr("protocol_add_screen.expected_location",
                    "Expected location · {parent}/{biglyPlanName}",
                    biglyPlan.parent, biglyPlan.name))
            }
            if (fullDocument != null) {
                Text(tr("protocol_add_screen.sha_256", "SHA-256 {v2InfoHash}", fullDocument.preview.v2InfoHash))
                Text(tr("protocol_add_screen.trackers_in_the_reviewed_document",
                    "Trackers in the reviewed document · {trackerCount}",
                    fullDocument.preview.trackerCount))
                fullDocument.preview.infoHashV1?.let { Text(tr("common.sha_1", "SHA-1 {value}", it)) }
                Text(tr("protocol_add_screen.register_stopped_with_all_files_selected_at",
                    "Register stopped with all files selected at Normal priority. qBittorrent receives the complete document " +
                    "including private tracker addresses and may check files in the displayed folder. Automatic management is off. " +
                    "Chunks reads the private definition and file list back to verify registration. Check the folder for existing " +
                    "files before adding."))
            } else if (canFetchMetadata) {
                QBittorrentMetadataChoice(stopOnMetadata, !attempt.busy && !unresolved && !externalSourceReading) {
                    if (currentMetadataChoice.value === metadataChoice && !attempt.busy && currentOwner.value() && lookupCurrent()) metadataChoice.value = it
                }
            } else if (topics != null) Text(tr("protocol_add_screen.register_stopped_qbittorrent_receives_the_complete_magne",
                "Register stopped. qBittorrent receives the complete magnet including trackers. This confirms the requested topics " +
                "and folder only. If metadata arrives, check trackers and files in qBittorrent before starting. Chunks sends the " +
                "displayed path explicitly with automatic management off."))
            if (pausedAria && source is ClientAddSource.Magnet) Text(
                tr("protocol_add_screen.aria2_receives_the_full_link_including_trackers",
                    "aria2 receives the full link including trackers and may retain it. With Start off, the magnet stays paused: " +
                    "fetch its metadata afterwards and review Files in Details before starting. With Start on, aria2 fetches the " +
                    "metadata once the magnet is confirmed paused, then downloads every file."),
                style = MaterialTheme.typography.bodySmall)
            else if (pausedAria) Text(tr("protocol_add_screen.aria2_accepts_a_v1_torrent_of_up",
                "aria2 accepts a v1 .torrent of up to {maxFILES} files here. Start is sent once the job is confirmed paused. Use an " +
                "absolute Unix folder without a trailing slash. Check the folder and existing files in aria2 first. Chunks can verify " +
                "the reported path only. It asks aria2 to skip saving uploaded metadata. The transfer may disappear after a daemon " +
                "restart.",
                Aria2Rpc.MAX_FILES), style = MaterialTheme.typography.bodySmall)
            (magnetCheck as? MagnetDraftCheck.Valid)?.takeIf { torrent == null }?.let { MagnetDraftSummary(it) }
        if (topics != null && fullDocument == null && qbit != null) {
            Text(tr("protocol_add_screen.before_adding_you_can_check_a_matching",
                "Before adding, you can check a matching public .torrent offline. This replaces the magnet draft with a verified " +
                "document. Only the magnet’s trackers are kept. The original file stays untouched."))
            OutlinedButton(enabled = mine && !unresolved && !attempt.busy && !readingTorrent &&
                !linkFetching && !externalSourceReading && documentSelection == null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { chooseDocument(matchMagnet = true) }) { Text(tr("common.check_a_torrent_against_this_magnet",
                    "Check a .torrent against this magnet")) }
        }
            if (session != null) ProtocolAddCapabilities(capabilities)
        },
        submit = UniversalAddAction(canSubmit, unavailableReason = unavailable, onSubmit = submit@{
                val frozen = source
                if (frozen == null && topics == null) return@submit
                if (!canSubmit || currentExternalRead.value || sourceDraft.value.trim() != draft ||
                    reviewedTorrent.value !== torrent) return@submit
                // Frozen at the click: reviewed index → path for exactly these bytes.
                val skips = if (frozen is ClientAddSource.TorrentFile) layout.orEmpty()
                    .filter { it.index in chosenSkips }.associate { it.index to it.path } else emptyMap()
                val reviewedLevels = if (frozen is ClientAddSource.TorrentFile) layout.orEmpty()
                    .filter { it.index !in chosenSkips && levels[it.index] != null }
                    .associate { it.index to io.github.gamesbyian.chunks.rpc.ReviewedFilePriority(
                        it.path, levels.getValue(it.index)) } else emptyMap()
                val ruleAtClick = seedingRule.takeIf { seedingRuleOffered }
                val limitsAtClick = if (pausedAria && ruleAtClick != null) nativeSeeding?.takeIf { it.first == ruleAtClick }?.second
                    ?: run {
                        attempt.admissionRefusal = tr("protocol_add_screen.not_added_choose_the_seeding_rule_again",
                            "Not added: choose the seeding rule again.")
                        return@submit
                    } else null
                AddClientLabel.problem(chosenLabel.value)?.let {
                    attempt.admissionRefusal = tr("protocol_add_screen.not_added_check_the",
                        "Not added: check the {client}. {value}",
                        AddClientLabel.word(operations.client), it)
                    return@submit
                }
                val labelAtClick = AddClientLabel.chosen(chosenLabel.value).takeIf { operations.client.reportsLabels }
                val request = frozen?.let { ClientAddRequest(it, folder, startState.value, skips, reviewedLevels, limitsAtClick) }
                val orderAtClick = orderOffered && finishInOrder && skips.isEmpty() && reviewedLevels.isEmpty()
                val arrangedAtClick = AddFinishOrder.shown(arrangedOrder, layout)
                val ownOrderAtClick = AddFinishOrder.decode(arrangedOrder, layout)
                val orderSetup: suspend (String) -> Unit = { added ->
                    attempt.orderNote = enableClientFinishInOrderAfterAdd(context.applicationContext, operations,
                        profileId, added, arrangedAtClick)
                }
                val clickCredentials = RemoteCredentialLock.capture()
                val clickPolicy = TransferPrivacyPolicyStore.revision
                val clickLifecycle = TransferPrivacyRuntime.lifecycleRevision
                val setupCurrent = {
                    currentOperations.value === operations && isSourceOwnerCurrent() && currentOwner.value() &&
                        clickPolicy == TransferPrivacyPolicyStore.revision &&
                        clickLifecycle == TransferPrivacyRuntime.lifecycleRevision &&
                        RemoteCredentialLock.current(clickCredentials)
                }
                val allowArtwork = automaticArtwork // freeze on this one explicit click
                val orderLaterAtClick = orderLaterOffered && orderLater
                // The same Universal Add admission as Local and rTorrent: capability-bound
                // review, the explicit tap as approval, this client's one-Add claim as the
                // mutation gate, then ONE immutable ticket, all before the write boundary.
                val coordinator = attempt.coordinator(profileId)
                // A positively verified earlier Add needs no recovery; a new reviewed
                // source may follow it (as before). Pending/uncertain results still block
                // until the person dismisses them ("Add another"): never a blind retry.
                if (!attempt.busy) coordinator.finishVerified()
                // The display name is frozen with the click: a later draft edit cannot relabel it.
                val frozenAlias = runCatching { normalizedUniversalAddAlias(aliasState?.value.orEmpty()) }
                    .getOrElse {
                        attempt.admissionRefusal = tr("protocol_add_screen.not_added_that_display_name_contains_unsupported",
                            "Not added: that display name contains unsupported characters or exceeds 160 characters.")
                        return@submit
                    }
                val intent = if (topics != null) {
                    if (startState.value || (fullDocument == null && frozenAlias != null) || !currentOwner.value()) return@submit
                    if (currentMetadataChoice.value !== metadataChoice || metadataChoice.value != stopOnMetadata ||
                        stopOnMetadata && (!lookupCurrent() || currentOperations.value !== operations)) return@submit
                    val fullSource = if (fullDocument == null) UniversalAddSource.protocolMagnet(draft, topics, stopOnMetadata)
                    else {
                        val bytes = fullDocument.bytes.copyOf()
                        if (!fullDocument.stillMatchesReviewedSource(bytes) || fullDocument.proposedFiles != null) return@submit
                        UniversalAddSource.protocolDefinition(bytes, topics)
                    }
                    UniversalAddIntent(fullSource,
                        UniversalAddTarget.ProtocolClient(environment),
                        folder?.let { UniversalAddPlace.RemoteCustom(it) } ?: UniversalAddPlace.RemoteDefault(defaultFolder.orEmpty()),
                        startWhenAdded = false, allowArtwork = allowArtwork)
                } else io.github.gamesbyian.chunks.rpc.ProtocolUniversalAddAdapter.intent(
                    profileId, requireNotNull(request), defaultFolder, allowArtwork)
                val appContext = context.applicationContext
                val aliasStore = saveVerifiedAlias ?: { h: String, value: String ->
                    TransferAliasStore(appContext).saveVerifiedNewAddAlias(ProtocolAliasScope.of(profileId), h, value)
                }
                val hash = intent.source.expectedInfoHash
                // The one shared submit step (as rTorrent): admission, then exactly one
                // launch in the app-owned controller, which settles the ticket.
                val submitted = UniversalAddSubmission.admitAndLaunch(
                    controller = controller, coordinator = coordinator, intent = intent,
                    capabilities = io.github.gamesbyian.chunks.model.EnvironmentCapabilities.unprobed(intent.target.environment),
                    availability = io.github.gamesbyian.chunks.model.EnvironmentAvailability.LIVE,
                    acquireMutationGate = {
                        attempt.claim(profileId, hash, sourceDraft.value, reviewedTorrent.value)
                    },
                    submittedAtEpochMillis = System.currentTimeMillis(),
                    freeze = {
                        attempt.admissionRefusal = null
                        attempt.checkNote = null
                        attempt.orderNote = null
                        // Frozen with this ticket: a later draft edit cannot redirect it.
                        attempt.frozenOriginal = ((frozen as? ClientAddSource.TorrentFile)?.bytes
                            ?: intent.source.metainfoForSubmission())?.let { bytes ->
                            originalDocument?.let { document ->
                                RemoteAddSession.FrozenOriginalHandling(document,
                                    originalHandling ?: OriginalTorrentHandling.KEEP, originalDeletable, bytes.copyOf())
                            }
                        }
                        attempt.originalDeletion = null
                        attempt.originalNote = null
                        if (topics != null) {
                            val credentials = RemoteCredentialLock.capture()
                            val policy = TransferPrivacyPolicyStore.revision
                            val lifecycle = TransferPrivacyRuntime.lifecycleRevision
                            io.github.gamesbyian.chunks.rpc.QBittorrentMagnetExecutor(requireNotNull(qbit), intent, {
                                (!stopOnMetadata || lookupCurrent()) && !currentExternalRead.value && currentOperations.value === operations && isSourceOwnerCurrent() && currentOwner.value() &&
                                    policy == TransferPrivacyPolicyStore.revision &&
                                    lifecycle == TransferPrivacyRuntime.lifecycleRevision && RemoteCredentialLock.current(credentials) &&
                                    attempt.submittedDraftStillSelected(sourceDraft.value, reviewedTorrent.value)
                            }) {
                                withContext(Dispatchers.IO) {
                                    mediaController?.prepareForAdd(io.github.gamesbyian.chunks.model.UnifiedTransferKey.verified(
                                        environment, topics), false) == true
                                }
                            }
                        } else io.github.gamesbyian.chunks.rpc.ProtocolAddExecutor(operations, requireNotNull(request),
                            beforeStart = orderSetup.takeIf { orderAtClick },
                            prepareBeforeWrite = {
                                allowArtwork || withContext(Dispatchers.IO) {
                                    mediaController?.prepareForAdd(
                                        io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(
                                            intent.target.environment, hash), false) == true
                                }
                            })
                    },
                    // A Pending/Uncertain write keeps being observed read-only from the
                    // app-owned scope after leaving Add; never a second write.
                    followUp = io.github.gamesbyian.chunks.rpc.ProtocolAddObserver(operations.client),
                    onInterrupted = { mayHaveWritten ->
                        attempt.outcome = if (mayHaveWritten) ClientOperationOutcome.Uncertain(hash,
                            tr("protocol_add_screen.the_add_was_interrupted_after_it_was",
                                "The Add was interrupted after it was sent; check its status"))
                        else ClientOperationOutcome.Refused(hash, tr("protocol_add_screen.interrupted_before_anything_was_sent",
                            "Interrupted before anything was sent"))
                    }) { run ->
                    val settled = when (run) {
                        is UniversalAddRun.Completed -> run.result
                        is UniversalAddRun.Failed ->
                            if (run.writeMayHaveHappened) ClientOperationOutcome.Uncertain(hash, tr("common.unexpected_failure",
                                "unexpected failure"))
                            else ClientOperationOutcome.Refused(hash, tr("protocol_add_screen.the_add_could_not_be_prepared_nothing",
                                "The Add could not be prepared; nothing was sent"))
                    }
                    try {
                        // A display name only for this Add's positively verified NEW registration.
                        val verifiedNewHash = (settled as? ClientOperationOutcome.Verified)?.hash
                            ?.takeIf { coordinator.phase == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.VERIFIED }
                        val verifiedAlias = if (fullDocument != null) frozenAlias?.takeIf { verifiedNewHash == hash }
                            else exactNewAddAlias(frozenAlias, hash, verifiedNewHash)
                        verifiedAlias?.let { alias ->
                            val saved = withContext(Dispatchers.IO) {
                                if (fullDocument != null) TransferAliasStore(appContext).saveVerifiedProtocolDocumentAlias(
                                    environment, intent.source, (settled as? ClientOperationOutcome.Verified)?.observed?.reportedBep52?.identity, alias)
                                else runCatching { aliasStore(hash.lowercase(java.util.Locale.ROOT), alias) }.getOrDefault(false)
                            }
                            if (saved) aliasState?.let { if (it.value.trim() == alias) it.value = "" }
                            else attempt.checkNote = tr("protocol_add_screen.added_but_its_chunks_display_name_was",
                                "Added, but its Chunks display name was not saved.")
                        }
                        val registration = (settled as? ClientOperationOutcome.Verified)?.observed?.reportedBep52
                            ?.takeIf { topics != null && verifiedNewHash == hash }
                        // The key every policy owner reads for this job; none until its registration is certain.
                        val policyOwner = if (topics != null) registration?.receiptHash
                            else hash.lowercase(java.util.Locale.ROOT).takeIf { verifiedNewHash == hash && hash.length == 40 }
                        if (ruleAtClick != null && policyOwner != null) {
                            val job = (operations.client as? Aria2Rpc.AddClient)?.registration(policyOwner)
                            val note = withContext(Dispatchers.IO) {
                                if (job != null) io.github.gamesbyian.chunks.seeding.SeedingAddChoice.keepNative(appContext,
                                    profileId, policyOwner, job)
                                else io.github.gamesbyian.chunks.seeding.SeedingAddChoice.assign(appContext,
                                    seedingEnvironment, policyOwner, ruleAtClick)
                            }
                            attempt.orderNote = listOfNotNull(attempt.orderNote, note).joinToString(" ")
                        }
                        if (labelAtClick != null && policyOwner != null) {
                            val note = if (registration == null) AddClientLabel.apply(operations.client, profileId, policyOwner,
                                    labelAtClick, clientLabel, setupCurrent)
                                else AddClientLabel.apply(io.github.gamesbyian.chunks.rpc.QBittorrentRegisteredView(
                                    requireNotNull(qbit), registration), profileId, registration.locator, labelAtClick, clientLabel, setupCurrent)
                            attempt.orderNote = listOfNotNull(attempt.orderNote, note).joinToString(" ")
                        }
                        if (orderAtClick && registration != null) {
                            val lease = ProtocolOperationReceipts.owner.reservePolicy(profileId, registration.receiptHash,
                                ProtocolOperationKind.FINISH_IN_ORDER)
                            val note = if (lease == null) tr("protocol_add_screen.finish_in_order_was_not_set_up",
                                "Finish in Order was not set up: another change to this transfer is unresolved.")
                                else lease.use {
                                    try {
                                        enableReportedFinishInOrderAfterAdd(appContext, requireNotNull(qbit), profileId,
                                            registration, setupCurrent, ownOrderAtClick)
                                    } catch (stopped: kotlinx.coroutines.CancellationException) {
                                        // The owner fence ends only this step; the original file is still handled below.
                                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                        tr("protocol_add_screen.finish_in_order_setup_was_interrupted_check",
                                            "Finish in Order setup was interrupted. Check it in the transfer's Details.")
                                    }
                                }
                            attempt.orderNote = listOfNotNull(attempt.orderNote, note).joinToString(" ")
                        }
                        if (orderLaterAtClick && policyOwner != null) {
                            val saved = withContext(Dispatchers.IO) { orderStore.requestClientOrder(policyOwner) }
                            val note = if (saved) tr("common.finish_in_order_will_be_set_up",
                                "Finish in Order will be set up when the file list arrives.")
                                else tr("common.finish_in_order_was_not_saved_for", "Finish in Order was not saved for this magnet.")
                            attempt.orderNote = listOfNotNull(attempt.orderNote, note).joinToString(" ")
                        }
                        // The shared original-.torrent policy: only this Add's positively
                        // verified NEW registration may archive or ask to delete it.
                        val original = attempt.frozenOriginal
                        attempt.frozenOriginal = null
                        if (original != null) {
                            val verifiedNew = (settled as? ClientOperationOutcome.Verified)?.hash
                                ?.takeIf { it.equals(hash, ignoreCase = true) &&
                                    coordinator.phase == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.VERIFIED }
                            val retirement = OriginalSourceRetirement.afterAdd(appContext, original,
                                intent.target.environment.value, verifiedNew?.lowercase(java.util.Locale.ROOT),
                                // A full-topic Add has authority only from the digests in its private readback.
                                verifiedIdentity = topics?.let {
                                    (settled as? ClientOperationOutcome.Verified)?.observed?.reportedBep52?.identity
                                })
                            attempt.originalDeletion = retirement.deletion
                            attempt.originalNote = retirement.note
                            attempt.originalDocument.problem = retirement.problem
                        }
                        // An old reply may settle after a newer Android Share or
                        // a newer source-specific artwork opt-out. It may reset
                        // only the preference of the same exact source.
                        if (settled is ClientOperationOutcome.Verified &&
                            attempt.submittedDraftStillSelected(sourceDraft.value, reviewedTorrent.value))
                            automaticArtwork = true
                        if (settled is ClientOperationOutcome.Verified && folder != null &&
                            settled.hash.equals(hash, ignoreCase = true) &&
                            ClientHashes.sameDirectory(folder, settled.observed?.downloadDirectory) &&
                            coordinator.phase == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.VERIFIED &&
                            placeShortcutScope != null && shortcutStore != null && placeOwner.current()) {
                            val saved = withContext(Dispatchers.IO) {
                                shortcutStore.recordVerifiedCustom(placeShortcutScope, folder, placeOwner.current)
                            }
                            if (saved && placeOwner.current()) folderShortcutRevision++
                        }
                    } finally {
                        attempt.outcome = settled
                    }
                }
                when (submitted) {
                    is UniversalAddSubmission.Result.Launched -> metadataChoice.value = false
                    is UniversalAddSubmission.Result.Refused -> {
                        if (submitted.decision.mutationGateAcquired) attempt.releaseUnwritten(profileId, hash)
                        attempt.admissionRefusal = tr("protocol_add_screen.not_added",
                            "Not added: {explanation}",
                            submitted.decision.explanation)
                    }
                    is UniversalAddSubmission.Result.ClientBusy -> {
                        attempt.releaseUnwritten(profileId, hash)
                        attempt.admissionRefusal = tr("protocol_add_screen.not_added_another_add_to_is_still",
                            "Not added: another Add to {clientLabel} is still settling.",
                            clientLabel)
                    }
                }
        }),
        status = {
        // A refusal before any write (fixed admission vocabulary) shares the one status location.
        attempt.admissionRefusal?.takeIf { attempt.profileId == null || attempt.profileId == profileId }?.let { why ->
            SelectableMessage(why, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag(ChunksSemantics.ADD_REMOTE_OPERATION_STATUS))
        }
        val outcome = attempt.outcome.takeIf { attempt.profileId == profileId }
        // The one shared, engine-neutral receipt (as Local and rTorrent): the coordinator's
        // evidence decides the heading; the client's own reason is a subordinate detail.
        val receipt = if (attempt.profileId == profileId)
            io.github.gamesbyian.chunks.model.UniversalAddDisplayProjector.from(
                phase = attempt.coordinator(profileId).phase, clientLabel = clientLabel,
                submitting = attempt.busy,
                knownNoWrite = outcome is ClientOperationOutcome.Refused) else null
        if (receipt != null) UniversalAddReceiptCard(receipt,
            modifier = Modifier.testTag(ChunksSemantics.ADD_REMOTE_OPERATION_STATUS),
            needsAttention = receipt.stage != io.github.gamesbyian.chunks.model.UniversalAddDisplayStage.VERIFIED &&
                receipt.stage != io.github.gamesbyian.chunks.model.UniversalAddDisplayStage.SUBMITTING) {
            outcome?.takeIf { it !is ClientOperationOutcome.Verified }?.let { result ->
                Text(ProtocolOperationText.describe(tr("common.add", "Add"), result, clientLabel),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        outcome?.let { result ->
            val coordinatorNow = attempt.coordinator(profileId)
            val phase = coordinatorNow.phase
            val aria = operations.client as? Aria2Rpc.AddClient
            if (aria != null && aria.profileId == profileId && result is ClientOperationOutcome.Verified &&
                phase == UniversalAddCoordinator.Phase.VERIFIED && attempt.submittedDraftStillSelected(sourceDraft.value, reviewedTorrent.value)) {
                AriaMetadataControl(aria, result.hash, clientLabel) {
                    currentOwner.value() && attempt.outcome === result && attempt.profileId == profileId &&
                        attempt.submittedDraftStillSelected(sourceDraft.value, reviewedTorrent.value)
                }
            }
            if (phase == UniversalAddCoordinator.Phase.VERIFIED || phase == UniversalAddCoordinator.Phase.SESSION_CONFIRMED) {
                UniversalAddContinuationAction(ChunksSemantics.ADD_VIEW_TRANSFER, tr("common.view_transfer", "View transfer")) {
                    onViewTransfer(result.hash)
                }
            }
            // Read-only recovery of an unresolved write: one exact-hash read on
            // this client, never a second Add.
            if (result !is ClientOperationOutcome.Refused && phase.writeUnresolved) {
                val checkingNow = controller.isChecking(intentEnvironment(profileId))
                val pendingSource = coordinatorNow.retainedTicket?.intent?.source
                if (pendingSource?.reviewedIdentity != null && pendingSource.kind == UniversalAddSource.Kind.TORRENT_METAINFO)
                    Text(tr("protocol_add_screen.check_status_reads_the_private_definition_and",
                        "Check status reads the private definition and file list again. It never resends the document."))
                OutlinedButton(onClick = {
                    val observer = io.github.gamesbyian.chunks.rpc.ProtocolAddObserver(operations.client)
                    val credentials = RemoteCredentialLock.capture()
                    val policy = TransferPrivacyPolicyStore.revision
                    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
                    controller.recheck(coordinatorNow, io.github.gamesbyian.chunks.model.UniversalAddObserver { ticket ->
                        val fence = io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence {
                            currentOperations.value === operations && isSourceOwnerCurrent() && currentOwner.value() &&
                                policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
                                RemoteCredentialLock.current(credentials)
                        }
                        withContext(fence) {
                            fence.ensureCurrent()
                            observer.observe(ticket).also { fence.ensureCurrent() }
                        }
                    }) { readback ->
                        attempt.checkNote = ProtocolAddCheckText.describe(readback, coordinatorNow.phase, clientLabel)
                    }
                }, enabled = !checkingNow,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag(ChunksSemantics.ADD_CHECK_STATUS)) {
                    Text(if (checkingNow) tr("common.checking_3", "Checking {clientLabel}…", clientLabel) else tr("common.check_status", "Check status"))
                }
            }
            attempt.orderNote?.let { note ->
                Text(note, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            attempt.checkNote?.let { note ->
                Text(note, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (attempt.canStartAnother(profileId)) UniversalAddNextAction(phase) {
                // A newer Share/picker/text edit can occur while the old
                // attempt is settling. Only retire the exact source captured
                // by that old write; never drop a newer document or passkey.
                val sameText = attempt.submittedTextStillSelected(sourceDraft.value)
                val sameFile = attempt.submittedFileStillSelected(reviewedTorrent.value)
                val sameDraft = attempt.submittedDraftStillSelected(sourceDraft.value, reviewedTorrent.value)
                if (attempt.clearSettled(profileId) && phase != UniversalAddCoordinator.Phase.REVIEWED) {
                    if (sameText) sourceDraft.value = ""
                    if (sameFile) reviewedTorrent.value = null
                    if (sameDraft) automaticArtwork = true
                }
            }
        }
        if (attempt.profileId == profileId) OriginalAddDocumentStatus(attempt.originalDocument, attemptScope)
        }
    )
}

@Composable
private fun QBittorrentMetadataChoice(checked: Boolean, enabled: Boolean, choose: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = choose),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox("ProtocolAddScreen.1", checked, onCheckedChange = null, enabled = enabled)
        Text(tr("protocol_add_screen.fetch_metadata_on_add_then_stop", "Fetch metadata on Add, then stop"))
    }
    Text(if (checked) tr("protocol_add_screen.allow_qbittorrent_to_contact_trackers_and_peers",
        "Allow qBittorrent to contact trackers and peers, exposing the hash and the client's address. The lookup may continue after " +
        "leaving. qBittorrent will be asked to stop when metadata arrives and may check existing files. Requires queueing and " +
        "automatic tracker additions off, with no separate incomplete folder. Check the folder first. Review files separately before " +
        "Start.")
    else tr("protocol_add_screen.register_stopped_without_requesting_metadata_if_metadata",
        "Register stopped without requesting metadata. If metadata arrives, check trackers and files in qBittorrent before starting."))
    Text(tr("protocol_add_screen.qbittorrent_receives_the_complete_magnet_including_track",
        "qBittorrent receives the complete magnet including trackers and the displayed folder with automatic management off. " +
        "Confirmation covers registration and stopped state. File controls require separate verification."))
}

private class ProtocolAddSourceSelection(
    val text: String,
    val torrent: PendingLocalAdd?,
    val matchMagnet: Boolean,
    val isOwnerCurrent: () -> Boolean
)

private fun intentEnvironment(profileId: String) = io.github.gamesbyian.chunks.model.EnvironmentId(profileId)

/** Fixed, engine-neutral text for a read-only protocol Add status check. */
internal object ProtocolAddCheckText {
    fun describe(
        readback: io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Readback?,
        phase: io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase,
        clientLabel: String
    ): String {
        return when {
            readback == null -> tr("protocol_add_screen.could_not_be_read_nothing_was_sent",
                "{clientLabel} could not be read. Nothing was sent; check again later.",
                clientLabel)
            phase == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.SESSION_CONFIRMED ->
                tr("protocol_add_screen.has_this_exact_transfer_in_the_reviewed",
                    "{clientLabel} has this exact transfer in the reviewed folder with the requested Start. Chunks cannot prove this " +
                    "Add registered it. Nothing was resent.",
                    clientLabel)
            phase == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.JOB_CONFIRMED_START_UNVERIFIED ->
                tr("protocol_add_screen.has_this_exact_transfer_in_the_reviewed_2",
                    "{clientLabel} has this exact transfer in the reviewed folder, but the requested Start is not confirmed. Nothing " +
                    "was resent.",
                    clientLabel)
            phase == io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase.OBSERVED_UNCERTAIN ->
                tr("protocol_add_screen.has_this_hash_but_not_in_the",
                    "{clientLabel} has this hash, but not in the reviewed folder. Nothing was resent.",
                    clientLabel)
            else -> tr("protocol_add_screen.does_not_list_this_transfer_yet_nothing",
                "{clientLabel} does not list this transfer yet. Nothing was resent; it may still appear.",
                clientLabel)
        }
    }
}


@Composable
private fun ProtocolAddCapabilities(options: UniversalAddClientCapabilities) {
    val choices = buildList {
        if (options.magnet) add(tr("protocol_add_screen.magnet_links", "Magnet links"))
        if (options.torrentFile) add(tr("protocol_add_screen.torrent_files", ".torrent files"))
        if (options.stoppedOnly) add(tr("protocol_add_screen.stopped_add_only", "Stopped Add only"))
        else if (options.stoppedAdd) add(tr("protocol_add_screen.start_now_or_later", "Start now or later"))
        if (options.customFolder) add(tr("protocol_add_screen.custom_folder", "Custom folder"))
        if (options.fileChoices) add(tr("protocol_add_screen.file_selection", "File selection"))
    }
    if (choices.isNotEmpty()) Text(choices.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
}


/** Only offer an exact path the manual field can represent without trimming it on submission. */
internal fun protocolFolderSeed(draft: String, reported: String?): String? {
    if (draft.isNotEmpty() || reported == null || reported.trim() != reported) return null
    return runCatching { ClientHashes.requireDirectory(reported) }.getOrNull()
}
