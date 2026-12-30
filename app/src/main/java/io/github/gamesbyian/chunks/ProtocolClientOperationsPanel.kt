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
import io.github.gamesbyian.chunks.rpc.delugeAdmissionVersions
import io.github.gamesbyian.chunks.rpc.delugeQueueOrderVersions
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientFinishInOrderPort
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.ClientJobTransfer
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientHashes
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.Aria2Admission
import io.github.gamesbyian.chunks.rpc.Aria2LifecycleClient
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
        is ClientOperationOutcome.Verified -> "$action: confirmed on $clientLabel."
        is ClientOperationOutcome.Pending -> if (outcome.registrationAbsent)
            "Transfer removed from $clientLabel. Downloaded-file deletion was requested but could not be independently verified. Check the files on the remote client."
        else "$action: requested, not yet confirmed (" +
            outcome.reason.lowercase() + "). Refresh to check."
        is ClientOperationOutcome.Uncertain -> "$action: the reply was lost, so the result is unknown. " +
            "Refresh before trying again; nothing was retried."
        is ClientOperationOutcome.Refused -> "$action: not changed. " + outcome.reason + "."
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
        GlyphLabel(R.drawable.chunks_glyph_copy, if (open) "Hide copy or move" else "Copy or move job to another client…")
    }

@Composable
private fun ReviewedRemoveTile(reviewing: Boolean, enabled: Boolean, cell: Modifier, onClick: () -> Unit) = ActionTile(
    if (reviewing) "Cancel remove" else "Remove…", ChunksColors.Orange, onClick = onClick, enabled = enabled,
    modifier = cell.heightIn(min = 48.dp).testTag(ChunksSemantics.PROTOCOL_REMOVE),
    icon = if (reviewing) null else R.drawable.chunks_glyph_remove, stacked = false, identity = "Remove")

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
    operationActivity: ((StripItem?) -> Unit)? = null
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
    val currentReadOwner by rememberUpdatedState(operations.takeIf { canReconcile })
    val completedCopy = copied
    val finishableCopy = completedCopy?.takeIf { copy ->
        moveConnections[copy.target.id] == copy.target.connectionWitness
    }
    if (completedCopy != null && finishableCopy == null) SideEffect {
        if (copied === completedCopy) {
            copied = null
            notice = "Job copied to ${completedCopy.target.label}. The destination connection changed. The source job was kept."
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
            sessionError = "Controls unavailable: " + RemoteProtocolConnect.explain(failure)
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

    fun run(action: String, kind: ProtocolOperationKind, block: suspend () -> ClientOperationOutcome) {
        if (busy || latched || !current || !isOwnerCurrent()) return
        val key = receiptKey ?: return
        val ticket = receiptOwner.begin(key, sourceGeneration, kind)
        if (ticket == null) {
            notice = "A previous request needs checking before another command."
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
        val diagnosed = java.util.concurrent.atomic.AtomicBoolean()
        val ownerCurrent = {
            val retired = when {
                !moveOnly && currentOwner !== operations -> "inventory"
                !isOwnerCurrent() -> "connection"
                !RemoteCredentialLock.current(credentialEpoch) -> "credential"
                policyEpoch != TransferPrivacyPolicyStore.revision -> "policy"
                lifecycleEpoch != TransferPrivacyRuntime.lifecycleRevision -> "lifecycle"
                else -> null
            }
            if (retired != null && kind == ProtocolOperationKind.START && operations.client is QBittorrentClient &&
                diagnosed.compareAndSet(false, true))
                android.util.Log.i("ChunksQueueWitness", "CHUNKS_SAFE_DIAG qbit-step stage=outer-owner-$retired")
            retired == null
        }
        busy = true
        showResult("$action…", running = true)
        // Start the structured body before returning from the click, so even
        // cancellation before its first suspension settles the acquired lease.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val outcome = try {
                    withContext(RemoteWriteOwnerFence(ownerCurrent) + ClientOperationWriteBoundary {
                        if (!ownerCurrent() || !receiptOwner.possibleWrite(ticket))
                            throw ClientRefusedException("The selected connection changed; nothing was written")
                    }) { block() }
                } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { ClientOperationOutcome.Uncertain(hash, "unexpected failure") }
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
                if (capacityClient is QBittorrentClient && kind == ProtocolOperationKind.START) {
                    val active = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == true
                    val exact = currentOwner === operations
                    val focus = isOwnerCurrent()
                    val privacy = policyEpoch == TransferPrivacyPolicyStore.revision &&
                        lifecycleEpoch == TransferPrivacyRuntime.lifecycleRevision
                    val login = RemoteCredentialLock.current(credentialEpoch)
                    val timeout = cancel is kotlinx.coroutines.TimeoutCancellationException
                    android.util.Log.i("ChunksQueueWitness", "CHUNKS_SAFE_DIAG qbit-cancel job=$active " +
                        "current=$exact owner=$focus privacy=$privacy login=$login timeout=$timeout")
                }
                if (ownerCurrent() && operationActivity != null) showResult("Command interrupted. Check its receipt before retrying.")
                throw cancel
            } finally {
                receiptOwner.cancel(ticket)
                inFlightReceipt.compareAndSet(ticket, null)
                busy = false
            }
        }
    }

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
                        notice = "Could not read this transfer. The previous request remains unresolved."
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
        run("Remove from $clientLabel after moving to ${target.label}", ProtocolOperationKind.RETIRE_SOURCE) {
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
                    throw java.io.IOException("Wrong transfer identity")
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
                notice = "Could not check the destination job. Its previous Copy result remains unresolved."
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
                notice = "Files: " + RemoteProtocolConnect.explain(failure); null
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
        if (!inDetails) Text(if (moveOnly && !queueOnDevice) "Copy or move from $clientLabel" else "Controls on $clientLabel",
            style = MaterialTheme.typography.titleSmall)
        ReceiptRestoreWarning(receiptOwner)
        sessionError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ChunksColors.Yellow) }
        if (!current) Text("The transfer list is out of date or locked. Refresh before changing this transfer.",
            style = MaterialTheme.typography.bodySmall)
        if (!current && onRefreshList != null) {
            val refreshStatus = when {
                listRefreshing -> "Reading the transfer list on $clientLabel…"
                listRefreshFailed -> "Could not read the transfer list on $clientLabel. Controls stay paused."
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
                        contentDescription = if (listRefreshing) "Refreshing the transfer list on $clientLabel"
                            else "Refresh the transfer list on $clientLabel; read only"
                    }
            ) { Text(if (listRefreshing) "Refreshing transfer list…" else "Refresh transfer list") }
        }
        val transmission = operations.client as? TransmissionClient
        if (!moveOnly && current && activeSession != null && transmission != null) InSection(DetailsSection.PRIORITY) {
            TransmissionQueuePosition(transmission, hash, sourceGeneration, isOwnerCurrent)
        }
        val queueClient = operations.client as? ReviewedQueueClient
        val queueSupported = if (queueOnDevice) operations.client is LocalTorrentClient else
            !moveOnly && activeSession != null && (transmission != null ||
                (operations.client is QBittorrentClient && activeSession.version in QBittorrentClient.queueOrderVersions) ||
                (operations.client is DelugeClient && activeSession.version in delugeQueueOrderVersions))
        if (current && queueClient != null && queueSupported) InSection(DetailsSection.PRIORITY) {
            if (queueOnDevice) Text("Review the current session’s native download order.",
                style = MaterialTheme.typography.bodySmall)
            val queueEnabled = !busy && !latched && (!queueOnDevice || !LocalMutationFence.revision.blockingState.value)
            ReviewedQueueOrderActions(queueClient, hash, localQueueGeneration ?: sourceGeneration, queueEnabled,
                isOwnerCurrent, mayCopy = {
                    !queueOnDevice || !LocalMutationFence.revision.blocksMutations()
                }) { reviewed, edge ->
                run("Change queue order", ProtocolOperationKind.QUEUE_ORDER) {
                    when (edge) {
                        is QueueOrderMove -> queueClient.moveInStoppedQueue(hash, reviewed, edge)
                        is QueuePositionTarget -> if (queueClient is LocalTorrentClient)
                            queueClient.moveToStoppedPosition(hash, reviewed, edge)
                        else requireNotNull(transmission).moveToStoppedPosition(hash, reviewed, edge)
                    }
                }
            }
        }
        val reviewedStart = admission?.takeIf { !moveOnly && when (capacityClient) {
            is DelugeClient -> session?.version in delugeAdmissionVersions
            is TransmissionClient -> session?.version in TransmissionClient.admissionVersions
            is QBittorrentClient -> session?.version in QBittorrentClient.admissionVersions
            else -> false
        } }
        reviewedStart?.Host(clientLabel, current)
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
            TransferPolicyControls(operations.client, pieceMapVersion, enabled, hash,
                clientLabel, sourceClientId, sourceGeneration, isOwnerCurrent, ::run)
        }
        val reviewAria = aria?.needsQueueReview == true
        var pauseResults by remember(sourceClientId, sourceGeneration, hash) { mutableStateOf(emptyList<String>()) }
        if (current && aria != null) pauseResults.forEach { Text(it) }
        if (!moveOnly && aria != null && reviewAria && enabled && ClientCapability.START_STOP in caps) OnDetailsDashboard {
            key(aria, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision) {
                Aria2AdmissionActions(aria, clientLabel, isOwnerCurrent) { approval, selected ->
                    val action = if (approval.startsNow || selected.isNotEmpty()) "Start transfer" else "Queue transfer"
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
                DashboardAction(DetailsAction.START_STOP, cell) { tile -> ActionTile(if (waiting && aria != null) "Pause queued transfer" else if (waiting && seedReady) "Stop waiting seed" else if (waiting) "Stop queued download" else if (start) "Start" else "Stop",
                    if (start) ChunksColors.Green else ChunksColors.Purple,
                    onClick = { run(if (start) "Start" else "Stop", if (start) ProtocolOperationKind.START else ProtocolOperationKind.STOP) {
                        if (start && reviewedStart != null) reviewedStart.start(hash, operations)
                        else if (waiting) operations.stopWaiting(hash)
                        else operations.setStarted(hash, start)
                    } },
                    enabled = enabled && (waiting || observedStarted != null),
                    modifier = tile.heightIn(min = 48.dp).testTag(ChunksSemantics.PROTOCOL_START_STOP),
                    icon = if (start) R.drawable.chunks_glyph_play else R.drawable.chunks_glyph_stop, stacked = inDetails, compact = inDetails,
                    identity = "Start/Stop") }
            }
            if (ClientCapability.RECHECK in caps) DashboardAction(DetailsAction.RECHECK, cell) { tile ->
                val recheck = { run("Recheck", ProtocolOperationKind.RECHECK) { operations.recheck(hash) } }
                if (inDetails) ActionTile("Recheck", ChunksColors.Yellow, onClick = recheck, enabled = enabled, modifier = tile,
                    icon = R.drawable.chunks_glyph_refresh, compact = true)
                else OutlinedButton(onClick = recheck, enabled = enabled, modifier = tile.heightIn(min = 56.dp)
                ) { GlyphLabel(R.drawable.chunks_glyph_refresh, "Recheck") }
            }
            if (listsFiles && !inDetails) ActionTile(
                if (files == null) "Files" else "Hide files", ChunksColors.Cyan,
                onClick = {
                    if (files != null) { files = null; draft = emptyMap() } else readFiles()
                },
                enabled = current && !busy, modifier = cell.heightIn(min = 48.dp)
                    .testTag(ChunksSemantics.PROTOCOL_PRIORITY_FILES),
                icon = R.drawable.chunks_glyph_folder, stacked = false, identity = "Files")
            if (ClientCapability.SET_LOCATION in caps && !inDetails) OutlinedButton(
                onClick = { relocating = !relocating },
                enabled = enabled, modifier = cell.heightIn(min = 56.dp)
                    .testTag(ChunksSemantics.PROTOCOL_SET_LOCATION), contentPadding = CompactButtonPadding
            ) { if (relocating) Text("Cancel") else GlyphLabel(R.drawable.chunks_glyph_move, "Change folder…") }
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
                ClientJobTransfer(operations, operations.client, destination, destination.client, sourceClientId, target.id)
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
                        label = { Text("Keep supported Local filename changes for review") })
                    Text("Manual job copies can keep up to 32 original and preferred filenames on this device in the latest copy record for these accounts. No destination files change.")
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
                    val starting = "Copying job to ${target.label}…"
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
                                if (ownerCurrent()) finish("Automatic copy blocked. Check prior routing history and storage. Nothing sent.", false)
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
                                    message = "Job copied to ${target.label} (confirmed). Its files download there separately." +
                                        (if (result.queued) " It is waiting in that client's queue." else "") +
                                        result.note?.let { " $it." }.orEmpty()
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
                                            message += " Its Chunks display name was not copied."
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
                                else -> message = ProtocolOperationText.describe("Copy to ${target.label}", outcome, target.label)
                            }
                            if (history != null) {
                                val recorded = settleJobCopyHistory(history, routeRecord, attempt, aliasResult, artResult, rememberNames,
                                    { it == routingRegistration }, ownerCurrent)
                                if (!recorded && ownerCurrent()) {
                                    message += " Routing history unavailable."
                                    needsAttention = true
                                }
                            }
                            if (ownerCurrent()) {
                                finish(message, result is ClientJobTransfer.CopyResult.Copied && !needsAttention &&
                                    receiptOwner.receipt(key)?.blocksWrites != true)
                                onChanged()
                            }
                        } catch (cancel: CancellationException) {
                            if (ownerCurrent()) finish("Copy interrupted. Check the destination receipt before retrying.", false)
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
                    Text("Copy job to ${target.label}")
                }
                if (targetReceipt != null) {
                    Text(targetReceipt.description(), style = MaterialTheme.typography.bodySmall)
                    if (targetReceipt.canReconcile) OutlinedButton(
                        onClick = { reconcileCopyTarget(target, targetReceipt) },
                        enabled = current && !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text("Check job on ${target.label}") }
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
                Text("Finish move: remove from $clientLabel (keep files)")
            }
        }
        if (!moveOnly && linked?.running == true) OnDetailsDashboard {
            Text("Stop pauses this payload and can change queue order. Other waiting jobs must be paused. Review paused files again before resuming.")
            OutlinedButton(enabled = enabled, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                run("Stop payload", ProtocolOperationKind.ARIA_PAYLOAD_STOP) { linked.changePayload(null) }
            }) { Text("Stop payload") }
        }
        if (!moveOnly) InSection(DetailsSection.FILES) { ClientOrderWaiting(hash, FinishInOrderScopes.protocol(sourceClientId)) }
        if (!moveOnly && inDetails && (listsFiles || files != null)) InSection(DetailsSection.FILES) {
            ReadWhenShown(files == null, activeSession, spaced = !readBack, ready = current && !busy) { readBack = false; if (files == null) readFiles() }
            if (files == null) Text(if (busy) "Reading files on $clientLabel…" else "The file list isn't read yet.",
                style = MaterialTheme.typography.bodySmall)
            PartRead("Files on $clientLabel", "Refresh files", enabled = current && !busy, tag = ChunksSemantics.PROTOCOL_PRIORITY_FILES) { readFiles() }
        }
        ProtocolFileReview(if (moveOnly) null else files) { shown ->
            val levels = session?.filePriorities.orEmpty()
            val bandsOnly = session?.kind == io.github.gamesbyian.chunks.rpc.TorrentClientKind.BIGLYBT
            if (bandsOnly) BiglyPriorityNotice(ClientFilePriority.SKIP in levels)
            val selectionOnly = session?.kind == io.github.gamesbyian.chunks.rpc.TorrentClientKind.ARIA2
            val fixedSelection = linked?.hasProgress == true || ariaRegistration != null && shown.size < 2
            if (linked?.completedSelection == true) Text("aria2 reports the selected files complete. Resume can upload them and download repairs. Seed hash checking must be on. File choices are locked.")
            else if (linked?.hasProgress == true) Text("Partial download. Review the existing selection and reported bytes. File choices are locked.")
            else if (fixedSelection) Text("aria2 selection requires at least two files. Selection is read only here.")
            else if (selectionOnly) Text("aria2 replaces the entire paused selection. Keep at least one file wanted. Shared pieces may still download.")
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
                val action = if (linked.hasProgress) "Resume" else "Start"
                Text("$action can allocate files, contact peers and share data. Check the folder for existing data in aria2 first. " +
                    "Requires an idle client, integrity checking on, and overwrite, unverified seeding and unselected file removal off.")
                OutlinedButton(enabled = enabled && shown.any { it.priority == ClientFilePriority.NORMAL },
                    modifier = Modifier.heightIn(min = 48.dp), onClick = {
                        if (files === shown && shown.all { draft[it.index] == it.priority }) {
                            run("$action payload", ProtocolOperationKind.ARIA_PAYLOAD_START) { linked.changePayload(shown) }
                        }
                    }) { Text("$action reviewed files") }
            }
            if (!selectingText && !fixedSelection) Button(
                onClick = {
                    val action = if (operations.client is io.github.gamesbyian.chunks.rpc.Aria2Rpc.HeldSelection)
                        ProtocolOperationKind.ARIA_SELECTION else ProtocolOperationKind.FILE_PRIORITIES
                    run("File priorities", action) {
                        operations.setReviewedFilePriorities(hash, shown, changed)
                    }
                    files = null
                    readBack = true
                },
                enabled = enabled && changed.isNotEmpty() && (!(selectionOnly || bandsOnly) || shown.any {
                    (draft[it.index] ?: it.priority) != ClientFilePriority.SKIP
                }),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            ) { Text("Apply ${changed.size} priority change" + if (changed.size == 1) "" else "s") }
            val bigly = operations.client as? io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
            val folders = remember(operations) { bigly?.folders() }
            val named = remember(shown, folders) { folders?.laidOut(shown) ?: shown }
            if (!selectingText) RemoteFileRenameEditor(folders ?: operations.client, named, clientLabel, enabled,
                RemoteRenameUndo.offer(sourceClientId, hash, named)) { changes ->
                run("Rename", ProtocolOperationKind.RENAME_FILES) {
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
                        "On $clientLabel the current file gets High, the next stays Normal and later ones get Low. " +
                            "It moves on while Chunks is open and connected to this client."
                    else "On $clientLabel the current file gets High and the rest stay Normal. " +
                        "It moves on while Chunks is open and connected to this client.",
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
            run(if (moveFiles) "Move files to the new folder" else "Change folder",
                if (moveFiles) ProtocolOperationKind.MOVE_FILES else ProtocolOperationKind.SET_LOCATION) {
                placed.setLocation(hash, dir, moveFiles)
            }
          }
        }
        if (!moveOnly) ClientFileCheckPanel(fileCheck, operations.client, hash, clientLabel, ClientCapability.RECHECK in caps, enabled,
            { currentReadOwner === operations && isOwnerCurrent() },
            { run("Recheck", ProtocolOperationKind.RECHECK) { operations.recheck(hash) } }, onChanged)
        val removal = removeReview
        if (!moveOnly && removal != null) {
            ProtocolRemoveConfirmation(operations.client, clientLabel, hash, removal.directory, aria = ariaRegistration != null,
                canDelete = ClientCapability.REMOVE_WITH_DATA in caps, deleteData, { deleteData = it }, enabled) { folder ->
                removeReview = null
                if (folder != null) run("Remove and delete files", ProtocolOperationKind.REMOVE_DATA) {
                    operations.removeReviewedPayload(hash, folder)
                } else run("Remove", ProtocolOperationKind.REMOVE) { operations.remove(hash, deleteData = false) }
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
            Text("Commands are paused until a read-only check.",
                style = MaterialTheme.typography.bodySmall, color = ChunksColors.Yellow)
            OutlinedButton(onClick = ::reconcile, enabled = !busy && canReconcile,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Check this transfer without changing it")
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
        else Text("$clientLabel gives Chunks no way to add, disconnect or ban a single peer.",
            style = MaterialTheme.typography.bodySmall)
        RemoteAnnounceControl(hash, clientLabel, sourceClientId, enabled, client, ownerCurrent = isOwnerCurrent)
        if (client.reportsTrackerStatus)
            RemoteTrackerStatusCheck(hash, clientLabel, current = current, client = client, copyOwner = copyOwner)
    }
    RemoteDetailsSources(hash, clientLabel, sourceClientId, current = current, client = client)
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
    Text("Remove this transfer from $clientLabel? By default its downloaded files stay on the remote client.",
        style = MaterialTheme.typography.bodySmall)
    if (aria) Text("Remove only this paused aria2 job from the running session. Other jobs must be paused. " +
        "A previous session file can restore the job on restart. Chunks cannot delete aria2 payloads.",
        style = MaterialTheme.typography.bodySmall)
    if (client.kind == io.github.gamesbyian.chunks.rpc.TorrentClientKind.BIGLYBT)
        Text("BiglyBT removes only this stopped job. Chunks cannot verify remote files or BiglyBT's own removal rules.")
    if (canDelete && folder != null) Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
            value = deleteData, enabled = enabled, role = Role.Checkbox, onValueChange = choose),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox("ProtocolClientOperationsPanel.1", checked = deleteData, onCheckedChange = null)
        Text("Also delete its downloaded files on the remote client", modifier = Modifier.padding(start = 8.dp))
    }
    if (deleteData && folder != null) {
        Text("Folder on $clientLabel: $folder", style = MaterialTheme.typography.bodySmall)
        RemoteDeleteSpace(hash, clientLabel, client)
    }
    val confirmSensitive = rememberSensitiveActionGate()
    Button(
        onClick = {
            if (!deleteData) confirm(null)
            else if (folder != null) confirmSensitive("Delete this transfer's files") { confirm(folder) }
        },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.PROTOCOL_REMOVE_CONFIRM)
    ) { Text(if (deleteData) "Remove and delete files" else "Remove, keep files") }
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
        if (!changesOnly) ClearableTransferSearchField(query, { query = it.take(256) }, "Filter files by path")
        if (fixed) Text("${rows.size} of ${files.size} files")
        else {
            Text("${rows.size} of ${files.size} files · ${changes.size} draft changes across all pages. Apply includes hidden changes.",
                style = MaterialTheme.typography.bodySmall)
            if (changesOnly || changes.isNotEmpty()) OutlinedButton(
                onClick = { changesOnly = !changesOnly }, modifier = Modifier.heightIn(min = 48.dp)
            ) { Text(if (changesOnly) "Back to file list" else "Show all draft changes") }
        }
    }
    if (!fixed && changes.isNotEmpty()) OutlinedButton(enabled = enabled,
        onClick = { edit(files.associate { it.index to it.priority }); changesOnly = false },
        modifier = Modifier.heightIn(min = 48.dp)) { Text("Discard draft changes") }
    RemoteFilePagerControls(page, rows.size, { requested = page.number - 1 }, { requested = page.number + 1 })
    for (file in rows.subList(page.firstIndex, page.endExclusive)) {
        if (fixed) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FileTypeMark(file.path)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(file.path + " · " + priorityLabel(file.priority) +
                        if (progress) " · ${file.completedBytes} of ${file.sizeBytes} bytes" else "")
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
                    contentDescription = display + ", priority " + chosen.name.lowercase() + ". Tap to change"
                }
            ) { Text(before + priorityLabel(chosen)) }
            FileActionsButton(ListedFile(file.index, file.path, file.sizeBytes, file.completedBytes))
        }
    }
}

private fun priorityLabel(p: ClientFilePriority) = when (p) {
    ClientFilePriority.SKIP -> "Skip"
    ClientFilePriority.LOW -> "Low"
    ClientFilePriority.NORMAL -> "Normal"
    ClientFilePriority.HIGH -> "High"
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
            Text(if (reading) "Checking aria2 queue…" else "Review aria2 queue")
        }
        if (failed) Text("Could not confirm a fixed limit with only BitTorrent jobs active and all waiting jobs paused. Refresh to review again.",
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
    Text("Start · $label · ${shown.target.infoHash}")
    if (shown.detached > 0)
        Text("Active seeds outside the slot limit · ${shown.detached}. Pausing them would not free a slot.")
    if (shown.startsNow) {
        Text("${shown.occupied} of ${shown.limit} slots are active. Starting now can allocate files immediately. Other jobs will keep their places relative to each other.")
    } else {
        Text("All ${shown.limit} slots are active.")
        if (selected.isEmpty()) Text("This transfer stays at position ${shown.position} of ${shown.size} in the waiting list, including paused jobs. No other job will be paused. It can start and allocate files as soon as a slot opens, even during confirmation.")
        if (confirming) {
            Text("Pause ${chosen.size} before starting. Each moves to the front of the waiting list and stays paused until resumed. Earlier pauses remain if a later step fails. Starting can allocate files immediately.")
            chosen.forEach { Text("Pause · ${display(it)} · ${it.infoHash}") }
            Text("Active slots after Start · ${shown.occupied - chosen.size + 1} of ${shown.limit}")
            OutlinedButton(onClick = { confirming = false }, modifier = touch) { Text("Edit choices") }
        } else {
            Text("Select active transfers to pause and free a slot, or leave all unselected to wait.")
            val matches = shown.candidates.filter { matchesCapacitySearch(filter, display(it), it.infoHash) }
                .mapTo(mutableSetOf()) { it.gid }
            if (shown.candidates.size > 1) {
                ClearableTransferSearchField(filter, { filter = it.take(200) }, "Find active transfers by name or hash")
                Text("${matches.size} matches · ${selected.size} selected · ${excluded.size} excluded. Selected transfers stay visible.")
                val eligible = matches - excluded
                ResponsiveActionGroup(maxColumns = 2) { cell ->
                    OutlinedButton(onClick = { selected = selected + eligible }, enabled = eligible.isNotEmpty(), modifier = cell) {
                        Text("Select eligible matches for Pause")
                    }
                    OutlinedButton(onClick = { selected = emptySet() }, enabled = selected.isNotEmpty(), modifier = cell) {
                        Text("Clear selection")
                }
                }
            }
            shown.candidates.filter { it.gid in matches || it.gid in selected }.forEach { job ->
                val checked = job.gid in selected
                val blocked = job.gid in excluded
                val status = when {
                    job.metadataPending -> "Fetching metadata"
                    job.seeder == true -> "Seeding"
                    else -> "Active"
                }
                Text(status + (job.totalBytes?.let { " · ${io.github.gamesbyian.chunks.model.Units.bytes(it)}" } ?: ""))
                if (shown.candidates.size > 1) {
                    OutlinedButton(onClick = {
                        selected = selected - job.gid
                        excluded = if (blocked) excluded - job.gid else excluded + job.gid
                    }, modifier = touch) {
                        Text((if (blocked) "Allow selection" else "Exclude") + " · ${display(job)} · ${job.infoHash}")
                    }
                }
                if (!blocked) Column(touch.toggleable(checked, role = Role.Checkbox, onValueChange = {
                    selected = if (it) selected + job.gid else selected - job.gid
                })) {
                    Checkbox("ProtocolClientOperationsPanel.2", checked, onCheckedChange = null)
                    Text("Pause · ${display(job)} · ${job.infoHash}")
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
                confirming -> "Confirm pauses and start"
                chosen.isNotEmpty() -> "Review pauses and start"
                shown.startsNow -> "Start in available slot"
                else -> "Queue when a slot opens"
            })
        }
        OutlinedButton(onClick = cancel, modifier = place) {
            Text("Keep paused")
        }
    }
}

@Composable
private fun BiglyPriorityNotice(canSkip: Boolean) {
    Text("BiglyBT reports Low, Normal or High for wanted files. Applying a change replaces that file’s exact " +
        "priority, including custom values. A priority does not promise download order.")
    if (canSkip) Text("Skip is limited to files with no reported bytes. BiglyBT may still create the file or " +
        "fill shared pieces. Keep at least one file wanted.")
    else Text("Downloads and seeds have separate queue positions. All files must stay wanted in this review.")
}

@Composable
private fun BiglySequentialPanel(client: io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient,
    hash: String, generation: String, ownerCurrent: () -> Boolean, apply: (Boolean) -> Unit) {
    if (client.rateLimitsBlockSelection(hash)) {
        Text("Change file selection, priorities and sequential download in BiglyBT. " +
            "Its web plugin can clear transfer speed limits, and Chunks couldn’t confirm both limits are off.")
        return
    }
    val current = client.sequential(hash) ?: return
    key(client, hash, generation, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision) {
        SequentialPreferenceForm(PortableNativeSettings.Client.BIGLYBT_TRANSFER, client, current, ownerCurrent, apply = apply)
    }
}

@Composable
private fun TransferPolicyControls(client: io.github.gamesbyian.chunks.rpc.TorrentClient, version: String?, enabled: Boolean,
    hash: String, clientLabel: String, sourceClientId: String, sourceGeneration: String, isOwnerCurrent: () -> Boolean,
    run: (String, ProtocolOperationKind, suspend () -> ClientOperationOutcome) -> Unit
) {
    // A write retires all live controls. Only the validated numbers survive a fresh review
    // in the same current Details session, never the target, draft or permission.
    val comparison = rememberTransferComparison(client, sourceClientId, sourceGeneration, hash)
    if (!enabled) return
    ClientTransferLimitsPanel(client, version, hash, clientLabel, sourceClientId, sourceGeneration, isOwnerCurrent,
        comparison, run = run)
    if (client is QBittorrentClient && version in QBittorrentClient.v1TransferSettingsVersions) {
        V1CapControls(client, hash, clientLabel, sourceClientId, sourceGeneration, isOwnerCurrent, run)
    }
    val limits = client as? io.github.gamesbyian.chunks.rpc.Aria2LimitOwner
    if (limits != null && limits.supportsLimits(hash)) {
        key(limits, sourceClientId, sourceGeneration, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.visibilityRevision) {
            Aria2TransferLimitPanel(limits, clientLabel, isOwnerCurrent, comparison) { before, field, target ->
                val kind = if (limits is io.github.gamesbyian.chunks.rpc.Aria2Rpc.HeldSelection)
                    ProtocolOperationKind.ARIA_MAGNET_LIMIT else ProtocolOperationKind.TRANSFER_LIMIT
                run("Transfer limit · ${field.label} · ${field.display(target)}", kind) {
                    limits.changeLimit(hash, before, field, target)
                }
            }
        }
    }
    val bigly = client as? io.github.gamesbyian.chunks.rpc.BiglyBtLifecycleClient
    if (bigly != null) {
        BiglySequentialPanel(bigly, hash, sourceGeneration, isOwnerCurrent) { desired ->
            run("Turn sequential download " + if (desired) "on" else "off", ProtocolOperationKind.BIGLY_SEQUENTIAL) {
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
    Text("Copies only the torrent job. The other client downloads its files itself; " +
        "nothing on $clientLabel is changed unless you then remove it here.",
        style = MaterialTheme.typography.bodySmall)
    Text("Skipped files and priorities go along where the other client can store them. A copy that would lose skipped files stays stopped.",
        style = MaterialTheme.typography.bodySmall)
    Text("If automatic artwork and title lookup is off for this job, Chunks keeps it off at the destination. " +
        "That preference can remain even if Add is unconfirmed. Copying never turns lookup on. " +
        "After confirmation Chunks carries supported title choices, imported images and category tiles to an unassigned destination. " +
        "These stay in Chunks. Automatic matches, provider links and provider images stay separate.",
        style = MaterialTheme.typography.bodySmall)
    routingSuggestion?.let { (id, why) ->
        moveTargets.firstOrNull { it.id == id }?.let { target ->
            Text("Smart Routing suggests ${target.label} ($why). Nothing moves until you copy and finish.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag(ChunksSemantics.PROTOCOL_MOVE_SUGGESTION))
        }
    }
    if (copyHash == null) {
        Text("Copying this job requires a v1 transfer identity.", style = MaterialTheme.typography.bodySmall)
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
    Text("Current folder on $clientLabel: " + (currentFolder ?: "not reported"),
        style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(
        value = relocateTo, onValueChange = { relocateTo = it }, singleLine = true,
        label = { Text("New absolute folder on $clientLabel") }, enabled = editable,
        isError = target.isNotEmpty() && !valid,
        modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.PROTOCOL_SET_LOCATION_FOLDER))
    stays?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (!alwaysMoves && stays == null) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
        value = moveFiles, enabled = editable, role = Role.Checkbox, onValueChange = { moveFiles = it })
        .testTag(ChunksSemantics.PROTOCOL_SET_LOCATION_MOVE_FILES),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox("ProtocolClientOperationsPanel.3", checked = moveFiles, onCheckedChange = null)
        Text("Move the downloaded files there too", modifier = Modifier.padding(start = 8.dp))
    }
    Text(if (moveFiles) "$clientLabel itself moves this transfer's files into the new folder. " +
            "Nothing is deleted by Chunks; check the result before removing anything."
        else "$clientLabel only looks for this transfer's files in the new folder; no files are moved. " +
            "Use Recheck afterwards if the files are already there.",
        style = MaterialTheme.typography.bodySmall)
    Button(onClick = { confirm(target, moveFiles); sent = true }, enabled = enabled && valid, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .testTag(ChunksSemantics.PROTOCOL_SET_LOCATION_CONFIRM)) {
        Text(if (moveFiles) "Move files to this folder" else "Use this folder")
    }
}
