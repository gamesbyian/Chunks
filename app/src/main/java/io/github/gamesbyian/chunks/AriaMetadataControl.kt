package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only the client which just registered this paused parent can offer one network request. */
@Composable
internal fun AriaMetadataControl(
    client: Aria2Rpc.AddClient, hash: String, label: String, ownerCurrent: () -> Boolean
) {
    val latest by rememberUpdatedState(ownerCurrent)
    val scope = rememberCoroutineScope()
    val owner = ProtocolOperationReceipts.owner
    val key = ProtocolOperationReceiptOwner.Key(client.profileId, hash)
    var message by remember(client, hash) { mutableStateOf("") }
    val receipt = owner.receipt(key)
    if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (receipt != null) Text(receipt.description())
    if (!client.canResolve(hash) || owner.blocksWrite(key)) return
    Text("Optional · Ask $label to contact trackers and peers for metadata. This exposes the hash and the client's address. " +
        "The request can continue after you leave. Review the paused files in Details before starting them.")
    Text("v1 info hash $hash")
    OutlinedButton(modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (!latest() || !client.canResolve(hash)) return@OutlinedButton
        val policy = TransferPrivacyPolicyStore.revision
        val lifecycle = TransferPrivacyRuntime.lifecycleRevision
        val credentials = RemoteCredentialLock.capture()
        fun current() = latest() && RemoteCredentialLock.current(credentials) &&
            policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
        val ticket = owner.begin(key, client.profileId, ProtocolOperationKind.ARIA_METADATA)
            ?: return@OutlinedButton
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = withContext(RemoteWriteOwnerFence(::current) + ClientOperationWriteBoundary {
                    if (!current() || !owner.possibleWrite(ticket)) throw ClientRefusedException("Review expired")
                }) { client.resolveMetadata(hash) }
                owner.complete(ticket, result)
                if (current()) message = when (result) {
                    is ClientOperationOutcome.Verified -> "Metadata received. The payload is paused. Review files in Details."
                    is ClientOperationOutcome.Refused -> "Nothing sent. Check the paused magnet and other jobs in aria2."
                    else -> "Check the transfer in Details. Do not repeat the request."
                }
            } finally { owner.cancel(ticket) }
        }
    }) { Text("Fetch metadata only") }
}

@Composable
internal fun AriaMetadataReceipt(
    profile: CombinedReadOnlyProtocolProfile, hash: String, ownerCurrent: () -> Boolean
) {
    val owner = ProtocolOperationReceipts.owner
    val receipt = owner.receipt(ProtocolOperationReceiptOwner.Key(profile.id, hash)) ?: return
    if (!receipt.ticket.kind.ariaMagnet) return
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(ownerCurrent)
    var busy by remember(receipt) { mutableStateOf(false) }
    var message by remember(receipt) { mutableStateOf("") }
    Text(receipt.description())
    if (message.isNotEmpty()) Text(message)
    if (receipt.canReconcile) OutlinedButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (busy || !latest()) return@OutlinedButton
        busy = true
        scope.launch {
            try {
                val checked = checkRetainedProtocolReceipt(owner, receipt, profile.addOnly?.invoke()) { latest() }
                if (latest()) message = when (checked) {
                    ProtocolReceiptCheck.RELEASED -> ""
                    ProtocolReceiptCheck.SAVE_FAILED -> RECEIPT_SAVE_FAILURE
                    else -> "Could not check this registration. No request was repeated."
                }
            } finally { busy = false }
        }
    }) { Text("Check registration without retrying") }
}

@Composable
internal fun AriaHeldSelection(
    profile: CombinedReadOnlyProtocolProfile, hash: String, ready: Boolean, running: Boolean, refresh: () -> Unit, ownerCurrent: () -> Boolean
) {
    val create = profile.addOnly ?: return
    val latest by rememberUpdatedState({ ready && ownerCurrent() })
    val scope = rememberCoroutineScope()
    val owner = ProtocolOperationReceipts.owner
    val key = ProtocolOperationReceiptOwner.Key(profile.id, hash)
    val credentials = RemoteCredentialLock.capture()
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    fun current() = latest() && RemoteCredentialLock.current(credentials) &&
        policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
    var selection by remember(credentials, policy, lifecycle) { mutableStateOf<Aria2Rpc.HeldSelection?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val reviewed = selection
    if (reviewed == null) {
        if (owner.blocksWrite(key)) return
        OnDetailsDashboard {
            Text(if (running) "Review the active magnet payload before pausing it."
                else "Review a paused magnet payload. Open Files to start or resume it. Selection changes require zero downloaded bytes.")
            OutlinedButton(enabled = ready && !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
                if (busy || !current()) return@OutlinedButton
                val client = create().client as? Aria2Rpc.AddClient ?: return@OutlinedButton
                if (client.profileId != profile.id) return@OutlinedButton
                busy = true
                failed = false
                scope.launch {
                    try {
                        val grant = client.reviewHeldSelection(hash, running)
                        if (current()) {
                            selection = grant
                            failed = grant == null
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                    catch (_: Exception) { if (current()) failed = true }
                    finally { busy = false }
                }
            }) { Text(if (busy) "Checking magnet…" else "Review magnet payload") }
            if (failed) Text("No eligible magnet pair could be confirmed. Check the jobs in aria2.")
        }
        return
    }
    OnDetailsDashboard {
        Text(if (running) "Active payload · ${reviewed.name}" else "Paused payload · ${reviewed.name}")
        Text("Folder · ${reviewed.directory}")
        Text("aria2 GID · ${reviewed.payloadGid}")
    }
    val seeding by androidx.compose.runtime.produceState<Aria2Rpc.HandoffSeeding?>(null, reviewed) {
        value = try { reviewed.seeding() } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
    }
    seeding?.let { InSection(DetailsSection.SPEED) {
        Text("Seeding · ${it.text}")
        Text(if (it.sameAsMagnet) "These are the limits of the magnet, kept by the payload."
            else "The payload does not have the limits of the magnet. Check them under Transfer limits before you start it.")
    } }
    val factory = remember(reviewed) { { io.github.gamesbyian.chunks.rpc.ClientOperations(reviewed) } }
    ProtocolClientOperationsPanel(hash, profile.label, profile.id, running, ready, profile.identityWitness,
        factory, onChanged = { if (reviewed.stateRequested) refresh() }, isOwnerCurrent = ::current, canReconcile = false)
}

@Composable
internal fun AriaPendingMetadata(
    profile: CombinedReadOnlyProtocolProfile, hash: String, running: Boolean, refresh: () -> Unit, ownerCurrent: () -> Boolean
) {
    val create = profile.addOnly ?: return
    val latest by rememberUpdatedState(ownerCurrent)
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val credentials = RemoteCredentialLock.capture()
    fun current() = latest() && RemoteCredentialLock.current(credentials) &&
        policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
    val scope = rememberCoroutineScope()
    val owner = ProtocolOperationReceipts.owner
    val key = ProtocolOperationReceiptOwner.Key(profile.id, hash)
    var grant by remember(policy, lifecycle, credentials) { mutableStateOf<Aria2Rpc.AddClient.MetadataReview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val reviewed = grant
    if (owner.blocksWrite(key)) return
    if (reviewed == null) {
        OutlinedButton(enabled = current() && !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (busy || !current()) return@OutlinedButton
            val client = create().client as? Aria2Rpc.AddClient ?: return@OutlinedButton
            if (client.profileId != profile.id) return@OutlinedButton
            busy = true
            failed = false
            scope.launch {
                try {
                    val result = client.reviewMetadata(hash, running)
                    if (current()) {
                        grant = result
                        failed = result == null
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { if (current()) failed = true }
                finally { busy = false }
            }
        }) { Text(if (busy) "Checking metadata…" else if (running) "Review active metadata lookup" else "Review paused metadata lookup") }
        if (failed) Text("Check the magnet, tracker report, metadata hold and queue in aria2.")
        return
    }
    val action = if (reviewed.running) "Pause metadata lookup" else "Resume metadata lookup"
    Text("$action on ${profile.label} · ${reviewed.gid}")
    Text("v1 info hash $hash · ${reviewed.folder}")
    if (reviewed.running) Text("This can change queue order. Other waiting jobs must be paused. If the lookup finishes, the payload is a separate job.")
    else {
        Text("Reported tracker hosts · ${reviewed.hosts.joinToString()}")
        Text("Allow this existing job to contact trackers and peers, exposing the hash and the client's address. " +
            "The original link is unavailable. The lookup may continue after leaving. Requires an idle client and a metadata hold. Review payload files separately.")
    }
    OutlinedButton(enabled = current() && reviewed.available, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (grant !== reviewed || !current() || !reviewed.available) return@OutlinedButton
        val kind = if (reviewed.running) ProtocolOperationKind.ARIA_METADATA_STOP else ProtocolOperationKind.ARIA_METADATA
        val ticket = owner.begin(key, profile.identityWitness, kind)
            ?: return@OutlinedButton
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = withContext(RemoteWriteOwnerFence(::current) + ClientOperationWriteBoundary {
                    if (!current() || !owner.possibleWrite(ticket)) throw ClientRefusedException("Review expired")
                }) { reviewed.change() }
                owner.complete(ticket, result)
                if (current()) {
                    if (result is ClientOperationOutcome.Refused) failed = true else refresh()
                }
            } finally {
                grant = null
                owner.cancel(ticket)
            }
        }
    }) { Text(action) }
}
