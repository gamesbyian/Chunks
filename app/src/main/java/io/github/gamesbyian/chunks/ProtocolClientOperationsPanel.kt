package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import io.github.gamesbyian.chunks.media.TransferMediaController.CarriedArt

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.NumberedQueueClient
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientFinishInOrderPort
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.ClientJobTransfer
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientHashes
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.Aria2Admission
import io.github.gamesbyian.chunks.rpc.Aria2LifecycleClient
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion
import io.github.gamesbyian.chunks.rpc.LateRoute
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.ReviewedQueueClient
import io.github.gamesbyian.chunks.rpc.QueuePositionTarget
import io.github.gamesbyian.chunks.rpc.QueueOrderMove
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.TransferSettingsClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Another connected client a job may be copied or moved to. */
internal data class ProtocolMoveTarget(
    val id: String,
    val label: String,
    /** The target's exact Chunks display-alias scope; null when it is not privacy-visible. */
    val aliasScope: String? = null,
    /** Stable for the current authenticated connection, even across a label change. */
    val connectionWitness: Any = id,
    val ownerCurrent: () -> Boolean = { true },
    /** Where this client is reached, offered as a peer address only. */
    val host: String? = null,
    /** It can only take a new job, always stopped. Its existing jobs have their own controls. */
    val addOnly: Boolean = false,
    /** What this destination needs or does with a copy, shown beside its button. */
    val copyNote: String? = null,
    val createOperations: () -> ClientOperations
)

private data class VerifiedMoveCopy(
    val target: ProtocolMoveTarget,
    val transfer: ClientJobTransfer,
    val receipt: ClientJobTransfer.CopyResult.Copied,
    /** The durable journal of this Copy, when it could be saved. */
    val record: io.github.gamesbyian.chunks.model.TransferMove.Record?
)

private data class FinishInOrderAction(val lease: AutoCloseable, val ownerCurrent: () -> Boolean)

/** Plain-language, credential-free outcome text shared by every protocol. */
internal object ProtocolOperationText {
    fun describe(action: String, outcome: ClientOperationOutcome, clientLabel: String): String = when (outcome) {
        is ClientOperationOutcome.Verified -> tr("protocol_client_operations_panel.confirmed_on",
            "{action}: confirmed on {clientLabel}.",
            action, clientLabel)
        is ClientOperationOutcome.Pending -> if (outcome.registrationAbsent)
            tr("protocol_client_operations_panel.transfer_removed_from_downloaded_file_deletion_was",
                "Transfer removed from {clientLabel}. Downloaded-file deletion was requested but could not be independently verified. " +
                "Check the files on the remote client.",
                clientLabel)
        else tr("protocol_client_operations_panel.requested_not_yet_confirmed_refresh_to_check",
            "{action}: requested, not yet confirmed ({reason}). Refresh to check.",
            action, outcome.reason.lowercase())
        is ClientOperationOutcome.Uncertain -> tr("protocol_client_operations_panel.the_reply_was_lost_so_the_result",
            "{action}: the reply was lost, so the result is unknown. Refresh before trying again; nothing was retried.",
            action)
        is ClientOperationOutcome.Refused -> tr("protocol_client_operations_panel.not_changed",
            "{action}: not changed. {reason}.",
            action, outcome.reason)
    }
}

/** The job's own file paths once read, and the advised destination (target id to "why"). */
private class RoutingAdvice(val fileNames: List<String>?, val suggestion: Pair<String, String>?)

/** The advised destination for this job, once its own file paths were read and that destination was checked. */
@Composable
private fun rememberRoutingAdvice(
    operations: ClientOperations, hash: String, wanted: Boolean, metadataPending: Boolean, started: Boolean,
    moveTargets: List<ProtocolMoveTarget>, suggestForFiles: ((List<String>) -> Pair<String, String>?)?, byName: Pair<String, String>?
): RoutingAdvice {
    val fileEvidence = io.github.gamesbyian.chunks.media.LocalDetailFileEvidence.current
    // Retain source evidence for this authenticated job. Destination eligibility
    // can change while the panel is open, so derive the advice from current inputs.
    var names by remember(operations, hash, metadataPending) { mutableStateOf<List<String>?>(null) }
    val inspect = wanted && suggestForFiles != null && !metadataPending
    LaunchedEffect(operations, hash, metadataPending, inspect) {
        if (!inspect || names != null) return@LaunchedEffect
        val read = try { filesOf(operations, hash, fileEvidence).map { it.path } }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        if (!read.isNullOrEmpty()) names = read
    }
    val proposed = if (!wanted || metadataPending) null
        else names?.let { suggestForFiles?.invoke(it) } ?: if (names == null) byName else null
    val verified = rememberVerifiedMoveDestination(moveTargets.singleOrNull { it.id == proposed?.first }, started)
    return RoutingAdvice(names, proposed?.takeIf { verified })
}

@Composable
private fun CopyOrMoveButton(sourceClientId: String, hash: String, open: Boolean, enabled: Boolean, onOpen: (Boolean) -> Unit) =
    OutlinedButton(onClick = { onOpen(!open) }, enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .then(rowReviewTarget(sourceClientId, hash, TransferRowReview.MOVE, enabled) { onOpen(true) })
            .testTag(ChunksSemantics.PROTOCOL_MOVE)) {
        GlyphLabel(R.drawable.chunks_glyph_copy, if (open) tr("common.hide_copy_or_move", "Hide copy or move") else tr("common.copy_or_move_job_to_another_client",
            "Copy or move job to another client…"))
    }

@Composable
private fun ReviewedRemoveTile(reviewing: Boolean, enabled: Boolean, cell: Modifier, onClick: () -> Unit) = ActionTile(
    if (reviewing) tr("protocol_client_operations_panel.cancel_remove", "Cancel remove") else tr("common.remove_3", "Remove…"), RemovalColours.Keep, ink = RemovalColours.Ink, onClick = onClick, enabled = enabled,
    modifier = cell.heightIn(min = 48.dp).testTag(ChunksSemantics.PROTOCOL_REMOVE),
    icon = if (reviewing) null else R.drawable.chunks_glyph_remove, stacked = false, identity = tr("common.remove", "Remove"))

/**
 * Details operations for one exact Transmission / qBittorrent / Deluge
 * transfer. Every command goes through the shared [ClientOperations]
 * workflow (exact precondition, one write, exact readback). Offered actions
 * come from the client's own session capabilities. An uncertain result
 * holds further commands until an explicit exact read reconciles the receipt.
 */
@Composable
internal fun ProtocolClientOperationsPanel(
    hash: String,
    clientLabel: String,
    /** Stable authenticated client identity, never a display label. */
    sourceClientId: String,
    observedStarted: Boolean?,
    /** The list row is current, complete and privacy-visible. */
    current: Boolean,
    /** Exact connection generation, or the process-owned Local singleton. */
    sourceGeneration: String,
    createOperations: () -> ClientOperations,
    onChanged: () -> Unit,
    /** Other connected clients this job may be copied/moved to (job only). */
    moveTargets: List<ProtocolMoveTarget> = emptyList(),
    /** Authorized destination connections can outlive a transient inventory refresh. */
    moveConnections: Map<String, Any> = moveTargets.associate { it.id to it.connectionWitness },
    /** The rTorrent Details surface already owns its verified lifecycle/file controls. */
    moveOnly: Boolean = false,
    /** The screen shows its own Remove for this exact transfer, so this panel offers none. */
    removeHosted: Boolean = false,
    /** Local native registration that owns the queue review and its visible result. */
    localQueueGeneration: String? = null,
    /** The client-reported original name, for a trackerless magnet when the client exports no definition. */
    transferName: String? = null,
    /** Smart Routing's advisory Move suggestion (target id to "why"); never acts by itself. */
    suggestedTarget: Pair<String, String>? = null,
    routingMetadataPending: Boolean? = null,
    routingRegistration: io.github.gamesbyian.chunks.rpc.LocalJobRegistration? = null,
    /**
     * The same advisory rule evaluation with the job's own file paths, read once
     * (read-only) when Copy/Move is opened; replaces the name-only [suggestedTarget].
     */
    suggestForFiles: ((List<String>) -> Pair<String, String>?)? = null,
    /** The source's exact Chunks display-alias scope; null when none applies. */
    sourceAliasScope: String? = null,
    /** Privacy-visible, live exact client; the job itself may have disappeared. */
    canReconcile: Boolean = current,
    receiptOwner: ProtocolOperationReceiptOwner = ProtocolOperationReceipts.owner,
    /** Last exact Details observation. The server reports it again immediately before payload deletion. */
    observedDownloadDirectory: String? = null,
    isOwnerCurrent: () -> Boolean = { true },
    /**
     * Read-only re-read of this client's transfer list, offered in place while
     * [current] is false (#2109: a failed post-command refresh otherwise left
     * the controls disabled until the next automatic attempt). Never a command.
     */
    onRefreshList: (() -> Unit)? = null,
    listRefreshing: Boolean = false,
    /** The last list read failed; said in place so a refresh never looks like a no-op. */
    listRefreshFailed: Boolean = false,
    remoteFolderPicker: RemotePathFolderPicker? = null,
    copyOwner: DetailCopyOwner? = null,
    waitingForDownload: Boolean = false,
    waitingToSeed: Boolean = false,
    unfinished: Boolean = false,
    recoveryActivity: ((StripItem?) -> Unit)? = null,
    operationActivity: ((StripItem?) -> Unit)? = null,
    /** The exact transfer still belongs to the last live list while its replacement is being read. */
    reviewedQueueReadPending: () -> Boolean = { false }
) {
    val scope = rememberCoroutineScope()
    val fileEvidence = io.github.gamesbyian.chunks.media.LocalDetailFileEvidence.current
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val operations = remember(hash, sourceClientId, sourceGeneration, createOperations) { createOperations() }
    val receiptKey = remember(hash, sourceClientId) {
        runCatching { ClientHashes.requireHash(hash) }.getOrNull()
            ?.let { ProtocolOperationReceiptOwner.Key(sourceClientId, it) }
    }
    val inFlightReceipt = remember(receiptOwner, receiptKey, sourceGeneration) {
        java.util.concurrent.atomic.AtomicReference<ProtocolOperationReceiptOwner.Ticket?>()
    }
    DisposableEffect(inFlightReceipt) {
        onDispose {
            // Prevent a detached preflight from writing. A possible dispatch
            // stays in flight until its coroutine actually unwinds.
            inFlightReceipt.getAndSet(null)?.let(receiptOwner::abandonPreflight)
        }
    }
    val retained = receiptKey?.let(receiptOwner::receipt)
    var session by remember(operations) { mutableStateOf<ClientSessionInfo?>(null) }
    var sessionError by remember(operations) { mutableStateOf<String?>(null) }
    var busy by remember(hash, sourceClientId, sourceGeneration) { mutableStateOf(false) }
    var notice by remember(hash, sourceClientId, sourceGeneration) { mutableStateOf<String?>(null) }
    var localQueueNotice by remember(hash, sourceClientId, sourceGeneration, localQueueGeneration) {
        mutableStateOf<String?>(null)
    }
    val latched = receiptOwner.restoreBlocked || retained?.blocksWrites == true
    // A refreshed aria2 process or GID can present the same v1 hash and file layout.
    // Never carry a reviewed selection or removal across RegistrationRead instances.
    val ariaRegistration = operations.client.takeIf { it.kind == io.github.gamesbyian.chunks.rpc.TorrentClientKind.ARIA2 }
    val fileRegistration = ariaRegistration ?: operations.client.takeIf {
        it.kind == io.github.gamesbyian.chunks.rpc.TorrentClientKind.BIGLYBT
    }
    var removeReview by remember(hash, sourceClientId, sourceGeneration, fileRegistration) { mutableStateOf<ProtocolRemoveReview?>(null) }
    var deleteData by remember(hash, sourceClientId, sourceGeneration, fileRegistration) { mutableStateOf(false) }
    var files by remember(hash, sourceClientId, sourceGeneration, fileRegistration) { mutableStateOf<List<ClientFile>?>(null) }
    // Files changed by the person are read back at once; files dropped by a new client session wait their turn.
    var readBack by remember(hash, sourceClientId, sourceGeneration) { mutableStateOf(false) }
    var showMove by remember(hash, sourceClientId, sourceGeneration) { mutableStateOf(false) }
    val routing = rememberRoutingAdvice(operations, hash, current && showMove, routingMetadataPending == true,
        observedStarted == true, moveTargets, suggestForFiles, suggestedTarget)
    var copied by remember(operations) { mutableStateOf<VerifiedMoveCopy?>(null) }
    val currentConnections by rememberUpdatedState(moveConnections)
    val currentOwner by rememberUpdatedState(operations.takeIf { current })
    val mountedOperations by rememberUpdatedState(operations)
    val queueReadPending by rememberUpdatedState(reviewedQueueReadPending)
    val currentReadOwner by rememberUpdatedState(operations.takeIf { canReconcile })
    val completedCopy = copied
    val finishableCopy = completedCopy?.takeIf { copy ->
        moveConnections[copy.target.id] == copy.target.connectionWitness
    }
    if (completedCopy != null && finishableCopy == null) SideEffect {
        if (copied === completedCopy) {
            copied = null
            notice = tr("protocol_client_operations_panel.job_copied_to_the_destination_connection_changed",
                "Job copied to {targetLabel}. The destination connection changed. The source job was kept.",
                completedCopy.target.label)
        }
    }
    var draft by remember(hash, sourceClientId, sourceGeneration, fileRegistration) { mutableStateOf<Map<Int, ClientFilePriority>>(emptyMap()) }
    // Change folder: the client's own set-location, verified by exact readback.
    var relocating by remember(hash, sourceClientId, sourceGeneration) { mutableStateOf(false) }
    val fileCheck = remember(hash, sourceClientId, sourceGeneration) { ClientFileCheckState() }

    // Move-only (the owning Details screen already has the lifecycle controls)
    // reads the client session lazily, on the first Copy/Move tap: opening
    // Details must not cost an extra server round trip on every view.
    var sessionWanted by remember(hash, sourceClientId, sourceGeneration) { mutableStateOf(!moveOnly) }
    LaunchedEffect(operations, sessionWanted) {
        if (!sessionWanted || session != null) return@LaunchedEffect
        try {
            session = operations.session()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            sessionError = tr("protocol_client_operations_panel.controls_unavailable",
                "Controls unavailable: {failure}",
                RemoteProtocolConnect.explain(failure))
        }
    }

    val capacityClient = operations.client as? io.github.gamesbyian.chunks.rpc.ReviewedAdmissionClient
    val admission = remember(capacityClient, receiptKey, sourceGeneration, receiptOwner) {
        capacityClient?.let { RemoteCapacityDialog(it, sourceClientId, sourceGeneration, receiptOwner) }
    }
    fun publishCommand(id: String, text: String, running: Boolean, verified: Boolean): Boolean {
        val publish = operationActivity ?: return false
        val dismiss: (() -> Unit)? = if (running || verified) null else ({ publish(null) })
        publish(StripItem(id, text, running, problem = !running && !verified, justNow = verified,
            details = listOfNotNull(transferName, text.takeIf { it.length > 70 }),
            dismiss = dismiss, tag = ChunksSemantics.PROTOCOL_OPERATION_STATUS))
        return true
    }

    fun runWithReceipt(action: String, kind: ProtocolOperationKind,
        queueApproved: () -> Boolean, block: suspend () -> ClientOperationOutcome) {
        if (busy || latched || !current || !isOwnerCurrent()) return
        val key = receiptKey ?: return
        val ticket = receiptOwner.begin(key, sourceGeneration, kind)
        if (ticket == null) {
            notice = tr("protocol_client_operations_panel.a_previous_request_needs_checking_before_another",
                "A previous request needs checking before another command.")
            return
        }
        val localQueueCommand = kind == ProtocolOperationKind.QUEUE_ORDER && localQueueGeneration != null
        fun showResult(text: String, running: Boolean = false, verified: Boolean = false) {
            if (publishCommand("command:$sourceClientId:$hash", text, running, verified)) {
                notice = null
                localQueueNotice = null
            } else if (localQueueCommand) {
                notice = null
                localQueueNotice = text
            } else notice = text
        }
        inFlightReceipt.set(ticket)
        val policyEpoch = TransferPrivacyPolicyStore.revision
        val lifecycleEpoch = TransferPrivacyRuntime.lifecycleRevision
        val credentialEpoch = RemoteCredentialLock.capture()
        val ownerCurrent = {
            val ownsConnection = moveOnly || currentOwner === operations ||
                queueApproved() && mountedOperations === operations && queueReadPending()
            ownsConnection && isOwnerCurrent() &&
                RemoteCredentialLock.current(credentialEpoch) &&
                policyEpoch == TransferPrivacyPolicyStore.revision &&
                lifecycleEpoch == TransferPrivacyRuntime.lifecycleRevision
        }
        busy = true
        showResult("$action…", running = true)
        // Start the structured body before returning from the click, so even
        // cancellation before its first suspension settles the acquired lease.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val outcome = try {
                    withContext(receiptOwner.writeContext(ticket, ownerCurrent)) { block() }
                } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { ClientOperationOutcome.Uncertain(hash, tr("common.unexpected_failure", "unexpected failure")) }
                receiptOwner.complete(ticket, outcome)
                fileCheck.settled(kind, outcome)
                if (kind == ProtocolOperationKind.REMOVE && outcome is ClientOperationOutcome.Verified ||
                    outcome is ClientOperationOutcome.Pending && outcome.registrationAbsent)
                    withContext(Dispatchers.IO) { TransferMoveStore(context).forgetAbsentSource(sourceClientId, key.hash) }
                val admitted = if (kind == ProtocolOperationKind.START && outcome is ClientOperationOutcome.Verified)
                    admission?.confirmed else null
                val result = admitted ?: ProtocolOperationText.describe(action, outcome, clientLabel)
                val clearancePending = receiptOwner.receipt(key)?.clearancePending == true
                if (ownerCurrent()) showResult(if (clearancePending) "$result $RECEIPT_SAVE_FAILURE" else result,
                    verified = outcome is ClientOperationOutcome.Verified && !clearancePending)
                if (isOwnerCurrent() && (moveOnly || currentOwner === operations || currentReadOwner === operations))
                    onChanged()
            } catch (cancel: CancellationException) {
                if (ownerCurrent() && operationActivity != null) showResult(tr("protocol_client_operations_panel.command_interrupted_check_its_receipt_before_retrying",
                    "Command interrupted. Check its receipt before retrying."))
                throw cancel
            } finally {
                receiptOwner.cancel(ticket)
                inFlightReceipt.compareAndSet(ticket, null)
                busy = false
            }
        }
    }

    fun run(action: String, kind: ProtocolOperationKind, block: suspend () -> ClientOperationOutcome) =
        runWithReceipt(action, kind, { false }, block)

    fun reconcile() {
        val receipt = retained ?: return
        if (busy || !canReconcile || !receipt.canReconcile || !isOwnerCurrent()) return
        busy = true
        scope.launch {
            try {
                when (checkRetainedProtocolReceipt(receiptOwner, receipt, operations) {
                    currentReadOwner === operations && isOwnerCurrent()
                }) {
                    ProtocolReceiptCheck.RELEASED -> {
                        forgetMovesFromAbsentJob(context, receiptOwner, receipt.ticket.key)
                        notice = null
                        localQueueNotice = null
                        onChanged()
                    }
                    ProtocolReceiptCheck.SAVE_FAILED -> notice = RECEIPT_SAVE_FAILURE
                    ProtocolReceiptCheck.READ_FAILED ->
                        notice = tr("common.could_not_read_this_transfer_the_previous",
                            "Could not read this transfer. The previous request remains unresolved.")
                    ProtocolReceiptCheck.OWNER_CHANGED, ProtocolReceiptCheck.NOT_CHECKABLE -> Unit
                }
            } finally {
                busy = false
            }
        }
    }

    // Bind the displayed proposal even if a manual privacy lock arrives before recomposition.
    val copyVisibility = TransferPrivacyRuntime.visibilityRevision
    fun captureCopyOwner(target: ProtocolMoveTarget): () -> Boolean {
        val policyEpoch = TransferPrivacyPolicyStore.revision
        val lifecycleEpoch = TransferPrivacyRuntime.lifecycleRevision
        val credentialEpoch = RemoteCredentialLock.capture()
        return {
            scope.coroutineContext[kotlinx.coroutines.Job]?.isActive == true &&
                currentOwner === operations && isOwnerCurrent() && target.ownerCurrent() &&
                copyVisibility == TransferPrivacyRuntime.visibilityRevision &&
                currentConnections[target.id] == target.connectionWitness &&
                RemoteCredentialLock.current(credentialEpoch) &&
                policyEpoch == TransferPrivacyPolicyStore.revision &&
                lifecycleEpoch == TransferPrivacyRuntime.lifecycleRevision
        }
    }

    /** One consented source retirement, journaled when this Copy has a durable [record]. */
    fun finishMove(target: ProtocolMoveTarget, record: io.github.gamesbyian.chunks.model.TransferMove.Record?,
                   retire: suspend (journal: () -> Boolean, authorized: () -> Boolean) -> ClientOperationOutcome) {
        val authorized = {
            !receiptOwner.blocksWrite(ProtocolOperationReceiptOwner.Key(target.id, hash.lowercase(java.util.Locale.ROOT))) &&
                (moveOnly || currentOwner === operations) && isOwnerCurrent() && target.ownerCurrent() &&
                currentConnections[target.id] == target.connectionWitness
        }
        run(tr("protocol_client_operations_panel.remove_from_after_moving_to",
            "Remove from {clientLabel} after moving to {targetLabel}",
            clientLabel, target.label), ProtocolOperationKind.RETIRE_SOURCE) {
            if (record == null) retire({ true }, authorized)
            else retireJournaledClientJob(TransferMoveStore(context), record, sourceClientId, target.id) { retire(it, authorized) }
        }
    }

    fun reconcileCopyTarget(target: ProtocolMoveTarget, receipt: ProtocolOperationReceiptOwner.Receipt) {
        val ownerCurrent = captureCopyOwner(target)
        if (busy || !receipt.canReconcile || !ownerCurrent()) return
        busy = true
        scope.launch {
            try {
                val row = target.createOperations().client.torrent(hash)
                if (!ownerCurrent()) return@launch
                if (row != null && !row.hash.equals(hash, ignoreCase = true))
                    throw java.io.IOException(tr("protocol_client_operations_panel.wrong_transfer_identity", "Wrong transfer identity"))
                when (receiptOwner.reconcileAfterRead(receipt.ticket, row != null)) {
                    ProtocolReceiptCheck.RELEASED -> {
                        if (notice == RECEIPT_SAVE_FAILURE) notice = null
                        onChanged()
                    }
                    ProtocolReceiptCheck.SAVE_FAILED -> notice = RECEIPT_SAVE_FAILURE
                    else -> Unit
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice = tr("protocol_client_operations_panel.could_not_check_the_destination_job_its",
                    "Could not check the destination job. Its previous Copy result remains unresolved.")
            } finally {
                busy = false
            }
        }
    }

    // Files are an explicit, bounded read of the exact hash: the Files button, or opening the Files view of Details.
    fun readFiles() {
        if (busy) return
        busy = true
        scope.launch {
            files = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { filesOf(operations, hash, fileEvidence) }
            } catch (cancel: CancellationException) { throw cancel } catch (failure: Exception) {
                notice = tr("protocol_client_operations_panel.files", "Files: {failure}", RemoteProtocolConnect.explain(failure)); null
            }
            draft = files.orEmpty().associate { it.index to it.priority }
            busy = false
        }
    }

    val activeSession = session
    val caps = activeSession?.capabilities.orEmpty()
    val enabled = current && !busy && !latched && activeSession != null
    val queueOnDevice = localQueueGeneration != null
    val inDetails = startsOpen()
    DetailsColumn(Modifier.testTag(ChunksSemantics.PROTOCOL_OPERATIONS), 8.dp) {
        if (!inDetails) Text(if (moveOnly && !queueOnDevice) tr("protocol_client_operations_panel.copy_or_move_from",
            "Copy or move from {clientLabel}",
            clientLabel) else tr("protocol_client_operations_panel.controls_on",
            "Controls on {clientLabel}",
            clientLabel),
            style = MaterialTheme.typography.titleSmall)
        ReceiptRestoreWarning(receiptOwner)
        sessionError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ChunksColors.Yellow) }
        if (!current) Text(tr("protocol_client_operations_panel.the_transfer_list_is_out_of_date",
            "The transfer list is out of date or locked. Refresh before changing this transfer."),
            style = MaterialTheme.typography.bodySmall)
        if (!current && onRefreshList != null) {
            val refreshStatus = when {
                listRefreshing -> tr("protocol_client_operations_panel.reading_the_transfer_list_on",
                    "Reading the transfer list on {clientLabel}…",
                    clientLabel)
                listRefreshFailed -> tr("protocol_client_operations_panel.could_not_read_the_transfer_list_on",
                    "Could not read the transfer list on {clientLabel}. Controls stay paused.",
                    clientLabel)
                else -> null
            }
            refreshStatus?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag(ChunksSemantics.PROTOCOL_REFRESH_LIST_STATUS)
                        .semantics { liveRegion = LiveRegionMode.Polite })
            }
            OutlinedButton(
                onClick = onRefreshList,
                enabled = !listRefreshing,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag(ChunksSemantics.PROTOCOL_REFRESH_LIST)
                    .semantics {
                        contentDescription = if (listRefreshing) tr("protocol_client_operations_panel.refreshing_the_transfer_list_on",
                            "Refreshing the transfer list on {clientLabel}",
                            clientLabel)
                            else tr("protocol_client_operations_panel.refresh_the_transfer_list_on_read_only",
                                "Refresh the transfer list on {clientLabel}; read only",
                                clientLabel)
                    }
            ) { Text(if (listRefreshing) tr("protocol_client_operations_panel.refreshing_transfer_list", "Refreshing transfer list…") else tr("protocol_client_operations_panel.refresh_transfer_list",
                "Refresh transfer list")) }
        }
        val transmission = operations.client as? TransmissionClient
        if (!moveOnly && current && activeSession != null && transmission != null) InSection(DetailsSection.PRIORITY) {
            TransmissionQueuePosition(transmission, hash, sourceGeneration, isOwnerCurrent)
        }
        val queueClient = operations.client as? ReviewedQueueClient
        val queueSupported = queueClient != null && if (queueOnDevice) queueClient is LocalTorrentClient else
            queueClient !is LocalTorrentClient && !moveOnly && activeSession != null && queueClient.ordersQueue(activeSession.version)
        if (current && queueClient != null && queueSupported) InSection(DetailsSection.PRIORITY) {
            if (queueOnDevice) Text(tr("protocol_client_operations_panel.review_the_current_sessions_native_download_order",
                "Review the current session’s native download order."),
                style = MaterialTheme.typography.bodySmall)
            val queueEnabled = !busy && !latched && (!queueOnDevice || !LocalMutationFence.revision.blockingState.value)
            ReviewedQueueOrderActions(queueClient, hash, localQueueGeneration ?: sourceGeneration, queueEnabled,
                isOwnerCurrent, mayCopy = {
                    !queueOnDevice || !LocalMutationFence.revision.blocksMutations()
                }) { reviewed, edge ->
                run(tr("common.change_queue_order", "Change queue order"), ProtocolOperationKind.QUEUE_ORDER) {
                    when (edge) {
                        is QueueOrderMove -> queueClient.moveInStoppedQueue(hash, reviewed, edge)
                        is QueuePositionTarget -> (queueClient as NumberedQueueClient).moveToStoppedPosition(hash, reviewed, edge)
                    }
                }
            }
        }
        val reviewedStart = admission?.takeIf { !moveOnly && capacityClient?.reviewsStarts(session?.version) == true }
        reviewedStart?.Host(clientLabel, current || busy && queueReadPending())
        val pieceMapVersion = session?.version
        if (!moveOnly && current && pieceMapVersion != null) {
            ProtocolPieceMapPanel(operations.client, pieceMapVersion, hash, sourceGeneration, isOwnerCurrent)
        }
        val linked = operations.client as? io.github.gamesbyian.chunks.rpc.Aria2Rpc.HeldSelection
        val aria = operations.client as? Aria2LifecycleClient
        if (!moveOnly && current && enabled && inDetails && transmission != null) InSection(DetailsSection.PRIORITY) {
            ClientTransferLimitsPanel(transmission, pieceMapVersion, hash, clientLabel, sourceClientId, sourceGeneration,
                isOwnerCurrent, remember { mutableStateOf(null) }, priorityOnly = true, run = ::run)
        }
        if (!moveOnly && current) InSection(DetailsSection.SPEED) {
            when {
                busy -> Text(tr("protocol_client_operations_panel.checking_previous_change",
                    "Checking the previous change before you can edit limits…"))
                latched -> Text(tr("protocol_client_operations_panel.check_previous_change_before_limits",
                    "Check the previous request before changing this transfer’s limits."))
                activeSession == null -> Text(if (sessionError == null)
                    tr("protocol_client_operations_panel.checking_supported_limits", "Checking which limits this client supports…")
                else tr("protocol_client_operations_panel.limits_could_not_be_checked",
                    "Couldn’t check which limits this client supports. Reopen transfer details to try again."))
                else -> TransferPolicyControls(operations.client, pieceMapVersion, hash,
                    clientLabel, sourceClientId, sourceGeneration, isOwnerCurrent, ::run)
            }
        }
        val reviewAria = aria?.needsQueueReview == true
        var pauseResults by remember(sourceClientId, sourceGeneration, hash) { mutableStateOf(emptyList<String>()) }
        if (current && aria != null) pauseResults.forEach { Text(it) }
        if (!moveOnly && aria != null && reviewAria && enabled && ClientCapability.START_STOP in caps) OnDetailsDashboard {
            key(aria, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision) {
                Aria2AdmissionActions(aria, clientLabel, isOwnerCurrent) { approval, selected ->
                    val action = if (approval.startsNow || selected.isNotEmpty()) tr("protocol_client_operations_panel.start_transfer",
                        "Start transfer") else tr("protocol_client_operations_panel.queue_transfer",
                        "Queue transfer")
                    run(action, ProtocolOperationKind.START) {
                        applyAria2Admission(operations, hash, approval, selected, sourceClientId, sourceGeneration,
                            receiptOwner) { pauseResults = it }
                    }
                }
            }
        }
        val listsFiles = ClientCapability.FILE_PRIORITIES in caps || linked?.hasProgress == true
        if (!moveOnly) ResponsiveActionGroup(maxColumns = 2) { cell ->
            if (ClientCapability.START_STOP in caps && !reviewAria) {
                val seedReady = (operations.client as? io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient)?.waitingSeed == true || waitingToSeed
                val waiting = observedStarted == null && (reviewedStart != null && waitingForDownload || aria?.waiting == true || seedReady)
                val start = !waiting && observedStarted != true
                DashboardAction(DetailsAction.START_STOP, cell) { tile -> ActionTile(if (waiting && aria != null) tr("protocol_client_operations_panel.pause_queued_transfer",
                    "Pause queued transfer") else if (waiting && seedReady) tr("protocol_client_operations_panel.stop_waiting_seed",
                    "Stop waiting seed") else if (waiting) tr("protocol_client_operations_panel.stop_queued_download",
                    "Stop queued download") else if (start) tr("common.start",
                    "Start") else tr("common.stop",
                    "Stop"),
                    if (start) ChunksColors.Green else ChunksColors.Purple,
                    onClick = {
                        if (start && reviewedStart != null) {
                            val approved = java.util.concurrent.atomic.AtomicBoolean()
                            runWithReceipt(tr("common.start", "Start"), ProtocolOperationKind.START, approved::get) {
                                reviewedStart.start(hash, operations, onReviewed = { approved.set(true) })
                            }
                        } else run(if (start) tr("common.start", "Start") else tr("common.stop", "Stop"), if (start) ProtocolOperationKind.START else ProtocolOperationKind.STOP) {
                            if (waiting) operations.stopWaiting(hash) else operations.setStarted(hash, start)
                        }
                    },
                    enabled = enabled && (waiting || observedStarted != null),
                    modifier = tile.heightIn(min = 48.dp).testTag(ChunksSemantics.PROTOCOL_START_STOP),
                    icon = if (start) R.drawable.chunks_glyph_play else R.drawable.chunks_glyph_stop, stacked = inDetails, compact = inDetails,
                    identity = tr("common.start_stop", "Start/Stop")) }
            }
            if (ClientCapability.RECHECK in caps) DashboardAction(DetailsAction.RECHECK, cell) { tile ->
                val recheck = { run(tr("common.recheck", "Recheck"), ProtocolOperationKind.RECHECK) { operations.recheck(hash) } }
                if (inDetails) ActionTile(tr("common.recheck", "Recheck"), ChunksColors.Yellow, onClick = recheck, enabled = enabled, modifier = tile,
                    icon = R.drawable.chunks_glyph_refresh, compact = true)
                else OutlinedButton(onClick = recheck, enabled = enabled, modifier = tile.heightIn(min = 56.dp)
                ) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("common.recheck", "Recheck")) }
            }
            if (listsFiles && !inDetails) ActionTile(
                if (files == null) tr("common.files", "Files") else tr("common.hide_files", "Hide files"), ChunksColors.Cyan,
                onClick = {
                    if (files != null) { files = null; draft = emptyMap() } else readFiles()
                },
                enabled = current && !busy, modifier = cell.heightIn(min = 48.dp)
                    .testTag(ChunksSemantics.PROTOCOL_PRIORITY_FILES),
                icon = R.drawable.chunks_glyph_folder, stacked = false, identity = tr("common.files", "Files"))
            if (ClientCapability.SET_LOCATION in caps && !inDetails) OutlinedButton(
                onClick = { relocating = !relocating },
                enabled = enabled, modifier = cell.heightIn(min = 56.dp)
                    .testTag(ChunksSemantics.PROTOCOL_SET_LOCATION), contentPadding = CompactButtonPadding
            ) { if (relocating) Text(tr("common.cancel", "Cancel")) else GlyphLabel(R.drawable.chunks_glyph_move, tr("protocol_client_operations_panel.change_folder",
                "Change folder…")) }
            if (ClientCapability.REMOVE in caps && !removeHosted) ReviewedRemoveTile(removeReview != null, enabled, cell) {
                removeReview = if (removeReview != null) null else ProtocolRemoveReview(
                    observedDownloadDirectory?.let { runCatching { ClientHashes.requireDirectory(it) }.getOrNull() })
                deleteData = false
            }
        }
        if (moveTargets.isNotEmpty() && (ClientCapability.EXPORT_JOB in caps || (moveOnly && session == null))) InSection(DetailsSection.COPY) {
            CopyOrMoveButton(sourceClientId, hash, showMove, current && !busy && !latched && (session != null || moveOnly)) {
                showMove = it
                sessionWanted = true
            }
        }
        if (receiptKey != null) OnDetailsDashboard { UnfinishedClientMoves(sourceClientId, receiptKey.hash, clientLabel, moveTargets,
            finishableCopy?.target?.id, current && !busy && !latched,
            { !receiptOwner.blocksWrite(ProtocolOperationReceiptOwner.Key(it.id, receiptKey.hash)) },
            operations, { currentOwner === operations && isOwnerCurrent() }) { record, target, job ->
            finishMove(target, record) { journal, authorized ->
                val destination = target.createOperations()
                ClientJobTransfer(operations, destination, sourceClientId, target.id)
                    .retireReviewed(record.infoHash, job, journal, authorized)
            }
        } }
        if (showMove) InSection(DetailsSection.COPY) {
            val copyHash = runCatching { ClientHashes.requireHash(hash) }.getOrNull()
            JobCopyChoice(operations.client, sourceClientId, clientLabel, moveTargets, routing.suggestion, copyHash, enabled && !busy)
            JobCopyTargets(moveTargets, routing.suggestion?.first) { target ->
                val targetKey = copyHash?.let { ProtocolOperationReceiptOwner.Key(target.id, it) }
                val targetReceipt = targetKey?.let(receiptOwner::receipt)
                val history = remember(sourceAliasScope, target.aliasScope, copyHash) {
                    if (sourceAliasScope == null || target.aliasScope == null || copyHash == null) null
                    else RoutingHistory(context.noBackupFilesDir, sourceAliasScope, target.aliasScope, copyHash)
                }
                if (history != null && current && target.aliasScope != null && sourceAliasScope != null && copyHash != null) {
                    key(history, operations, target.connectionWitness) {
                        val incoming = remember { RoutingHistory(context.noBackupFilesDir,
                            target.aliasScope, sourceAliasScope, copyHash) }
                        RoutingHistoryPanel(history, target, operations, copyHash, false, !busy, captureCopyOwner(target))
                        RoutingHistoryPanel(incoming, target, operations, copyHash, true, !busy, captureCopyOwner(target))
                    }
                }
                val localSource = operations.client is LocalTorrentClient && history != null
                var carryNames by remember(history, routingRegistration) { mutableStateOf(true) }
                if (localSource) {
                    androidx.compose.material3.FilterChip(carryNames, { carryNames = !carryNames }, enabled = enabled && !busy,
                        label = { Text(tr("protocol_client_operations_panel.keep_supported_local_filename_changes_for_review",
                            "Keep supported Local filename changes for review")) })
                    Text(tr("protocol_client_operations_panel.manual_job_copies_can_keep_up_to",
                        "Manual job copies can keep up to 32 original and preferred filenames on this device in the latest copy " +
                        "record for these accounts. No destination files change."))
                }
                val dispatchCopy: (LateRoute?) -> Unit = send@{ late ->
                    val key = targetKey ?: return@send
                    val rememberNames = localSource && carryNames && late == null
                    val connected = captureCopyOwner(target)
                    val ownerCurrent = { connected() && (late == null || late.current()) }
                    if (!enabled || busy || latched || !ownerCurrent()) return@send
                    val generation = RemoteCredentialLock.capture().toString()
                    val ticket = receiptOwner.begin(key, generation, ProtocolOperationKind.COPY_TARGET)
                        ?: return@send
                    inFlightReceipt.set(ticket)
                    busy = true
                    copied = null
                    val copyId = "copy:$sourceClientId:${target.id}:$hash"
                    val starting = tr("protocol_client_operations_panel.copying_job_to", "Copying job to {targetLabel}…", target.label)
                    notice = if (publishCommand(copyId, starting, running = true, verified = false)) null else starting
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        var terminal = false
                        fun finish(message: String, verified: Boolean) {
                            terminal = true
                            notice = if (publishCommand(copyId, message, running = false, verified = verified)) null else message
                        }
                        try {
                            val routeRecord = if (history == null) null else withContext(Dispatchers.IO) {
                                if (!ownerCurrent()) null else history.begin(if (late != null) RoutingHistory.Match.AUTOMATIC else when (routing.suggestion?.first) {
                                    null -> RoutingHistory.Match.MANUAL
                                    target.id -> RoutingHistory.Match.SUGGESTED
                                    else -> RoutingHistory.Match.OVERRIDE
                                })
                            }
                            if (late != null && routeRecord == null) {
                                if (ownerCurrent()) finish(tr("protocol_client_operations_panel.automatic_copy_blocked_check_prior_routing_history",
                                    "Automatic copy blocked. Check prior routing history and storage. Nothing sent."), false)
                                return@launch
                            }
                            if (!ownerCurrent()) return@launch
                            val attempt = performJobCopy(context, receiptOwner, ticket, operations, sourceClientId, target, hash,
                                start = observedStarted == true, late = late,
                                recordMatch = { proof -> withContext(Dispatchers.IO) {
                                    history != null && routeRecord != null && ownerCurrent() && history.record(routeRecord, proof)
                                } }, ownerCurrent = ownerCurrent)
                            val transfer = attempt.transfer
                            val result = attempt.result
                            val outcome = attempt.outcome
                            var aliasResult: TransferAliasStore.MoveAliasCarry? = null
                            var artResult: CarriedArt? = null
                            var message: String
                            var needsAttention = false
                            when (result) {
                                is ClientJobTransfer.CopyResult.Copied -> {
                                    copied = VerifiedMoveCopy(target, requireNotNull(transfer), result, attempt.record)
                                    message = tr("protocol_client_operations_panel.job_copied_to_confirmed_its_files_download",
                                        "Job copied to {targetLabel} (confirmed). Its files download there separately.{queued, " +
                                        "select, yes { It is waiting in that client's queue.} other {}}{note}",
                                        target.label, result.queued, result.note?.let { " $it." }.orEmpty())
                                    // Carry the device-local name only for the still-current pair.
                                    val carriedOver = carryJobPresentation(context, result.hash, sourceClientId, sourceAliasScope,
                                        target, ownerCurrent)
                                    if (carriedOver != null) {
                                        val (carried, art) = carriedOver
                                        aliasResult = carried
                                        artResult = art
                                        if (ownerCurrent() && art != null && art != CarriedArt.NONE)
                                            message += " " + art.routingResult()
                                        if (art == CarriedArt.UNCONFIRMED) needsAttention = true
                                        if (carried == TransferAliasStore.MoveAliasCarry.FAILED) {
                                            message += tr("protocol_client_operations_panel.its_chunks_display_name_was_not_copied",
                                                " Its Chunks display name was not copied.")
                                            needsAttention = true
                                        }
                                    }
                                    if (late == null && CarryJobRules.chosen(context)) CarryJobRules.carry(context, operations.client,
                                        sourceClientId, clientLabel, target, TorrentIdentity(result.hash, null), ownerCurrent)
                                        .forEach {
                                            message += " ${it.text}."
                                            if (!it.carried) needsAttention = true
                                        }
                                }
                                else -> message = ProtocolOperationText.describe(tr("common.copy_to", "Copy to {targetLabel}", target.label), outcome, target.label)
                            }
                            if (history != null) {
                                val recorded = settleJobCopyHistory(history, routeRecord, attempt, aliasResult, artResult, rememberNames,
                                    { it == routingRegistration }, ownerCurrent)
                                if (!recorded && ownerCurrent()) {
                                    message += tr("protocol_client_operations_panel.routing_history_unavailable",
                                        " Routing history unavailable.")
                                    needsAttention = true
                                }
                            }
                            if (ownerCurrent()) {
                                finish(message, result is ClientJobTransfer.CopyResult.Copied && !needsAttention &&
                                    receiptOwner.receipt(key)?.blocksWrites != true)
                                onChanged()
                            }
                        } catch (cancel: CancellationException) {
                            if (ownerCurrent()) finish(tr("protocol_client_operations_panel.copy_interrupted_check_the_destination_receipt_before",
                                "Copy interrupted. Check the destination receipt before retrying."), false)
                            throw cancel
                        } finally {
                            if (!terminal) operationActivity?.invoke(null)
                            receiptOwner.cancel(ticket)
                            inFlightReceipt.compareAndSet(ticket, null)
                            busy = false
                        }
                    }
                }
                if (operations.client is LocalTorrentClient && routingRegistration != null && history != null && copyHash != null) {
                    key(operations, routingRegistration, target.id, target.connectionWitness) {
                        LateRouteControl(copyHash, target, routingRegistration, routingMetadataPending,
                            enabled && targetReceipt?.blocksWrites != true && copied == null,
                            captureCopyOwner(target), dispatchCopy)
                    }
                }
                target.copyNote?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                OutlinedButton(onClick = { dispatchCopy(null) }, enabled = enabled && targetKey != null && targetReceipt?.blocksWrites != true,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag(ChunksSemantics.PROTOCOL_MOVE + "." + target.id)) {
                    Text(tr("common.copy_job_to", "Copy job to {targetLabel}", target.label))
                }
                if (targetReceipt != null) {
                    Text(targetReceipt.description(), style = MaterialTheme.typography.bodySmall)
                    if (targetReceipt.canReconcile) OutlinedButton(
                        onClick = { reconcileCopyTarget(target, targetReceipt) },
                        enabled = current && !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text(tr("common.check_job_on", "Check job on {targetLabel}", target.label)) }
                }
            }
            // A verified Copy can still have an unresolved durable destination receipt.
            // Recheck at dispatch as well as in the visible action.
            fun destinationClear(copy: VerifiedMoveCopy) = copyHash != null &&
                !receiptOwner.blocksWrite(ProtocolOperationReceiptOwner.Key(copy.target.id, copyHash))
            val evidence = routing.fileNames
            if (finishableCopy != null && evidence != null && finishableCopy.receipt.hash == hash &&
                destinationClear(finishableCopy)) {
                val owner = captureCopyOwner(finishableCopy.target)
                RememberRoutingChoice(finishableCopy.target, hash, evidence, enabled) {
                    owner() && copied === finishableCopy && destinationClear(finishableCopy)
                }
            }
            if (finishableCopy != null && destinationClear(finishableCopy)) Button(onClick = {
                finishMove(finishableCopy.target, finishableCopy.record) { journal, authorized ->
                    finishableCopy.transfer.retireSource(hash, finishableCopy.receipt, journal, authorized)
                }
                copied = null
            }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE)) {
                Text(tr("protocol_client_operations_panel.finish_move_remove_from_keep_files",
                    "Finish move: remove from {clientLabel} (keep files)",
                    clientLabel))
            }
        }
        if (!moveOnly && linked?.running == true) OnDetailsDashboard {
            Text(tr("protocol_client_operations_panel.stop_pauses_this_payload_and_can_change",
                "Stop pauses this payload and can change queue order. Other waiting jobs must be paused. Review paused files again " +
                "before resuming."))
            OutlinedButton(enabled = enabled, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                run(tr("common.stop_payload", "Stop payload"), ProtocolOperationKind.ARIA_PAYLOAD_STOP) { linked.changePayload(null) }
            }) { Text(tr("common.stop_payload", "Stop payload")) }
        }
        if (!moveOnly) InSection(DetailsSection.FILES) { ClientOrderWaiting(hash, FinishInOrderScopes.protocol(sourceClientId)) }
        if (!moveOnly && inDetails && (listsFiles || files != null)) InSection(DetailsSection.FILES) {
            ReadWhenShown(files == null, activeSession, spaced = !readBack, ready = current && !busy) { readBack = false; if (files == null) readFiles() }
            if (files == null) Text(if (busy) tr("protocol_client_operations_panel.reading_files_on",
                "Reading files on {clientLabel}…",
                clientLabel) else tr("protocol_client_operations_panel.the_file_list_isnt_read_yet",
                "The file list isn't read yet."),
                style = MaterialTheme.typography.bodySmall)
            PartRead(tr("protocol_client_operations_panel.files_on", "Files on {clientLabel}", clientLabel), tr("protocol_client_operations_panel.refresh_files", "Refresh files"), enabled = current && !busy, tag = ChunksSemantics.PROTOCOL_PRIORITY_FILES) { readFiles() }
        }
        ProtocolFileReview(if (moveOnly) null else files) { shown ->
            val levels = session?.filePriorities.orEmpty()
            val bandsOnly = session?.kind == io.github.gamesbyian.chunks.rpc.TorrentClientKind.BIGLYBT
            if (bandsOnly) BiglyPriorityNotice(ClientFilePriority.SKIP in levels)
            val selectionOnly = session?.kind == io.github.gamesbyian.chunks.rpc.TorrentClientKind.ARIA2
            val fixedSelection = linked?.hasProgress == true || ariaRegistration != null && shown.size < 2
            if (linked?.completedSelection == true) Text(tr("protocol_client_operations_panel.aria2_reports_the_selected_files_complete_resume",
                "aria2 reports the selected files complete. Resume can upload them and download repairs. Seed hash checking must be " +
                "on. File choices are locked."))
            else if (linked?.hasProgress == true) Text(tr("protocol_client_operations_panel.partial_download_review_the_existing_selection_and",
                "Partial download. Review the existing selection and reported bytes. File choices are locked."))
            else if (fixedSelection) Text(tr("protocol_client_operations_panel.aria2_selection_requires_at_least_two_files",
                "aria2 selection requires at least two files. Selection is read only here."))
            else if (selectionOnly) Text(tr("protocol_client_operations_panel.aria2_replaces_the_entire_paused_selection_keep",
                "aria2 replaces the entire paused selection. Keep at least one file wanted. Shared pieces may still download."))
            val selectingText = protocolFileTextMode(copyOwner, shown, current && !busy)
            val changed = shown.mapNotNull { file ->
                draft[file.index]?.takeIf { it != file.priority }?.let { file.index to it }
            }.toMap()
            if (!selectingText) RemoteFileActions(sourceClientId, clientLabel, hash, operations.client, current, copyOwner) {
                ProtocolPriorityRows(shown, draft, levels, bandsOnly, selectionOnly,
                    fixedSelection, linked?.hasProgress == true, enabled) { next ->
                    if (files === shown && !busy && isOwnerCurrent()) draft = next
                }
            }
            if (linked != null && !linked.running && !selectingText && changed.isEmpty()) {
                val action = if (linked.hasProgress) tr("common.resume", "Resume") else tr("common.start", "Start")
                Text(tr("protocol_client_operations_panel.can_allocate_files_contact_peers_and_share",
                    "{action} can allocate files, contact peers and share data. Check the folder for existing data in aria2 first. " +
                    "Requires an idle client, integrity checking on, and overwrite, unverified seeding and unselected file removal " +
                    "off.",
                    action))
                OutlinedButton(enabled = enabled && shown.any { it.priority == ClientFilePriority.NORMAL },
                    modifier = Modifier.heightIn(min = 48.dp), onClick = {
                        if (files === shown && shown.all { draft[it.index] == it.priority }) {
                            run(tr("protocol_client_operations_panel.payload", "{action} payload", action), ProtocolOperationKind.ARIA_PAYLOAD_START) { linked.changePayload(shown) }
                        }
                    }) { Text(tr("protocol_client_operations_panel.reviewed_files", "{action} reviewed files", action)) }
            }
            if (!selectingText && !fixedSelection) Button(
                onClick = {
                    val action = if (operations.client is io.github.gamesbyian.chunks.rpc.Aria2Rpc.HeldSelection)
                        ProtocolOperationKind.ARIA_SELECTION else ProtocolOperationKind.FILE_PRIORITIES
                    run(tr("common.file_priorities", "File priorities"), action) {
                        operations.setReviewedFilePriorities(hash, shown, changed)
                    }
                    files = null
                    readBack = true
                },
                enabled = enabled && changed.isNotEmpty() && (!(selectionOnly || bandsOnly) || shown.any {
                    (draft[it.index] ?: it.priority) != ClientFilePriority.SKIP
                }),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text(tr("protocol_client_operations_panel.apply_priority_change",
                "Apply {changedCount} priority change{changedCount, plural, one {} other {s}}",
                changed.size)) }
            val bigly = operations.client as? io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
            val folders = remember(operations) { bigly?.folders() }
            val named = remember(shown, folders) { folders?.laidOut(shown) ?: shown }
            if (!selectingText) RemoteFileRenameEditor(folders ?: operations.client, named, clientLabel, enabled,
                RemoteRenameUndo.offer(sourceClientId, hash, named)) { changes ->
                run(tr("common.rename", "Rename"), ProtocolOperationKind.RENAME_FILES) {
                    (folders?.let(::ClientOperations) ?: operations).rename(hash, named, changes).also { result ->
                        if (result is ClientOperationOutcome.Verified) RemoteRenameUndo.confirmed(sourceClientId, hash, changes)
                    }
                }
                files = null
                readBack = true
            }
            // Finish in Order through the same shared workflow: one guarded,
            // verified priorities write per step, never retried.
            val levelsNow = session?.filePriorities
            if (!bandsOnly && !selectingText && levelsNow != null && ClientFilePriority.HIGH in levelsNow && ClientCapability.FILE_PRIORITIES in caps &&
                shown.none { it.completedBytes == null }) {
                val asLocal = remember(shown) { shown.map(ClientFinishInOrderPort::asPlannerFile) }
                val action = remember(operations, receiptOwner) {
                    java.util.concurrent.atomic.AtomicReference<FinishInOrderAction?>()
                }
                ServerFinishInOrderPanel(
                    hash = hash, scope = FinishInOrderScopes.protocol(sourceClientId), asLocal = asLocal,
                    stale = !current || busy || latched,
                    intro = if (ClientFilePriority.LOW in levelsNow)
                        tr("protocol_client_operations_panel.on_the_current_file_gets_high_the",
                            "On {clientLabel} the current file gets High, the next stays Normal and later ones get Low. It moves on " +
                            "while Chunks is open and connected to this client.",
                            clientLabel)
                    else tr("common.on_the_current_file_gets_high_and",
                        "On {clientLabel} the current file gets High and the rest stay Normal. It moves on while Chunks is open and " +
                        "connected to this client.",
                        clientLabel),
                    isActive = { index -> shown.firstOrNull { it.index == index }?.priority == ClientFilePriority.HIGH },
                    twoBands = ClientFilePriority.LOW !in levelsNow,
                    step = { store ->
                        action.get()?.let { active ->
                            withContext(RemoteWriteOwnerFence(active.ownerCurrent)) {
                                stepClientFinishInOrder(operations, levelsNow, store, hash, active.ownerCurrent, sourceClientId)
                            }
                        }
                    },
                    onMutationStarted = {
                        if (busy || latched || !current || !isOwnerCurrent()) false
                        else {
                            val lease = receiptOwner.reservePolicy(sourceClientId, hash, ProtocolOperationKind.FINISH_IN_ORDER)
                            if (lease == null) false
                            else {
                                val policyEpoch = TransferPrivacyPolicyStore.revision
                                val lifecycleEpoch = TransferPrivacyRuntime.lifecycleRevision
                                val credentialEpoch = RemoteCredentialLock.capture()
                                action.set(FinishInOrderAction(lease) {
                                    currentOwner === operations && isOwnerCurrent() &&
                                        RemoteCredentialLock.current(credentialEpoch) &&
                                        policyEpoch == TransferPrivacyPolicyStore.revision &&
                                        lifecycleEpoch == TransferPrivacyRuntime.lifecycleRevision
                                })
                                busy = true
                                true
                            }
                        }
                    },
                    mutationCurrent = { action.get()?.ownerCurrent?.invoke() == true },
                    onSettled = {
                        action.getAndSet(null)?.lease?.close()
                        busy = false
                        files = null
                        readBack = true
                        onChanged()
                    })
            }
        }
        val placed = remember(operations) {
            (operations.client as? io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient)?.folders()?.let(::ClientOperations) ?: operations
        }
        if (!moveOnly && (relocating || inDetails && ClientCapability.SET_LOCATION in caps)) InSection(DetailsSection.STORAGE) {
          ChangeFolderForm(placed.client, hash, clientLabel, !busy, enabled) { dir, moveFiles ->
            relocating = false
            run(if (moveFiles) tr("protocol_client_operations_panel.move_files_to_the_new_folder", "Move files to the new folder") else tr("common.change_folder", "Change folder"),
                if (moveFiles) ProtocolOperationKind.MOVE_FILES else ProtocolOperationKind.SET_LOCATION) {
                placed.setLocation(hash, dir, moveFiles)
            }
          }
        }
        if (!moveOnly) ClientFileCheckPanel(fileCheck, operations.client, hash, clientLabel, ClientCapability.RECHECK in caps, enabled,
            { currentReadOwner === operations && isOwnerCurrent() },
            { run(tr("common.recheck", "Recheck"), ProtocolOperationKind.RECHECK) { operations.recheck(hash) } }, onChanged)
        val removal = removeReview
        if (!moveOnly && removal != null) {
            ProtocolRemoveConfirmation(operations.client, clientLabel, hash, removal.directory, aria = ariaRegistration != null,
                canDelete = ClientCapability.REMOVE_WITH_DATA in caps, deleteData, { deleteData = it }, enabled) { folder ->
                removeReview = null
                if (folder != null) run(tr("common.remove_and_delete_files", "Remove and delete files"), ProtocolOperationKind.REMOVE_DATA) {
                    operations.removeReviewedPayload(hash, folder)
                } else run(tr("common.remove", "Remove"), ProtocolOperationKind.REMOVE) { operations.remove(hash, deleteData = false) }
            }
        }
        if (!moveOnly && transmission != null && observedStarted == false && copyOwner != null &&
            observedDownloadDirectory != null && recoveryActivity != null && receiptKey != null &&
            activeSession?.version == io.github.gamesbyian.chunks.rpc.TransmissionPieceStates.VERSION) {
            InSection(DetailsSection.STORAGE) {
                TransmissionRecoveryPanel(transmission, hash, sourceClientId, clientLabel, observedDownloadDirectory,
                    enabled, copyOwner,
                    acquire = {
                        if (busy || latched || !isOwnerCurrent()) false
                        else receiptOwner.begin(receiptKey, sourceGeneration, ProtocolOperationKind.SET_LOCATION)?.let {
                            inFlightReceipt.set(it)
                            busy = true
                            true
                        } ?: false
                    },
                    settle = {
                        inFlightReceipt.getAndSet(null)?.let(receiptOwner::cancel)
                        busy = false
                    },
                    ownerCurrent = { currentOwner === operations && isOwnerCurrent() },
                    folderPicker = remoteFolderPicker, activity = recoveryActivity,
                    beginWrite = { inFlightReceipt.get()?.let(receiptOwner::possibleWrite) == true },
                    settleReceipt = { result ->
                        inFlightReceipt.get()?.let { ticket ->
                            if (settleRecoveryReceipt(receiptOwner, receiptKey, ticket, result) && isOwnerCurrent()) onChanged()
                        }
                    })
            }
        }
        if (!moveOnly) TransferChecks(operations.client, hash, clientLabel, sourceClientId, observedStarted, current, enabled,
            isOwnerCurrent, unfinished, transferName, remoteFolderPicker, copyOwner)
        val operationStatus = if (retained?.phase == ProtocolOperationReceiptOwner.Phase.POLICY_RUNNING)
            retained.description() else notice ?: localQueueNotice ?: retained?.description()
        operationStatus?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag(ChunksSemantics.PROTOCOL_OPERATION_STATUS))
        }
        if (retained?.canReconcile == true) {
            Text(tr("protocol_client_operations_panel.commands_are_paused_until_a_read_only",
                "Commands are paused until a read-only check."),
                style = MaterialTheme.typography.bodySmall, color = ChunksColors.Yellow)
            OutlinedButton(onClick = ::reconcile, enabled = !busy && canReconcile,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(tr("protocol_client_operations_panel.check_this_transfer_without_changing_it",
                    "Check this transfer without changing it"))
            }
        }
    }
}

/** Read-only checks and sharing for one transfer, below its controls: peers, trackers, sources, files here and its definition. */
@Composable
private fun TransferChecks(client: TorrentClient, hash: String, clientLabel: String, sourceClientId: String, observedStarted: Boolean?,
                           current: Boolean, enabled: Boolean, isOwnerCurrent: () -> Boolean, unfinished: Boolean, transferName: String?,
                           remoteFolderPicker: RemotePathFolderPicker?, copyOwner: DetailCopyOwner?) {
    InSection(DetailsSection.PEERS) {
        RemotePeerChecks(hash, clientLabel, current = current, client = client, copyOwner = copyOwner)
        if (client.supportsPeerBans || client.supportsPeerAdd)
            RemoteDetailsPeers(hash, clientLabel, current = current, client = client) { TimedSwitchTarget.saved(it, sourceClientId) }
        else Text(tr("protocol_client_operations_panel.gives_chunks_no_way_to_add_disconnect",
            "{clientLabel} gives Chunks no way to add, disconnect or ban a single peer.",
            clientLabel),
            style = MaterialTheme.typography.bodySmall)
        RemoteAnnounceControl(hash, clientLabel, sourceClientId, enabled, client, ownerCurrent = isOwnerCurrent)
        if (client.reportsTrackerStatus)
            RemoteTrackerStatusCheck(hash, clientLabel, current = current, client = client, copyOwner = copyOwner)
    }
    RemoteDetailsSources(hash, clientLabel, sourceClientId, current, client, isOwnerCurrent)
    InSection(DetailsSection.DIAGNOSTICS) {
        RemoteStallControl(hash, clientLabel, sourceClientId, observedStarted == true, enabled, client, isOwnerCurrent, unfinished)
    }
    // F03.24: find this transfer's files in a folder this device can read; read-only, proven by piece hashes.
    if (client.reportsMetainfo) InSection(DetailsSection.STORAGE) {
        val picker = remoteFolderPicker ?: key(hash, sourceClientId) { rememberRemotePathFolderPicker() }
        RemoteFilesOnThisDevice(hash, clientLabel, sourceClientId, current = current, client = client,
            copyOwner = copyOwner, folderPicker = picker)
    }
    // F08.13: the client's own exported definition, reviewed as host names, or shared as a copy without trackers.
    InSection(DetailsSection.SHARE) {
        if (client.reportsMetainfo) {
            MetainfoReviewSection(hash, read = { client.metainfo(hash) }, enabled = current,
                reviewTag = ChunksSemantics.PROTOCOL_METAINFO_REVIEW, shareTag = ChunksSemantics.PROTOCOL_METAINFO_SHARE,
                explainFailure = RemoteProtocolConnect::explain, copyOwner = copyOwner)
        } else if (transferName != null) {
            // Clients that export no definition still share the exact identity as a trackerless magnet.
            TransferMagnetShareSection(hash, transferName, isPrivate = null, enabled = current,
                tag = ChunksSemantics.PROTOCOL_METAINFO_SHARE)
            if (client.sourceKinds.isNotEmpty()) ReportedAddressShareSection(hash, transferName, client,
                clientLabel, enabled = current, copyOwner = copyOwner, tag = ChunksSemantics.PROTOCOL_METAINFO_SHARE)
        }
    }
}

private class ProtocolRemoveReview(val directory: String?)

/** What removal does, and its confirmation. [confirm] receives the reviewed folder only when its files go too. */
@Composable
private fun ProtocolRemoveConfirmation(
    client: TorrentClient, clientLabel: String, hash: String, folder: String?, aria: Boolean, canDelete: Boolean,
    deleteData: Boolean, choose: (Boolean) -> Unit, enabled: Boolean, confirm: (String?) -> Unit
) {
    Text(tr("protocol_client_operations_panel.remove_this_transfer_from_by_default_its",
        "Remove this transfer from {clientLabel}? By default its downloaded files stay on the remote client.",
        clientLabel),
        style = MaterialTheme.typography.bodySmall)
    if (aria) Text(tr("protocol_client_operations_panel.remove_only_this_paused_aria2_job_from",
        "Remove only this paused aria2 job from the running session. Other jobs must be paused. A previous session file can restore " +
        "the job on restart. Chunks cannot delete aria2 payloads."),
        style = MaterialTheme.typography.bodySmall)
    if (client.kind == io.github.gamesbyian.chunks.rpc.TorrentClientKind.BIGLYBT)
        Text(tr("protocol_client_operations_panel.biglybt_removes_only_this_stopped_job_chunks",
            "BiglyBT removes only this stopped job. Chunks cannot verify remote files or BiglyBT's own removal rules."))
    if (canDelete && folder != null) Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = deleteData, enabled = enabled, role = Role.Checkbox, onValueChange = choose),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox("ProtocolClientOperationsPanel.1", checked = deleteData, onCheckedChange = null)
        Text(tr("protocol_client_operations_panel.also_delete_its_downloaded_files_on_the",
            "Also delete its downloaded files on the remote client"), modifier = Modifier.padding(start = 8.dp))
    }
    if (deleteData && folder != null) {
        Text(tr("protocol_client_operations_panel.folder_on", "Folder on {clientLabel}: {folder}", clientLabel, folder), style = MaterialTheme.typography.bodySmall)
        RemoteDeleteSpace(hash, clientLabel, client)
    }
    val confirmSensitive = rememberSensitiveActionGate()
    Button(
        onClick = {
            if (!deleteData) confirm(null)
            else if (folder != null) confirmSensitive(tr("common.delete_this_transfers_files", "Delete this transfer's files")) { confirm(folder) }
        },
        enabled = enabled, colors = RemovalColours.button(files = deleteData),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.PROTOCOL_REMOVE_CONFIRM)
    ) { Text(if (deleteData) tr("common.remove_and_delete_files", "Remove and delete files") else tr("common.remove_keep_files", "Remove, keep files")) }
}

/** Only the draft changes here. Apply always checks the original complete file roster. */
@Composable
internal fun ProtocolPriorityRows(files: List<ClientFile>, draft: Map<Int, ClientFilePriority>,
    levels: Set<ClientFilePriority>, bigly: Boolean, aria: Boolean, fixed: Boolean, progress: Boolean,
    enabled: Boolean, edit: (Map<Int, ClientFilePriority>) -> Unit) {
    var query by remember(files) { mutableStateOf("") }
    var changesOnly by remember(files) { mutableStateOf(false) }
    var requested by remember(files, query, changesOnly) { mutableStateOf(0) }
    val sorted = remember(files) { files.sortedBy { it.index } }
    val changes = sorted.filter { (draft[it.index] ?: it.priority) != it.priority }
    val rows = if (changesOnly) changes else if (query.isBlank()) sorted else
        sorted.filter { it.path.contains(query.trim(), ignoreCase = true) }
    val page = FilePages.selectLoaded(rows.size, requested)
    if (files.size >= 6) {
        if (!changesOnly) ClearableTransferSearchField(query, { query = it.take(256) }, tr("protocol_client_operations_panel.filter_files_by_path",
            "Filter files by path"))
        if (fixed) Text(tr("protocol_client_operations_panel.of_files", "{rowsCount} of {filesCount} files", rows.size, files.size))
        else {
            Text(tr("protocol_client_operations_panel.of_files_draft_changes_across_all_pages",
                "{rowsCount} of {filesCount} files · {changesCount} draft changes across all pages. Apply includes hidden changes.",
                rows.size, files.size, changes.size),
                style = MaterialTheme.typography.bodySmall)
            if (changesOnly || changes.isNotEmpty()) OutlinedButton(
                onClick = { changesOnly = !changesOnly }, modifier = Modifier.heightIn(min = 48.dp)
            ) { Text(if (changesOnly) tr("protocol_client_operations_panel.back_to_file_list", "Back to file list") else tr("protocol_client_operations_panel.show_all_draft_changes",
                "Show all draft changes")) }
        }
    }
    if (!fixed && changes.isNotEmpty()) OutlinedButton(enabled = enabled,
        onClick = { edit(files.associate { it.index to it.priority }); changesOnly = false },
        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("protocol_client_operations_panel.discard_draft_changes",
            "Discard draft changes")) }
    RemoteFilePagerControls(page, rows.size, { requested = page.number - 1 }, { requested = page.number + 1 })
    for (file in rows.subList(page.firstIndex, page.endExclusive)) {
        if (fixed) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FileTypeMark(file.path)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(file.path + " · " + priorityLabel(file.priority) +
                        if (progress) tr("protocol_client_operations_panel.of_bytes",
                            " · {completedBytes} of {sizeBytes} bytes",
                            file.completedBytes, file.sizeBytes) else "")
                    val done = file.completedBytes
                    if (progress && done != null && file.sizeBytes > 0) FileProgressLine(done.toFloat() / file.sizeBytes,
                        file.priority != ClientFilePriority.SKIP, Modifier.fillMaxWidth())
                }
                FileActionsButton(ListedFile(file.index, file.path, file.sizeBytes, file.completedBytes))
            }
            continue
        }
        val chosen = draft[file.index] ?: file.priority
        val display = if (bigly || aria) "#${file.index} · ${file.path}" else file.path
        val order = ClientFilePriority.entries.filter {
            if (it == ClientFilePriority.SKIP && bigly) it in levels &&
                (file.priority == ClientFilePriority.SKIP || file.completedBytes == 0L)
            else it == ClientFilePriority.SKIP || it in levels
        }
        val before = if (chosen != file.priority) priorityLabel(file.priority) + " → " else ""
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FileTypeMark(file.path)
            Column(Modifier.weight(1f)) {
                val name = display.substringAfterLast('/')
                val folder = display.dropLast(name.length).trimEnd('/')
                Text(name, style = MaterialTheme.typography.bodyMedium)
                if (folder.isNotEmpty()) Text(folder, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            }
            OutlinedButton(
                onClick = { edit(draft + (file.index to order[(order.indexOf(chosen) + 1) % order.size])) },
                enabled = enabled && order.size > 1, contentPadding = CompactButtonPadding,
                modifier = Modifier.widthIn(min = 84.dp, max = 140.dp).heightIn(min = 48.dp).semantics {
                    contentDescription = tr("protocol_client_operations_panel.priority_tap_to_change",
                        "{display}, priority {chosenName}. Tap to change",
                        display, chosen.name.lowercase())
                }
            ) { Text(before + priorityLabel(chosen)) }
            FileActionsButton(ListedFile(file.index, file.path, file.sizeBytes, file.completedBytes))
        }
    }
}

private fun priorityLabel(p: ClientFilePriority) = when (p) {
    ClientFilePriority.SKIP -> tr("common.skip", "Skip")
    ClientFilePriority.LOW -> tr("common.low", "Low")
    ClientFilePriority.NORMAL -> tr("common.normal", "Normal")
    ClientFilePriority.HIGH -> tr("common.high", "High")
}

private suspend fun filesOf(operations: ClientOperations, hash: String,
                            evidence: io.github.gamesbyian.chunks.media.DetailFileEvidenceSink?): List<ClientFile> =
    operations.files(hash).also { files ->
        if (evidence != null) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            evidence.offer(hash, files.map { io.github.gamesbyian.chunks.media.MediaFileHint(it.path, it.sizeBytes.takeIf { s -> s >= 0 }) })
        }
    }

@Composable
private fun Aria2AdmissionActions(
    registration: Aria2LifecycleClient, label: String, current: () -> Boolean,
    queue: (Aria2Admission, List<Aria2Rpc.Torrent>) -> Unit
) {
    val scope = rememberCoroutineScope()
    val credentials = remember { RemoteCredentialLock.capture() }
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    fun valid() = current() && RemoteCredentialLock.current(credentials) &&
        policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
    var review by remember { mutableStateOf<Aria2Admission?>(null) }
    var reading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val shown = review
    if (shown == null) {
        OutlinedButton(onClick = {
            if (!reading && valid()) {
                reading = true
                failed = false
                scope.launch {
                    try {
                        val value = registration.reviewQueue()
                        if (valid()) review = value
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        failed = true
                    } finally { reading = false }
                }
            }
        }, enabled = !reading, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(if (reading) tr("protocol_client_operations_panel.checking_aria2_queue", "Checking aria2 queue…") else tr("common.review_aria2_queue", "Review aria2 queue"))
        }
        if (failed) Text(tr("protocol_client_operations_panel.could_not_confirm_a_fixed_limit_with",
            "Could not confirm a fixed limit with only BitTorrent jobs active and all waiting jobs paused. Refresh to review again."),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    } else {
        Aria2AdmissionReview(shown, label, cancel = { review = null }) { chosen ->
            if (shown === review && valid()) {
                review = null
                queue(shown, chosen)
            }
        }
    }
}

@Composable
internal fun Aria2AdmissionReview(
    shown: Aria2Admission, label: String, cancel: () -> Unit, submit: (List<Aria2Rpc.Torrent>) -> Unit
) {
    var filter by remember(shown) { mutableStateOf("") }
    var excluded by remember(shown) { mutableStateOf(emptySet<String>()) }
    var selected by remember(shown) { mutableStateOf(emptySet<String>()) }
    var confirming by remember(shown) { mutableStateOf(false) }
    fun display(job: Aria2Rpc.Torrent) = job.name.filterNot {
        it.category == CharCategory.FORMAT || it.category == CharCategory.LINE_SEPARATOR ||
            it.category == CharCategory.PARAGRAPH_SEPARATOR
    }
    val chosen = shown.candidates.filter { it.gid in selected }
    val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Text(tr("protocol_client_operations_panel.start", "Start · {label} · {infoHash}", label, shown.target.infoHash))
    if (shown.detached > 0)
        Text(tr("protocol_client_operations_panel.active_seeds_outside_the_slot_limit_pausing",
            "Active seeds outside the slot limit · {detached}. Pausing them would not free a slot.",
            shown.detached))
    if (shown.startsNow) {
        Text(tr("protocol_client_operations_panel.of_slots_are_active_starting_now_can",
            "{occupied} of {limit} slots are active. Starting now can allocate files immediately. Other jobs will keep their places " +
            "relative to each other.",
            shown.occupied, shown.limit))
    } else {
        Text(tr("protocol_client_operations_panel.all_slots_are_active", "All {limit} slots are active.", shown.limit))
        if (selected.isEmpty()) Text(tr("protocol_client_operations_panel.this_transfer_stays_at_position_of_in",
            "This transfer stays at position {position} of {shownCount} in the waiting list, including paused jobs. No other job will " +
            "be paused. It can start and allocate files as soon as a slot opens, even during confirmation.",
            shown.position, shown.size))
        if (confirming) {
            Text(tr("protocol_client_operations_panel.pause_before_starting_each_moves_to_the",
                "Pause {chosenCount} before starting. Each moves to the front of the waiting list and stays paused until resumed. " +
                "Earlier pauses remain if a later step fails. Starting can allocate files immediately.",
                chosen.size))
            chosen.forEach { Text(tr("protocol_client_operations_panel.pause", "Pause · {value} · {infoHash}", display(it), it.infoHash)) }
            Text(tr("protocol_client_operations_panel.active_slots_after_start_of",
                "Active slots after Start · {occupied} of {limit}",
                shown.occupied - chosen.size + 1, shown.limit))
            OutlinedButton(onClick = { confirming = false }, modifier = touch) { Text(tr("common.edit_choices", "Edit choices")) }
        } else {
            Text(tr("protocol_client_operations_panel.select_active_transfers_to_pause_and_free",
                "Select active transfers to pause and free a slot, or leave all unselected to wait."))
            val matches = shown.candidates.filter { matchesCapacitySearch(filter, display(it), it.infoHash) }
                .mapTo(mutableSetOf()) { it.gid }
            if (shown.candidates.size > 1) {
                ClearableTransferSearchField(filter, { filter = it.take(200) }, tr("common.find_active_transfers_by_name_or_hash",
                    "Find active transfers by name or hash"))
                Text(tr("protocol_client_operations_panel.matches_selected_excluded_selected_transfers_stay_visibl",
                    "{matchesCount} matches · {selectedCount} selected · {excludedCount} excluded. Selected transfers stay visible.",
                    matches.size, selected.size, excluded.size))
                val eligible = matches - excluded
                ResponsiveActionGroup(maxColumns = 2) { cell ->
                    OutlinedButton(onClick = { selected = selected + eligible }, enabled = eligible.isNotEmpty(), modifier = cell) {
                        Text(tr("protocol_client_operations_panel.select_eligible_matches_for_pause", "Select eligible matches for Pause"))
                    }
                    OutlinedButton(onClick = { selected = emptySet() }, enabled = selected.isNotEmpty(), modifier = cell) {
                        Text(tr("common.clear_selection", "Clear selection"))
                }
                }
            }
            shown.candidates.filter { it.gid in matches || it.gid in selected }.forEach { job ->
                val checked = job.gid in selected
                val blocked = job.gid in excluded
                val status = when {
                    job.metadataPending -> tr("common.fetching_metadata", "Fetching metadata")
                    job.seeder == true -> tr("common.seeding", "Seeding")
                    else -> tr("common.active", "Active")
                }
                Text(status + (job.totalBytes?.let { " · ${io.github.gamesbyian.chunks.model.Units.bytes(it)}" } ?: ""))
                if (shown.candidates.size > 1) {
                    OutlinedButton(onClick = {
                        selected = selected - job.gid
                        excluded = if (blocked) excluded - job.gid else excluded + job.gid
                    }, modifier = touch) {
                        Text(tr("protocol_client_operations_panel.allow_selection",
                            "{blocked, select, yes {Allow selection} other {Exclude}} · {job} · {infoHash}",
                            blocked, display(job), job.infoHash))
                    }
                }
                if (!blocked) Column(touch.toggleable(checked, role = Role.Checkbox, onValueChange = {
                    selected = if (it) selected + job.gid else selected - job.gid
                })) {
                    Checkbox("ProtocolClientOperationsPanel.2", checked, onCheckedChange = null)
                    Text(tr("protocol_client_operations_panel.pause_2", "Pause · {job} · {infoHash}", display(job), job.infoHash))
                }
            }
        }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = {
            if (chosen.isNotEmpty() && !confirming) confirming = true
            else if (chosen.none { it.gid in excluded }) submit(chosen)
        }, modifier = place) {
            Text(when {
                confirming -> tr("protocol_client_operations_panel.confirm_pauses_and_start", "Confirm pauses and start")
                chosen.isNotEmpty() -> tr("protocol_client_operations_panel.review_pauses_and_start", "Review pauses and start")
                shown.startsNow -> tr("protocol_client_operations_panel.start_in_available_slot", "Start in available slot")
                else -> tr("protocol_client_operations_panel.queue_when_a_slot_opens", "Queue when a slot opens")
            })
        }
        OutlinedButton(onClick = cancel, modifier = place) {
            Text(tr("protocol_client_operations_panel.keep_paused", "Keep paused"))
        }
    }
}

@Composable
private fun BiglyPriorityNotice(canSkip: Boolean) {
    Text(tr("protocol_client_operations_panel.biglybt_reports_low_normal_or_high_for",
        "BiglyBT reports Low, Normal or High for wanted files. Applying a change replaces that file’s exact priority, including " +
        "custom values. A priority does not promise download order."))
    if (canSkip) Text(tr("protocol_client_operations_panel.skip_is_limited_to_files_with_no",
        "Skip is limited to files with no reported bytes. BiglyBT may still create the file or fill shared pieces. Keep at least one " +
        "file wanted."))
    else Text(tr("protocol_client_operations_panel.downloads_and_seeds_have_separate_queue_positions",
        "Downloads and seeds have separate queue positions. All files must stay wanted in this review."))
}

@Composable
private fun BiglySequentialPanel(client: io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient,
    hash: String, generation: String, ownerCurrent: () -> Boolean, apply: (Boolean) -> Unit) {
    if (client.rateLimitsBlockSelection(hash)) {
        Text(tr("protocol_client_operations_panel.change_file_selection_priorities_and_sequential_download",
            "Change file selection, priorities and sequential download in BiglyBT. Its web plugin can clear transfer speed limits, " +
            "and Chunks couldn’t confirm both limits are off."))
        return
    }
    val current = client.sequential(hash) ?: return
    key(client, hash, generation, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision) {
        SequentialPreferenceForm(PortableNativeSettings.Client.BIGLYBT_TRANSFER, client, current, ownerCurrent, apply = apply)
    }
}

@Composable
private fun TransferPolicyControls(client: io.github.gamesbyian.chunks.rpc.TorrentClient, version: String?,
    hash: String, clientLabel: String, sourceClientId: String, sourceGeneration: String, isOwnerCurrent: () -> Boolean,
    run: (String, ProtocolOperationKind, suspend () -> ClientOperationOutcome) -> Unit
) {
    // A write retires all live controls. Only the validated numbers survive a fresh review
    // in the same current Details session, never the target, draft or permission.
    val comparison = rememberTransferComparison(client, sourceClientId, sourceGeneration, hash)
    val settings = client as? TransferSettingsClient
    val qbit = (client as? QBittorrentClient)?.takeIf { version in QBittorrentClient.v1TransferSettingsVersions }
    val limits = (client as? io.github.gamesbyian.chunks.rpc.Aria2LimitOwner)?.takeIf { it.supportsLimits(hash) }
    if (settings?.changesTransferSettings(version) != true && qbit == null && limits == null) {
        Text(tr("protocol_client_operations_panel.no_individual_speed_editor",
            "Chunks can’t change individual download or upload speed limits for this transfer."),
            style = MaterialTheme.typography.bodySmall)
    }
    ClientTransferLimitsPanel(client, version, hash, clientLabel, sourceClientId, sourceGeneration, isOwnerCurrent,
        comparison, run = run)
    if (qbit != null) V1CapControls(qbit, hash, clientLabel, sourceClientId, sourceGeneration, isOwnerCurrent, run)
    if (limits != null) {
        key(limits, sourceClientId, sourceGeneration, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.visibilityRevision) {
            Aria2TransferLimitPanel(limits, clientLabel, isOwnerCurrent, comparison) { before, field, target ->
                val kind = if (limits is io.github.gamesbyian.chunks.rpc.Aria2Rpc.HeldSelection)
                    ProtocolOperationKind.ARIA_MAGNET_LIMIT else ProtocolOperationKind.TRANSFER_LIMIT
                run(tr("protocol_client_operations_panel.transfer_limit",
                    "Transfer limit · {fieldLabel} · {fieldDisplay}",
                    field.label, field.display(target)), kind) {
                    limits.changeLimit(hash, before, field, target)
                }
            }
        }
    }
    val bigly = client as? io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
    if (bigly != null) {
        BiglySequentialPanel(bigly, hash, sourceGeneration, isOwnerCurrent) { desired ->
            run(tr("protocol_client_operations_panel.turn_sequential_download_on",
                "Turn sequential download {desired, select, yes {on} other {off}}",
                desired), ProtocolOperationKind.BIGLY_SEQUENTIAL) {
                bigly.changeSequential(hash, desired)
            }
        }
    }
}

/** Reordering the suggestion must retain each account's own draft, history and connection. */
@Composable
private fun JobCopyTargets(targets: List<ProtocolMoveTarget>, suggested: String?,
                           actions: @Composable (ProtocolMoveTarget) -> Unit) {
    targets.sortedByDescending { it.id == suggested }.forEach { target ->
        key(target.id, target.connectionWitness) { actions(target) }
    }
}

@Composable
private fun JobCopySummary(clientLabel: String, moveTargets: List<ProtocolMoveTarget>,
    routingSuggestion: Pair<String, String>?, copyHash: String?) {
    Text(tr("protocol_client_operations_panel.copies_only_the_torrent_job_the_other",
        "Copies only the torrent job. The other client downloads its files itself; nothing on {clientLabel} is changed unless you " +
        "then remove it here.",
        clientLabel),
        style = MaterialTheme.typography.bodySmall)
    Text(tr("protocol_client_operations_panel.skipped_files_and_priorities_go_along_where",
        "Skipped files and priorities go along where the other client can store them. A copy that would lose skipped files stays " +
        "stopped."),
        style = MaterialTheme.typography.bodySmall)
    Text(tr("protocol_client_operations_panel.if_automatic_artwork_and_title_lookup_is",
        "If automatic artwork and title lookup is off for this job, Chunks keeps it off at the destination. That preference can " +
        "remain even if Add is unconfirmed. Copying never turns lookup on. After confirmation Chunks carries supported title choices, " +
        "imported images and category tiles to an unassigned destination. These stay in Chunks. Automatic matches, provider links and " +
        "provider images stay separate."),
        style = MaterialTheme.typography.bodySmall)
    routingSuggestion?.let { (id, why) ->
        moveTargets.firstOrNull { it.id == id }?.let { target ->
            Text(tr("protocol_client_operations_panel.smart_routing_suggests_nothing_moves_until_you",
                "Smart Routing suggests {targetLabel} ({why}). Nothing moves until you copy and finish.",
                target.label, why),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag(ChunksSemantics.PROTOCOL_MOVE_SUGGESTION))
        }
    }
    if (copyHash == null) {
        Text(tr("protocol_client_operations_panel.copying_this_job_requires_a_v1_transfer",
            "Copying this job requires a v1 transfer identity."), style = MaterialTheme.typography.bodySmall)
    }
}

/** Keep the file editor in its own composition group, outside the job and payload command panel. */
@Composable
private fun ProtocolFileReview(files: List<ClientFile>?, editor: @Composable (List<ClientFile>) -> Unit) {
    if (files != null) InSection(DetailsSection.FILES) { editor(files) }
}

/** Whether the suggested destination, read just now, accepts either form a Copy can take. Advisory only. */
@Composable
private fun rememberVerifiedMoveDestination(destination: ProtocolMoveTarget?, startNow: Boolean): Boolean {
    var verified by remember(destination?.id, destination?.connectionWitness, startNow) { mutableStateOf(false) }
    LaunchedEffect(destination?.id, destination?.connectionWitness, startNow) {
        if (destination == null) return@LaunchedEffect
        val session = readRoutingTarget { destination.createOperations().session(refresh = true) }
        // Copy prefers original metainfo and can fall back to a public magnet.
        // Check both formats without exporting private source data for an advisory.
        val file = SmartRoutingAddSuggestion.candidateFor(destination.id, destination.label, session,
            magnetSource = false, startNow = startNow)
        val magnet = SmartRoutingAddSuggestion.candidateFor(destination.id, destination.label, session,
            magnetSource = true, startNow = startNow)
        verified = file.live && file.placeKnown && file.acceptsAdd && magnet.acceptsAdd
    }
    return verified
}

internal suspend fun copiedJobArt(context: android.content.Context, hash: String, source: String, target: String,
                         current: () -> Boolean): CarriedArt? {
    if (!current()) return null
    return try {
        io.github.gamesbyian.chunks.media.ChunksMedia.get(context).controller.carryJobArt(hash, source, target, current)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: java.io.IOException) {
        CarriedArt.UNCONFIRMED
    } catch (_: IllegalStateException) {
        CarriedArt.UNCONFIRMED
    } catch (_: IllegalArgumentException) {
        CarriedArt.UNCONFIRMED
    }
}

/** What a copy means for the known clients, and whether the rules of the original go with it. */
@Composable
private fun JobCopyChoice(client: TorrentClient, sourceClientId: String, clientLabel: String, targets: List<ProtocolMoveTarget>,
                          suggestion: Pair<String, String>?, hash: String?, enabled: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    JobCopySummary(clientLabel, targets, suggestion, hash)
    CarryRulesChoice(enabled) { hash?.let {
        CarryJobRules.read(context, client, sourceClientId, clientLabel, TorrentIdentity(it, null)) } }
}

/** Change folder: the client's own set-location. The caller sends it and verifies the exact readback. */
@Composable
internal fun ChangeFolderForm(client: TorrentClient, hash: String, clientLabel: String, editable: Boolean, enabled: Boolean,
                             confirm: (String, Boolean) -> Unit) {
    var relocateTo by remember(client, hash) { mutableStateOf("") }
    // qBittorrent has no way to point a job at another folder without moving its files.
    val alwaysMoves = client.kind == io.github.gamesbyian.chunks.rpc.TorrentClientKind.QBITTORRENT
    var moveFiles by remember(client, hash) { mutableStateOf(alwaysMoves) }
    var currentFolder by remember(client, hash) { mutableStateOf<String?>(null) }
    var stays by remember(client, hash) { mutableStateOf<String?>(null) }
    var sent by remember(client, hash) { mutableStateOf(false) }
    var settled by remember(client, hash) { mutableStateOf(0) }
    // In Details the form stays open, so a change it sent is read back once the client has answered.
    LaunchedEffect(editable, sent) { if (editable && sent) { sent = false; settled++ } }
    // The exact job's own reported folder, read when the form opens.
    LaunchedEffect(client, hash, settled) {
        currentFolder = try { client.torrent(hash)?.downloadDirectory }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        if (settled > 0 && io.github.gamesbyian.chunks.rpc.ClientHashes.sameDirectory(relocateTo.trim(), currentFolder)) relocateTo = ""
        stays = try { client.moveFilesProblem(hash) }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
    }
    val target = relocateTo.trim()
    val valid = runCatching { io.github.gamesbyian.chunks.rpc.ClientHashes.requireDirectory(target) }.isSuccess &&
        !io.github.gamesbyian.chunks.rpc.ClientHashes.sameDirectory(target, currentFolder)
    Text(tr("protocol_client_operations_panel.current_folder_on",
        "Current folder on {clientLabel}: {currentFolder}",
        clientLabel, (currentFolder ?: tr("common.not_reported", "not reported"))),
        style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(
        value = relocateTo, onValueChange = { relocateTo = it }, singleLine = true,
        label = { Text(tr("protocol_client_operations_panel.new_absolute_folder_on", "New absolute folder on {clientLabel}", clientLabel)) }, enabled = editable,
        isError = target.isNotEmpty() && !valid,
        modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.PROTOCOL_SET_LOCATION_FOLDER))
    stays?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (!alwaysMoves && stays == null) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
        value = moveFiles, enabled = editable, role = Role.Checkbox, onValueChange = { moveFiles = it })
        .testTag(ChunksSemantics.PROTOCOL_SET_LOCATION_MOVE_FILES),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox("ProtocolClientOperationsPanel.3", checked = moveFiles, onCheckedChange = null)
        Text(tr("protocol_client_operations_panel.move_the_downloaded_files_there_too", "Move the downloaded files there too"), modifier = Modifier.padding(start = 8.dp))
    }
    Text(if (moveFiles) tr("protocol_client_operations_panel.itself_moves_this_transfers_files_into_the",
        "{clientLabel} itself moves this transfer's files into the new folder. Nothing is deleted by Chunks; check the result before " +
        "removing anything.",
        clientLabel)
        else tr("protocol_client_operations_panel.only_looks_for_this_transfers_files_in",
            "{clientLabel} only looks for this transfer's files in the new folder; no files are moved. Use Recheck afterwards if the " +
            "files are already there.",
            clientLabel),
        style = MaterialTheme.typography.bodySmall)
    Button(onClick = { confirm(target, moveFiles); sent = true }, enabled = enabled && valid, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .testTag(ChunksSemantics.PROTOCOL_SET_LOCATION_CONFIRM)) {
        Text(if (moveFiles) tr("protocol_client_operations_panel.move_files_to_this_folder", "Move files to this folder") else tr("common.use_this_folder", "Use this folder"))
    }
}
